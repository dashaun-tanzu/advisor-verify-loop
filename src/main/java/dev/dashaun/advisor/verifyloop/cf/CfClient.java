package dev.dashaun.advisor.verifyloop.cf;

import dev.dashaun.advisor.verifyloop.config.VerifyProperties;
import dev.dashaun.advisor.verifyloop.files.DirectoryDeletion;
import dev.dashaun.advisor.verifyloop.process.CommandResult;
import dev.dashaun.advisor.verifyloop.process.CommandRunner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The only thing that shells out to {@code cf}.
 *
 * <p>
 * <b>Every call carries its own {@code CF_HOME}.</b> The cf CLI keeps the targeted org
 * and space in a single config file, so two repositories verified in the same pass - or
 * one verification racing a human running {@code cf} in another terminal - would silently
 * retarget each other and push into the wrong space. Seeding a private {@code CF_HOME}
 * per repository from the user's real config keeps the login and loses the shared mutable
 * target.
 */
@Component
public class CfClient {

	private static final Logger log = LoggerFactory.getLogger(CfClient.class);

	private static final Duration DROPLET_COPY_TIMEOUT = Duration.ofMinutes(2);

	private static final Duration DROPLET_COPY_POLL = Duration.ofMillis(500);

	private final JsonMapper json = new JsonMapper();

	private final Set<String> verifiedOrgs = ConcurrentHashMap.newKeySet();

	private final CommandRunner runner;

	private final CfProperties cf;

	private final VerifyProperties props;

	public CfClient(CommandRunner runner, CfProperties cf, VerifyProperties props) {
		this.runner = runner;
		this.cf = cf;
		this.props = props;
	}

	/** Result of validating the configured Cloud Foundry target and live session. */
	public record AuthCheck(boolean ok, String target, String detail) {
	}

	/** True when the seeded config targets the expected foundation and holds a valid login. */
	public boolean authStatus() {
		return checkAuth().ok();
	}

	/**
	 * Validates that {@code cf.config-source} exists, targets {@code cf.expected-target}
	 * (when configured), and holds a live, non-expired session ({@code cf orgs}).
	 */
	public AuthCheck checkAuth() {
		if (!Files.isRegularFile(cf.configSource())) {
			log.warn("no cf config at {}; run `cf login` first", cf.configSource());
			return new AuthCheck(false, "",
					"No cf config found at " + cf.configSource()
							+ ". Run `cf login` (or point CF_HOME at a logged-in cf home), "
							+ "or pass --dry-run to build without deploying.");
		}
		String actualTarget = readTarget(cf.configSource());
		String expected = cf.expectedTarget() == null ? "" : cf.expectedTarget().trim();
		if (!expected.isEmpty() && !normalizeTarget(expected).equals(normalizeTarget(actualTarget))) {
			log.warn("cf target mismatch in {}: got '{}', expected '{}'", cf.configSource(), actualTarget, expected);
			String shownActual = actualTarget.isEmpty() ? "<none>" : actualTarget;
			return new AuthCheck(false, actualTarget,
					"CF target mismatch in " + cf.configSource() + ": connected to " + shownActual + ", expected "
							+ expected + ". Target that API with `cf login -a " + expected
							+ "`, point CF_HOME at a cf home that does, or override with --cf.expected-target=.");
		}
		Path tempHome = null;
		try {
			tempHome = Files.createTempDirectory("advisor-cf-auth-");
			Path config = tempHome.resolve(".cf").resolve("config.json");
			Files.createDirectories(config.getParent());
			Files.copy(cf.configSource(), config, StandardCopyOption.REPLACE_EXISTING);
			CommandResult result = runner.run(null, timeout(), Map.of("CF_HOME", tempHome.toAbsolutePath().toString()),
					List.of(cf.binary(), "orgs"));
			if (!result.ok()) {
				log.warn("cf auth check failed for {} (target {}): {}", cf.configSource(), actualTarget,
						result.shortStderr());
				String targetDesc = actualTarget.isEmpty() ? cf.configSource().toString() : actualTarget;
				String err = result.shortStderr().isBlank() ? "exit " + result.exitCode() : result.shortStderr();
				return new AuthCheck(false, actualTarget,
						"CF session for " + targetDesc + " is invalid or expired (" + err
								+ "). Run `cf login` again, or pass --dry-run to build without deploying.");
			}
			return new AuthCheck(true, actualTarget, "");
		}
		catch (IOException e) {
			throw new UncheckedIOException("Could not seed temporary CF_HOME for auth check", e);
		}
		finally {
			if (tempHome != null) {
				try {
					DirectoryDeletion.deleteRecursively(tempHome);
				}
				catch (IOException ignored) {
				}
			}
		}
	}

	private String readTarget(Path configFile) {
		try {
			JsonNode root = json.readTree(Files.readString(configFile));
			return root.path("Target").asString("").trim();
		}
		catch (IOException | JacksonException e) {
			log.warn("could not read CF Target from {}: {}", configFile, e.getMessage());
			return "";
		}
	}

	private static String normalizeTarget(String url) {
		if (url == null) {
			return "";
		}
		String trimmed = url.trim().toLowerCase(java.util.Locale.ROOT);
		while (trimmed.endsWith("/")) {
			trimmed = trimmed.substring(0, trimmed.length() - 1);
		}
		return trimmed;
	}

	/**
	 * Provisions the private {@code CF_HOME} for one repository and returns the
	 * environment every later call needs. The config is re-copied each pass so a
	 * re-login, or a change of API endpoint, is picked up.
	 */
	public Map<String, String> home(String slug) {
		Path home = props.cfHomesDir().resolve(slug.replace('/', '_'));
		Path config = home.resolve(".cf").resolve("config.json");
		try {
			Files.createDirectories(config.getParent());
			Files.copy(cf.configSource(), config, StandardCopyOption.REPLACE_EXISTING);
		}
		catch (IOException e) {
			throw new UncheckedIOException("Could not seed CF_HOME at " + home, e);
		}
		return Map.of("CF_HOME", home.toAbsolutePath().toString());
	}

	/**
	 * @return false when the org is missing and this application is not allowed to create
	 * it
	 */
	public boolean ensureOrg(Map<String, String> env, String org) {
		if (verifiedOrgs.contains(org)) {
			return true;
		}
		if (runner.run(null, timeout(), env, List.of(cf.binary(), "org", org)).ok()) {
			verifiedOrgs.add(org);
			return true;
		}
		if (!cf.createOrg()) {
			log.warn("org {} does not exist and cf.create-org is false", org);
			return false;
		}
		boolean created = runner.run(null, timeout(), env, List.of(cf.binary(), "create-org", org)).ok();
		if (created) {
			verifiedOrgs.add(org);
		}
		return created;
	}

	public boolean createAndTargetSpace(Map<String, String> env, String org, String space) {
		CommandResult created = runner.run(null, timeout(), env,
				List.of(cf.binary(), "create-space", space, "-o", org));
		if (!created.ok()) {
			log.warn("could not create space {}/{}: {}", org, space, created.shortStderr());
			return false;
		}
		return runner.run(null, timeout(), env, List.of(cf.binary(), "target", "-o", org, "-s", space)).ok();
	}

	/**
	 * Pushes and starts the jar.
	 *
	 * <p>
	 * The push is deliberately split into {@code --no-start}, then the environment, then
	 * {@code start}. The JRE variables have to be in place <b>before</b> the first start
	 * or a jar built for a newer release than the buildpack's default JRE crashes with
	 * {@code UnsupportedClassVersionError}, and every verification would pay a failed
	 * start and a restage to recover. Measured on java-buildpack 5.0.6: the default is
	 * OpenJDK 17, and a Spring Boot 4.1 jar needs 25.
	 *
	 * <p>
	 * {@code --random-route} is not a convenience. The route hostname is derived from the
	 * <i>application</i> name, not the space, so two pull requests for the same
	 * repository in two different spaces would claim the same hostname and the second
	 * would fail or steal it.
	 */
	public Deployment push(Map<String, String> env, String org, String space, String app, Path jar,
			Optional<Integer> javaVersion, boolean disableDiscovery) {
		List<String> push = new ArrayList<>(List.of(cf.binary(), "push", app, "-p", jar.toAbsolutePath().toString(),
				"-m", cf.memory(), "--random-route", "--no-start",
				// The default 60s startup check is tight for a first boot of an upgraded
				// release; give the first start room before the foundation declares it dead.
				"-t", String.valueOf(cf.startupHealthTimeout())));
		CommandResult pushed = runner.run(null, cf.pushTimeout(), env, push);
		if (!pushed.ok()) {
			return Deployment.failed(org, space, app, pushed.combined());
		}
		Optional<Integer> effectiveJava = effectiveJreVersion(javaVersion);
		if (cf.jre().configure() && effectiveJava.isPresent()) {
			setJreVersion(env, app, effectiveJava.get());
		}
		// A verification deploy proves the jar works; it does not need discovery. Left on,
		// the Eureka client blocks startup for minutes trying to reach a registry it has
		// no network policy to reach, and the deploy dies on the startup check. The
		// exception is the registry itself: eureka-client.enabled=false removes the beans
		// the Eureka server's own auto-configuration needs.
		if (disableDiscovery) {
			runner.run(null, timeout(), env, List.of(cf.binary(), "set-env", app, "EUREKA_CLIENT_ENABLED", "false"));
		}
		CommandResult started = runner.run(null, cf.startTimeout(), env, List.of(cf.binary(), "start", app));
		if (!started.ok()) {
			return Deployment.failed(org, space, app, started.combined() + "\n" + recentLogs(env, app));
		}
		Optional<String> route = route(env, app);
		if (route.isEmpty()) {
			return Deployment.failed(org, space, app, "Application started but has no route.\n" + recentLogs(env, app));
		}
		Optional<String> dropletGuid = currentDropletGuid(env, app);
		return new Deployment(true, org, space, app, route, "", dropletGuid);
	}

	/**
	 * Deploys to production by promoting the already-staged verification droplet when
	 * available, skipping a duplicate jar upload and buildpack staging pass. Falls back
	 * to {@link #prodPush} if the prod app does not exist yet or droplet copy fails.
	 */
	public Deployment prodDeploy(Map<String, String> env, String org, String space, String app, Path repoDir,
			Optional<Integer> javaVersion, Optional<String> verifiedDropletGuid) {
		if (verifiedDropletGuid.isPresent()) {
			Optional<Deployment> promoted = prodPromoteDroplet(env, org, space, app, verifiedDropletGuid.get(),
					javaVersion);
			if (promoted.isPresent()) {
				return promoted.get();
			}
		}
		return prodPush(env, org, space, app, repoDir, javaVersion);
	}

	Optional<Deployment> prodPromoteDroplet(Map<String, String> env, String org, String space, String app,
			String sourceDropletGuid, Optional<Integer> javaVersion) {
		if (!runner.run(null, timeout(), env, List.of(cf.binary(), "target", "-o", org, "-s", space)).ok()) {
			log.warn("could not target {}/{} for droplet promotion; falling back to push", org, space);
			return Optional.empty();
		}
		Optional<String> prodAppGuid = appGuid(env, app);
		if (prodAppGuid.isEmpty()) {
			log.info("prod app {} not found in {}/{}; falling back to full push", app, org, space);
			return Optional.empty();
		}
		String body = "{\"relationships\":{\"app\":{\"data\":{\"guid\":\"" + prodAppGuid.get() + "\"}}}}";
		CommandResult copied = runner.run(null, timeout(), env, List.of(cf.binary(), "curl", "-f", "-X", "POST",
				"/v3/droplets?source_guid=" + sourceDropletGuid, "-d", body));
		if (!copied.ok()) {
			log.warn("droplet copy {} -> {} failed ({}); falling back to full push", sourceDropletGuid, app,
					copied.shortStderr());
			return Optional.empty();
		}
		Optional<String> copiedGuid = parseJsonField(copied.stdout(), "guid");
		if (copiedGuid.isEmpty()) {
			log.warn("droplet copy response had no guid for {}; falling back to full push", app);
			return Optional.empty();
		}
		String state = parseJsonField(copied.stdout(), "state").orElse("");
		if (!waitForStagedDroplet(env, copiedGuid.get(), state)) {
			log.warn("copied droplet {} for {} did not reach STAGED; falling back to full push", copiedGuid.get(), app);
			return Optional.empty();
		}
		String assignBody = "{\"data\":{\"guid\":\"" + copiedGuid.get() + "\"}}";
		CommandResult assigned = runner.run(null, timeout(), env, List.of(cf.binary(), "curl", "-f", "-X", "PATCH",
				"/v3/apps/" + prodAppGuid.get() + "/relationships/current_droplet", "-d", assignBody));
		if (!assigned.ok()) {
			log.warn("could not assign droplet {} to {} ({}); falling back to full push", copiedGuid.get(), app,
					assigned.shortStderr());
			return Optional.empty();
		}
		Optional<Integer> effectiveJava = effectiveJreVersion(javaVersion);
		if (cf.jre().configure() && effectiveJava.isPresent()) {
			setJreVersion(env, app, effectiveJava.get());
		}
		CommandResult restarted = runner.run(null, cf.startTimeout(), env, List.of(cf.binary(), "restart", app));
		if (!restarted.ok()) {
			return Optional.of(Deployment.failed(org, space, app, restarted.combined() + "\n" + recentLogs(env, app)));
		}
		log.info("promoted verified droplet {} to {}/{}/{} as {}", sourceDropletGuid, org, space, app,
				copiedGuid.get());
		return Optional.of(new Deployment(true, org, space, app, route(env, app), "", copiedGuid));
	}

	private boolean waitForStagedDroplet(Map<String, String> env, String dropletGuid, String initialState) {
		String state = initialState;
		Instant deadline = Instant.now().plus(DROPLET_COPY_TIMEOUT);
		while (true) {
			if ("STAGED".equals(state)) {
				return true;
			}
			if ("FAILED".equals(state) || "EXPIRED".equals(state)) {
				return false;
			}
			if (Instant.now().isAfter(deadline)) {
				return false;
			}
			try {
				Thread.sleep(DROPLET_COPY_POLL.toMillis());
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return false;
			}
			CommandResult r = runner.run(null, timeout(), env,
					List.of(cf.binary(), "curl", "-f", "/v3/droplets/" + dropletGuid));
			if (!r.ok()) {
				return false;
			}
			state = parseJsonField(r.stdout(), "state").orElse("");
		}
	}

	Optional<String> currentDropletGuid(Map<String, String> env, String app) {
		Optional<String> guid = appGuid(env, app);
		if (guid.isEmpty()) {
			return Optional.empty();
		}
		CommandResult r = runner.run(null, timeout(), env,
				List.of(cf.binary(), "curl", "-f", "/v3/apps/" + guid.get() + "/droplets/current"));
		if (!r.ok()) {
			return Optional.empty();
		}
		return parseJsonField(r.stdout(), "guid");
	}

	private Optional<String> appGuid(Map<String, String> env, String app) {
		CommandResult r = runner.run(null, timeout(), env, List.of(cf.binary(), "app", app, "--guid"));
		if (!r.ok() || r.stdout() == null) {
			return Optional.empty();
		}
		String trimmed = r.stdout().strip();
		return trimmed.isEmpty() ? Optional.empty() : Optional.of(trimmed);
	}

	private Optional<String> parseJsonField(String payload, String field) {
		if (payload == null || payload.isBlank()) {
			return Optional.empty();
		}
		try {
			JsonNode root = json.readTree(payload);
			String value = root.path(field).asString(null);
			return value == null || value.isBlank() ? Optional.empty() : Optional.of(value);
		}
		catch (JacksonException e) {
			return Optional.empty();
		}
	}

	/**
	 * Deploys the verified jar to the production app, from the repository's own checkout.
	 *
	 * <p>
	 * Unlike {@link #push}, this uses the repository's {@code manifest.yml} rather than
	 * {@code --random-route}: production keeps the route, the health check and the memory
	 * the fleet defines. Only the jar and the JRE change. {@code --no-start} then env
	 * then start, exactly as above: the manifest pins the old JRE, and the override must
	 * be in place before the first start or the new jar crashes with
	 * {@code UnsupportedClassVersionError}.
	 * @param repoDir the repository checkout holding {@code manifest.yml} and the freshly
	 * built {@code target/} jar
	 */
	public Deployment prodPush(Map<String, String> env, String org, String space, String app, Path repoDir,
			Optional<Integer> javaVersion) {
		if (!runner.run(null, timeout(), env, List.of(cf.binary(), "target", "-o", org, "-s", space)).ok()) {
			return Deployment.failed(org, space, app, "could not target " + org + "/" + space);
		}
		CommandResult pushed = runner.run(repoDir, cf.pushTimeout(), env,
				List.of(cf.binary(), "push", "-f", "manifest.yml", "--no-start"));
		if (!pushed.ok()) {
			return Deployment.failed(org, space, app, pushed.combined());
		}
		Optional<Integer> effectiveJava = effectiveJreVersion(javaVersion);
		if (cf.jre().configure() && effectiveJava.isPresent()) {
			setJreVersion(env, app, effectiveJava.get());
		}
		CommandResult started = runner.run(null, cf.startTimeout(), env, List.of(cf.binary(), "start", app));
		if (!started.ok()) {
			return Deployment.failed(org, space, app, started.combined() + "\n" + recentLogs(env, app));
		}
		return new Deployment(true, org, space, app, route(env, app), "");
	}

	Optional<Integer> effectiveJreVersion(Optional<Integer> detected) {
		int min = cf.jre().minVersion();
		if (detected.isPresent()) {
			return Optional.of(Math.max(detected.get(), min));
		}
		return min > 0 ? Optional.of(min) : Optional.empty();
	}

	/**
	 * Sets both the classic java-buildpack and the Cloud Native Buildpack forms. See
	 * {@link CfProperties.Jre} for why both.
	 */
	private void setJreVersion(Map<String, String> env, String app, int javaVersion) {
		runner.run(null, timeout(), env, List.of(cf.binary(), "set-env", app, cf.jre().jbpVariable(),
				"{ jre: { version: " + javaVersion + ".+ } }"));
		runner.run(null, timeout(), env,
				List.of(cf.binary(), "set-env", app, cf.jre().bpVariable(), String.valueOf(javaVersion)));
	}

	/**
	 * The first route on the application, parsed out of {@code cf app}. The CLI has no
	 * JSON output for this, so the {@code routes:} line is what there is; a route list is
	 * comma-separated and the first entry is the one to test against.
	 */
	Optional<String> route(Map<String, String> env, String app) {
		CommandResult r = runner.run(null, timeout(), env, List.of(cf.binary(), "app", app));
		if (!r.ok())
			return Optional.empty();
		return parseRoute(r.stdout());
	}

	static Optional<String> parseRoute(String cfAppOutput) {
		if (cfAppOutput == null)
			return Optional.empty();
		for (String line : cfAppOutput.split("\\R")) {
			String trimmed = line.strip();
			if (!trimmed.startsWith("routes:"))
				continue;
			String value = trimmed.substring("routes:".length()).strip();
			if (value.isEmpty())
				return Optional.empty();
			String first = value.split(",")[0].strip();
			return first.isEmpty() ? Optional.empty() : Optional.of(first);
		}
		return Optional.empty();
	}

	public String recentLogs(Map<String, String> env, String app) {
		CommandResult r = runner.run(null, timeout(), env, List.of(cf.binary(), "logs", app, "--recent"));
		return r.ok() ? tail(r.stdout()) : "";
	}

	public void deleteSpace(Map<String, String> env, String org, String space) {
		CommandResult r = runner.run(null, cf.pushTimeout(), env,
				List.of(cf.binary(), "delete-space", space, "-o", org, "-f"));
		if (!r.ok()) {
			// A space that outlives its pass is untidy, not broken: the reaper will find
			// it next time.
			log.warn("could not delete space {}/{}: {}", org, space, r.shortStderr());
		}
	}

	/** Every space in the org, as {@code cf spaces} lists them. */
	public List<String> listSpaces(Map<String, String> env, String org) {
		CommandResult targeted = runner.run(null, timeout(), env, List.of(cf.binary(), "target", "-o", org));
		if (!targeted.ok()) {
			log.warn("could not target org {} to list spaces: {}", org, targeted.shortStderr());
			return List.of();
		}
		CommandResult r = runner.run(null, timeout(), env, List.of(cf.binary(), "spaces"));
		if (!r.ok()) {
			log.warn("could not list spaces in {}: {}", org, r.shortStderr());
			return List.of();
		}
		return parseSpaces(r.stdout());
	}

	/**
	 * {@code cf spaces} prints a preamble, a {@code name} header, then one name per line.
	 * Everything before the header is discarded, which is what keeps the org name in
	 * "Getting spaces in org X" out of the list.
	 */
	static List<String> parseSpaces(String cfSpacesOutput) {
		List<String> names = new ArrayList<>();
		if (cfSpacesOutput == null)
			return names;
		boolean afterHeader = false;
		for (String line : cfSpacesOutput.split("\\R")) {
			String trimmed = line.strip();
			if (!afterHeader) {
				afterHeader = trimmed.equals("name");
				continue;
			}
			if (!trimmed.isEmpty())
				names.add(trimmed);
		}
		return names;
	}

	private static String tail(String output) {
		if (output == null || output.isBlank())
			return "";
		String[] lines = output.strip().split("\\R");
		int from = Math.max(0, lines.length - 40);
		return String.join("\n", java.util.Arrays.stream(lines, from, lines.length).toList());
	}

	private Duration timeout() {
		return props.process().timeoutPerCommand();
	}

}

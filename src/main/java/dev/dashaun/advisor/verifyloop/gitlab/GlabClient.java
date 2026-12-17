package dev.dashaun.advisor.verifyloop.gitlab;

import com.fasterxml.jackson.annotation.JsonProperty;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import dev.dashaun.advisor.verifyloop.config.VerifyProperties;
import dev.dashaun.advisor.verifyloop.forge.CheckState;
import dev.dashaun.advisor.verifyloop.forge.Forge;
import dev.dashaun.advisor.verifyloop.forge.ForgeClient;
import dev.dashaun.advisor.verifyloop.forge.model.PrSummary;
import dev.dashaun.advisor.verifyloop.forge.model.RepoSummary;
import dev.dashaun.advisor.verifyloop.process.CommandResult;
import dev.dashaun.advisor.verifyloop.process.CommandRunner;
import dev.dashaun.advisor.verifyloop.process.Retry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * GitLab support, driven through {@code glab}.
 *
 * <p>
 * Everything goes through {@code glab api} rather than the porcelain commands. The
 * porcelain output format varies between glab versions and some of it prompts
 * interactively, whereas the v4 REST shapes are stable and documented. Note that glab's
 * field flags are the reverse of gh's: {@code -f/--raw-field} is the string form,
 * {@code -F/--field} infers types.
 */
@Component
public class GlabClient implements ForgeClient {

	private static final Logger log = LoggerFactory.getLogger(GlabClient.class);

	private final CommandRunner runner;

	private final VerifyProperties props;

	// glab --paginate emits one JSON document per page, concatenated, so readMany
	// reads value-after-value from a single parser: Jackson 3 fails on trailing
	// tokens by default, which is wrong here. And a page may omit fields like
	// "archived", so a null primitive must coerce to its default (false) rather
	// than fail, as it did before Jackson 3.
	private final ObjectMapper mapper = JsonMapper.builder()
		.disable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
		.disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
		.build();

	public GlabClient(CommandRunner runner, VerifyProperties props) {
		this.runner = runner;
		this.props = props;
	}

	@Override
	public Forge forge() {
		return Forge.GITLAB;
	}

	@Override
	public String cloneUrl(String slug) {
		return "https://" + host() + "/" + slug + ".git";
	}

	@Override
	public String host() {
		return props.gitlab().host();
	}

	@Override
	public String cliBinary() {
		return props.gitlab().binary();
	}

	@Override
	public boolean authStatus() {
		return runner.run(null, timeout(), List.of(cliBinary(), "auth", "status")).ok();
	}

	@Override
	public List<RepoSummary> listRepos(String namespace) {
		String path = "groups/" + encode(namespace) + "/projects" + "?per_page=100&archived=false"
				+ "&include_subgroups=" + props.gitlab().includeSubgroups();
		CommandResult r = api(true, "GET", path);
		if (!r.ok()) {
			throw new IllegalStateException("glab api " + path + " failed: " + r.shortStderr());
		}
		List<RawProject> raw = readMany(r.stdout(), RawProject.class);
		List<RepoSummary> out = new ArrayList<>(raw.size());
		for (RawProject p : raw) {
			if (p.pathWithNamespace() == null)
				continue;
			out.add(new RepoSummary(p.path(), p.pathWithNamespace(),
					p.defaultBranch() == null || p.defaultBranch().isBlank() ? props.defaultBranchFallback()
							: p.defaultBranch(),
					p.archived(), p.forkedFromProject() != null, !"public".equalsIgnoreCase(p.visibility())));
		}
		return out;
	}

	@Override
	public String getDefaultBranch(String slug) {
		CommandResult r = api(false, "GET", "projects/" + encode(slug));
		if (!r.ok())
			return props.defaultBranchFallback();
		List<RawProject> one = readMany(r.stdout(), RawProject.class);
		if (one.isEmpty() || one.get(0).defaultBranch() == null || one.get(0).defaultBranch().isBlank()) {
			return props.defaultBranchFallback();
		}
		return one.get(0).defaultBranch();
	}

	@Override
	public void setDefaultBranch(String slug, String branch, boolean dryRun) {
		if (dryRun) {
			log.info("[dry-run] set default branch of {} to {}", slug, branch);
			return;
		}
		Retry.withBackoff(3, Duration.ofSeconds(5), () -> {
			CommandResult r = api(false, "PUT", "projects/" + encode(slug), "default_branch=" + branch);
			if (!r.ok()) {
				throw new IllegalStateException(
						"could not set default branch of " + slug + " to " + branch + ": " + r.shortStderr());
			}
			return null;
		}, "set default branch on " + slug, log);
	}

	@Override
	public List<PrSummary> listOpenPrsByPrefix(String slug, String titlePrefix) {
		CommandResult r = api(true, "GET", "projects/" + encode(slug) + "/merge_requests?state=opened&per_page=100");
		if (!r.ok()) {
			log.warn("glab merge_requests list failed for {}: {}", slug, r.shortStderr());
			return List.of();
		}
		return readMany(r.stdout(), RawMergeRequest.class).stream()
			.filter(mr -> mr.title() != null && mr.title().startsWith(titlePrefix))
			.map(mr -> new PrSummary(mr.iid(), mr.title(), mr.webUrl(), mr.sourceBranch(), mr.sha(), mr.targetBranch(),
					mr.createdAt(), mr.state()))
			.toList();
	}

	@Override
	public void comment(String slug, int number, String body, boolean dryRun) {
		if (dryRun) {
			log.info("[dry-run] note on {}!{}:\n{}", slug, number, body);
			return;
		}
		Retry.withBackoff(3, Duration.ofSeconds(5), () -> {
			CommandResult r = api(false, "POST", "projects/" + encode(slug) + "/merge_requests/" + number + "/notes",
					"body=" + body);
			if (!r.ok()) {
				throw new IllegalStateException("could not comment on MR " + slug + "!" + number + ": " + r.shortStderr());
			}
			return null;
		}, "note on " + slug + "!" + number, log);
	}

	@Override
	public String createPr(String slug, String base, String head, String title, String body, boolean dryRun) {
		if (dryRun) {
			log.info("[dry-run] MR create on {} title={}", slug, title);
			return "dry-run://mr/" + slug;
		}
		return Retry.withBackoff(3, Duration.ofSeconds(5), () -> {
			CommandResult r = api(false, "POST", "projects/" + encode(slug) + "/merge_requests", "source_branch=" + head,
					"target_branch=" + base, "title=" + title, "description=" + body);
			if (!r.ok()) {
				throw new IllegalStateException("could not create MR on " + slug + ": " + r.shortStderr());
			}
			return readMany(r.stdout(), RawMergeRequest.class).stream()
				.findFirst()
				.map(RawMergeRequest::webUrl)
				.orElse("created");
		}, "MR create on " + slug, log);
	}

	@Override
	public void closePr(String slug, int number, boolean dryRun) {
		if (dryRun) {
			log.info("[dry-run] MR close {}!{}", slug, number);
			return;
		}
		CommandResult r = api(false, "PUT", "projects/" + encode(slug) + "/merge_requests/" + number,
				"state_event=close");
		if (!r.ok()) {
			throw new IllegalStateException("could not close MR " + slug + "!" + number + ": " + r.shortStderr());
		}
	}

	@Override
	public void deleteBranch(String slug, String branch, boolean dryRun) {
		if (dryRun) {
			log.info("[dry-run] delete branch {} on {}", branch, slug);
			return;
		}
		// Best effort: the branch may already be gone.
		api(false, "DELETE", "projects/" + encode(slug) + "/repository/branches/" + encode(branch));
	}

	@Override
	public boolean mergePr(String slug, int number, boolean dryRun) {
		if (dryRun) {
			log.info("[dry-run] MR merge {}!{}", slug, number);
			return true;
		}
		CommandResult r = api(false, "PUT", "projects/" + encode(slug) + "/merge_requests/" + number + "/merge",
				"merge_when_pipeline_succeeds=false", "squash=true");
		if (r.ok()) {
			return true;
		}
		log.warn("MR merge {}!{} failed: {}", slug, number, r.shortStderr());
		return false;
	}

	@Override
	public void setStatus(String slug, String sha, CheckState state, String description, String targetUrl,
			boolean dryRun) {
		if (sha == null || sha.isBlank()) {
			log.warn("no head sha for {}, skipping status", slug);
			return;
		}
		if (dryRun) {
			log.info("[dry-run] status {} on {}@{}: {}", state, slug, sha, description);
			return;
		}
		List<String> fields = new ArrayList<>(List.of("state=" + gitlabState(state),
				"name=" + props.report().statusContext(), "description=" + description));
		if (targetUrl != null && !targetUrl.isBlank()) {
			fields.add("target_url=" + targetUrl);
		}
		CommandResult r = api(false, "POST", "projects/" + encode(slug) + "/statuses/" + sha,
				fields.toArray(String[]::new));
		if (!r.ok()) {
			log.warn("could not set status on {}@{}: {}", slug, sha, r.shortStderr());
		}
	}

	/** GitLab spells a failed pipeline state {@code failed}, not {@code failure}. */
	private static String gitlabState(CheckState state) {
		return switch (state) {
			case PENDING -> "pending";
			case SUCCESS -> "success";
			case FAILURE -> "failed";
		};
	}

	/**
	 * Builds a {@code glab api} invocation. Fields are passed with {@code --raw-field} so
	 * a description or branch name is never reinterpreted as a number, boolean, or JSON.
	 */
	private CommandResult api(boolean paginate, String method, String path, String... fields) {
		List<String> argv = new ArrayList<>();
		argv.add(cliBinary());
		argv.add("api");
		argv.add("--hostname");
		argv.add(host());
		argv.add("--method");
		argv.add(method);
		if (paginate) {
			argv.add("--paginate");
		}
		for (String f : fields) {
			argv.add("--raw-field");
			argv.add(f);
		}
		argv.add(path);
		return runner.run(null, timeout(), argv);
	}

	/**
	 * Reads however glab chose to frame the response: one array, several concatenated
	 * arrays from {@code --paginate}, or newline-delimited objects. Anything else would
	 * break on page two.
	 */
	<T> List<T> readMany(String json, Class<T> type) {
		List<T> out = new ArrayList<>();
		if (json == null || json.isBlank())
			return out;
		try (JsonParser parser = mapper.createParser(json)) {
			while (true) {
				JsonNode node = mapper.readTree(parser);
				if (node == null || node.isMissingNode())
					break;
				if (node.isArray()) {
					for (JsonNode child : node)
						out.add(mapper.treeToValue(child, type));
				}
				else if (node.isObject()) {
					out.add(mapper.treeToValue(node, type));
				}
			}
		}
		catch (JacksonException e) {
			throw new IllegalStateException("Failed to parse glab JSON: " + e.getMessage(), e);
		}
		return out;
	}

	/**
	 * GitLab addresses projects and branches by URL-encoded path, so slashes must become
	 * %2F.
	 */
	static String encode(String value) {
		return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
	}

	private Duration timeout() {
		return props.process().timeoutPerCommand();
	}

	private record RawProject(String path, @JsonProperty("path_with_namespace") String pathWithNamespace,
			@JsonProperty("default_branch") String defaultBranch, boolean archived, String visibility,
			@JsonProperty("forked_from_project") JsonNode forkedFromProject) {
	}

	private record RawMergeRequest(int iid, String title, @JsonProperty("web_url") String webUrl,
			@JsonProperty("source_branch") String sourceBranch, @JsonProperty("target_branch") String targetBranch,
			String sha, @JsonProperty("created_at") Instant createdAt, String state) {
	}

}

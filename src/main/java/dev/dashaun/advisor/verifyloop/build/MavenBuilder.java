package dev.dashaun.advisor.verifyloop.build;

import dev.dashaun.advisor.verifyloop.config.VerifyProperties;
import dev.dashaun.advisor.verifyloop.process.CommandResult;
import dev.dashaun.advisor.verifyloop.process.CommandRunner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Runs the pull request's own Maven build and finds what it produced.
 *
 * <p>
 * {@code clean verify} is a single invocation, not a build followed by a separate
 * package: {@code verify} already runs {@code package} and then the integration-test
 * phases after it, so asking for both would only repeat work.
 */
@Component
public class MavenBuilder {

	private static final Logger log = LoggerFactory.getLogger(MavenBuilder.class);

	/** How much of a failed build's output goes into the pull request comment. */
	private static final int OUTPUT_TAIL_LINES = 40;

	private final CommandRunner runner;

	private final JarInspector inspector;

	private final VerifyProperties props;

	public MavenBuilder(CommandRunner runner, JarInspector inspector, VerifyProperties props) {
		this.runner = runner;
		this.inspector = inspector;
		this.props = props;
	}

	/** True when the repository builds with Maven at all. */
	public boolean isMavenProject(Path repoDir) {
		return Files.isRegularFile(repoDir.resolve("pom.xml"));
	}

	public BuildOutcome build(Path repoDir) {
		return build(repoDir, props.build().goals());
	}

	/**
	 * The same build with different arguments, so the vulnerability baseline can be built
	 * with {@code package -DskipTests}. The baseline commit's tests are not this pull
	 * request's problem and only the jar is wanted.
	 */
	public BuildOutcome build(Path repoDir, List<String> arguments) {
		Instant start = Instant.now();
		List<String> argv = new ArrayList<>();
		argv.add(mavenCommand(repoDir));
		argv.add("-B");
		argv.addAll(arguments);
		// SERVER_PORT=0: a repository whose tests boot the application must grab a random
		// free port, never a fixed one - with repositories building in parallel, two
		// tests claiming the same port is a failure no code change caused.
		CommandResult r = runner.run(repoDir, props.build().timeout(), Map.of("SERVER_PORT", "0"), argv);
		Duration elapsed = Duration.between(start, Instant.now());
		if (!r.ok()) {
			log.warn("build failed in {} (exit {})", repoDir, r.exitCode());
			return BuildOutcome.failed(tail(r.combined()), elapsed);
		}
		Optional<Path> jar = findBootJar(repoDir);
		if (jar.isEmpty()) {
			// A green build that produced nothing deployable is a failure here, not a
			// success: there is no way to go on and nothing to smoke test.
			return BuildOutcome.failed("Build succeeded but produced no executable Spring Boot jar.", elapsed);
		}
		return new BuildOutcome(true, jar, inspector.requiredJavaVersion(jar.get()), tail(r.stdout()), elapsed);
	}

	/**
	 * Prefers the wrapper the repository ships. A repository that pins its Maven has
	 * pinned it for a reason, and the wrapper is what its own CI runs.
	 */
	public String mavenCommand(Path repoDir) {
		Path wrapper = repoDir.resolve("mvnw");
		return Files.isExecutable(wrapper) ? wrapper.toAbsolutePath().toString() : props.build().mavenBinary();
	}

	/**
	 * The largest executable Spring Boot jar under any {@code target/} directory.
	 *
	 * <p>
	 * Searching rather than assuming {@code target/<artifactId>-<version>.jar} is what
	 * handles a multi-module build, where most modules produce a plain library jar and
	 * exactly one produces the application. Size breaks the tie because a Boot fat jar
	 * carries its whole dependency set and a library jar does not.
	 */
	Optional<Path> findBootJar(Path repoDir) {
		try (var s = Files.walk(repoDir)) {
			return s.filter(Files::isRegularFile)
				.filter(p -> p.getFileName().toString().endsWith(".jar"))
				.filter(MavenBuilder::underTarget)
				.filter(p -> !p.getFileName().toString().endsWith("-sources.jar"))
				.filter(p -> !p.getFileName().toString().endsWith("-javadoc.jar"))
				.filter(inspector::isExecutableBootJar)
				.max(Comparator.comparingLong(MavenBuilder::sizeOf));
		}
		catch (IOException e) {
			log.warn("could not search {} for a jar: {}", repoDir, e.getMessage());
			return Optional.empty();
		}
	}

	/**
	 * Restricts the search to build output, so a jar committed under {@code src/} - a
	 * test fixture, a vendored dependency - is never mistaken for what this build
	 * produced.
	 */
	private static boolean underTarget(Path p) {
		for (Path segment : p) {
			if (segment.toString().equals("target"))
				return true;
		}
		return false;
	}

	private static long sizeOf(Path p) {
		try {
			return Files.size(p);
		}
		catch (IOException e) {
			return 0L;
		}
	}

	public static String tail(String output) {
		if (output == null || output.isBlank())
			return "";
		String[] lines = output.strip().split("\\R");
		int from = Math.max(0, lines.length - OUTPUT_TAIL_LINES);
		StringBuilder sb = new StringBuilder();
		for (int i = from; i < lines.length; i++)
			sb.append(lines[i]).append('\n');
		return sb.toString();
	}

	/**
	 * True when the repository declares a {@code smoke} Maven profile, which is the
	 * opt-in signal that it owns its own smoke tests.
	 */
	public boolean hasSmokeProfile(Path repoDir, String profileId) {
		Path pom = repoDir.resolve("pom.xml");
		if (!Files.isRegularFile(pom))
			return false;
		try {
			// Matching the text rather than parsing the POM is deliberate: a real answer
			// needs the effective POM, which means another full Maven invocation, and the
			// cost of being wrong is only which smoke test runs.
			return Files.readString(pom, StandardCharsets.UTF_8).contains("<id>" + profileId + "</id>");
		}
		catch (IOException e) {
			return false;
		}
	}

}

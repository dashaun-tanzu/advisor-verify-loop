package dev.dashaun.advisor.verifyloop.smoke;

import dev.dashaun.advisor.verifyloop.build.MavenBuilder;
import dev.dashaun.advisor.verifyloop.config.VerifyProperties;
import dev.dashaun.advisor.verifyloop.process.CommandResult;
import dev.dashaun.advisor.verifyloop.process.CommandRunner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Answers the only question that matters once the application is up: does it work?
 *
 * <p>
 * Two checks, in order of how much they are worth trusting.
 *
 * <ol>
 * <li>The repository's own {@code smoke} Maven profile, run against the deployed route.
 * This is the Spring Cloud Pipelines shape - the tests live with the application, and the
 * pipeline only supplies the URL.</li>
 * <li>Failing that, the actuator health endpoint. A weak signal, but it catches the thing
 * that actually breaks when a dependency upgrade goes wrong: the application no longer
 * starts.</li>
 * </ol>
 *
 * <p>
 * The fallback is not a placeholder. No repository in the fleet ships smoke tests today,
 * so a design that required them would report nothing at all on every repository, which
 * is worse than a weak signal on all of them.
 */
@Component
public class SmokeTester {

	private static final Logger log = LoggerFactory.getLogger(SmokeTester.class);

	private final CommandRunner runner;

	private final MavenBuilder maven;

	private final HealthProbe health;

	private final SmokeProperties smoke;

	private final VerifyProperties props;

	public boolean enabled() {
		return smoke.enabled();
	}

	public SmokeTester(CommandRunner runner, MavenBuilder maven, HealthProbe health, SmokeProperties smoke,
			VerifyProperties props) {
		this.runner = runner;
		this.maven = maven;
		this.health = health;
		this.smoke = smoke;
		this.props = props;
	}

	public SmokeResult test(Path repoDir, String url) {
		Instant start = Instant.now();
		// The health check runs first either way. A repository's own smoke tests assume a
		// reachable application, so failing them against one that never started would
		// report a test failure for what is really a deployment failure.
		HealthProbe.Outcome up = health.awaitHealthy(url);
		Duration waited = Duration.between(start, Instant.now());
		if (!up.healthy()) {
			return new SmokeResult(false, SmokeResult.Kind.HEALTH, up.detail(), waited);
		}
		if (!maven.hasSmokeProfile(repoDir, smoke.profile())) {
			return new SmokeResult(true, SmokeResult.Kind.HEALTH, up.detail(), waited);
		}
		return runProfile(repoDir, url, start);
	}

	private SmokeResult runProfile(Path repoDir, String url, Instant start) {
		List<String> argv = new ArrayList<>(List.of(maven.mavenCommand(repoDir), "-B", "verify", "-P" + smoke.profile(),
				"-D" + smoke.urlProperty() + "=" + url));
		CommandResult r = runner.run(repoDir, props.build().timeout(), argv);
		Duration elapsed = Duration.between(start, Instant.now());
		if (!r.ok()) {
			log.warn("smoke profile failed in {} (exit {})", repoDir, r.exitCode());
			return new SmokeResult(false, SmokeResult.Kind.MAVEN_PROFILE, MavenBuilder.tail(r.combined()), elapsed);
		}
		return new SmokeResult(true, SmokeResult.Kind.MAVEN_PROFILE, "mvn verify -P" + smoke.profile() + " passed",
				elapsed);
	}

}

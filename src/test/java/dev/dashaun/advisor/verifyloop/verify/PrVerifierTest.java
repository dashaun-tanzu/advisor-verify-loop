package dev.dashaun.advisor.verifyloop.verify;

import dev.dashaun.advisor.verifyloop.build.BuildOutcome;
import dev.dashaun.advisor.verifyloop.build.MavenBuilder;
import dev.dashaun.advisor.verifyloop.cf.CfClient;
import dev.dashaun.advisor.verifyloop.cf.Deployment;
import dev.dashaun.advisor.verifyloop.config.LoopProperties;
import dev.dashaun.advisor.verifyloop.forge.Forge;
import dev.dashaun.advisor.verifyloop.forge.ForgeClient;
import dev.dashaun.advisor.verifyloop.forge.model.PrSummary;
import dev.dashaun.advisor.verifyloop.git.GitClient;
import dev.dashaun.advisor.verifyloop.pipeline.StageCoordinator;
import dev.dashaun.advisor.verifyloop.process.CommandResult;
import dev.dashaun.advisor.verifyloop.process.CommandRunner;
import dev.dashaun.advisor.verifyloop.scan.CveScan;
import dev.dashaun.advisor.verifyloop.scan.CveScanner;
import dev.dashaun.advisor.verifyloop.smoke.SmokeResult;
import dev.dashaun.advisor.verifyloop.smoke.SmokeTester;
import dev.dashaun.advisor.verifyloop.support.TestProperties;
import dev.dashaun.advisor.verifyloop.ui.ActivityReporter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PrVerifierTest {

	@TempDir
	Path workspace;

	@Test
	void long_branch_space_leaves_room_for_the_random_route_suffix() {
		String slug = "acme/underwriting-service";
		PrSummary pr = new PrSummary(1, "[AdvisorBot] Upgrade", "https://example/1",
				"advisorbot/upgrade-20261215-033651", "head", "main", Instant.now(), "open");
		var props = TestProperties.verify(workspace);
		var cfProps = TestProperties.cf(workspace.resolve("cf.json"));
		ForgeClient forge = mock(ForgeClient.class);
		when(forge.forge()).thenReturn(Forge.GITHUB);
		Path repo = props.repoDir(slug);
		MavenBuilder maven = mock(MavenBuilder.class);
		when(maven.isMavenProject(repo)).thenReturn(true);
		when(maven.build(repo)).thenReturn(new BuildOutcome(true, Optional.of(repo.resolve("app.jar")),
				Optional.of(25), "", Duration.ZERO));

		// Replay the suffix that made the original route 64 characters long.
		String suffix = "-accountable-kookaburra-hp";
		CommandRunner runner = (dir, timeout, env, argv) -> {
			if (argv.get(1).equals("push")) {
				assertThat(argv).contains("--random-route");
				assertThat(argv.get(2) + suffix).hasSizeLessThanOrEqualTo(63);
			}
			String output = argv.get(1).equals("app") && argv.size() == 3
					? "routes: " + argv.get(2) + suffix + ".example" : "";
			return new CommandResult(0, output, "", Duration.ZERO);
		};
		var verifier = new PrVerifier(mock(GitClient.class), maven, new CfClient(runner, cfProps, props),
				mock(SmokeTester.class), mock(CveScanner.class), cfProps, props, mock(ActivityReporter.class),
				StageCoordinator.direct());

		VerifyOutcome outcome = verifier.verify(forge, slug, pr, Map.of(), false);

		assertThat(outcome.passed()).isTrue();
		Deployment deployment = outcome.deployment().orElseThrow();
		assertThat(deployment.space()).isEqualTo("riting-service-upgrade-20261215-033651");
		assertThat(deployment.route()).contains(deployment.app() + suffix + ".example");
	}

	@Test
	void live_verify_overlaps_cve_scan_with_cf_push_and_tears_down_asynchronously() throws Exception {
		var verifyProps = TestProperties.verify(workspace);
		var cfProps = TestProperties.cf(workspace.resolve("cf.json"));
		var stages = new StageCoordinator(new LoopProperties(true, 2, 0, 0, "default"));
		try {
			ForgeClient forge = mock(ForgeClient.class);
			when(forge.forge()).thenReturn(Forge.GITHUB);
			GitClient git = mock(GitClient.class);
			MavenBuilder maven = mock(MavenBuilder.class);
			CfClient cf = mock(CfClient.class);
			SmokeTester smoke = mock(SmokeTester.class);
			CveScanner cves = mock(CveScanner.class);
			ActivityReporter reporter = new ActivityReporter(new PrintStream(new ByteArrayOutputStream()),
					new SimpleMeterRegistry());

			Path repoDir = verifyProps.repoDir("acme/app");
			Path jar = Files.createDirectories(repoDir.resolve("target")).resolve("app.jar");
			Files.writeString(jar, "jar");

			PrSummary pr = new PrSummary(7, "[AdvisorBot] Upgrade", "https://example/7",
					"advisorbot/upgrade-20261213-120000", "head-sha", "main", Instant.now(), "open");

			when(git.headSha(repoDir)).thenReturn("head-sha");
			when(maven.isMavenProject(repoDir)).thenReturn(true);
			when(maven.build(repoDir))
				.thenReturn(new BuildOutcome(true, Optional.of(jar), Optional.of(25), "", Duration.ofSeconds(1)));
			when(cves.enabled()).thenReturn(true);

			// Both scan and cf.push must enter concurrently to release the shared latch.
			CountDownLatch overlap = new CountDownLatch(2);
			CveScan expectedScan = CveScan.withoutBaseline(List.of(), "none", "trivy 0.77.0");
			when(cves.scan(forge, "acme/app", pr, repoDir, jar)).thenAnswer(inv -> {
				overlap.countDown();
				assertThat(overlap.await(5, TimeUnit.SECONDS))
					.as("CVE scan should run concurrently with cf.push")
					.isTrue();
				return Optional.of(expectedScan);
			});

			when(cf.ensureOrg(any(), anyString())).thenReturn(true);
			when(cf.createAndTargetSpace(any(), anyString(), anyString())).thenReturn(true);
			when(cf.push(any(), anyString(), anyString(), anyString(), eq(jar), eq(Optional.of(25)), anyBoolean()))
				.thenAnswer(inv -> {
					overlap.countDown();
					assertThat(overlap.await(5, TimeUnit.SECONDS))
						.as("cf.push should run concurrently with CVE scan")
						.isTrue();
					String org = inv.getArgument(1);
					String space = inv.getArgument(2);
					String app = inv.getArgument(3);
					return new Deployment(true, org, space, app, Optional.of("app.example"), "",
							Optional.of("droplet-1"));
				});

			when(smoke.enabled()).thenReturn(true);
			when(smoke.test(repoDir, "https://app.example"))
				.thenReturn(new SmokeResult(true, SmokeResult.Kind.HEALTH, "UP", Duration.ofMillis(10)));

			CountDownLatch teardownGate = new CountDownLatch(1);
			AtomicBoolean tornDown = new AtomicBoolean(false);
			doAnswer(inv -> {
				assertThat(teardownGate.await(5, TimeUnit.SECONDS)).isTrue();
				tornDown.set(true);
				return null;
			}).when(cf).deleteSpace(any(), anyString(), anyString());

			PrVerifier verifier = new PrVerifier(git, maven, cf, smoke, cves, cfProps, verifyProps, reporter, stages);
			VerifyOutcome outcome = verifier.verify(forge, "acme/app", pr, Map.of("CF_HOME", "/tmp/cf"), false, false);

			assertThat(outcome.passed()).isTrue();
			assertThat(outcome.cves()).contains(expectedScan);
			// verify() returned without waiting for the asynchronous space deletion.
			assertThat(tornDown).isFalse();
			teardownGate.countDown();
			stages.awaitBackgroundTasks();
			assertThat(tornDown).isTrue();
		}
		finally {
			stages.close();
		}
	}

}

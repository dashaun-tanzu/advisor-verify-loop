package dev.dashaun.advisor.verifyloop.pipeline;

import dev.dashaun.advisor.verifyloop.advisor.AdvisorClient;
import dev.dashaun.advisor.verifyloop.advisor.AdvisorEnv;
import dev.dashaun.advisor.verifyloop.advisor.AdvisorErrorClassifier;
import dev.dashaun.advisor.verifyloop.advisor.AdvisorOutcome;
import dev.dashaun.advisor.verifyloop.advisor.AdvisorRunResult;
import dev.dashaun.advisor.verifyloop.advisor.BuildConfigStatus;
import dev.dashaun.advisor.verifyloop.advisor.UnmappedDependencyScanner;
import dev.dashaun.advisor.verifyloop.build.BuildOutcome;
import dev.dashaun.advisor.verifyloop.cf.CfClient;
import dev.dashaun.advisor.verifyloop.cf.Deployment;
import dev.dashaun.advisor.verifyloop.cf.SpaceReaper;
import dev.dashaun.advisor.verifyloop.config.AdvisorProperties;
import dev.dashaun.advisor.verifyloop.config.VerifyProperties;
import dev.dashaun.advisor.verifyloop.forge.Forge;
import dev.dashaun.advisor.verifyloop.forge.ForgeClient;
import dev.dashaun.advisor.verifyloop.forge.model.PrSummary;
import dev.dashaun.advisor.verifyloop.git.GitClient;
import dev.dashaun.advisor.verifyloop.mapping.MappingSnapshots;
import dev.dashaun.advisor.verifyloop.mapping.MappingStore;
import dev.dashaun.advisor.verifyloop.process.CommandResult;
import dev.dashaun.advisor.verifyloop.support.TestProperties;
import dev.dashaun.advisor.verifyloop.telemetry.AdvisorTelemetry;
import dev.dashaun.advisor.verifyloop.ui.ActivityReporter;
import dev.dashaun.advisor.verifyloop.verify.PrVerifier;
import dev.dashaun.advisor.verifyloop.verify.Verdict;
import dev.dashaun.advisor.verifyloop.verify.VerifyOutcome;
import dev.dashaun.advisor.verifyloop.verify.VerifyReport;
import dev.dashaun.advisor.verifyloop.verify.VerifyState;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RepoProcessorTest {

	private static final Instant NOW = Instant.parse("2026-12-13T12:00:00Z");

	private static final String ABC_SHA256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";

	@TempDir
	Path workspace;

	private AdvisorProperties advisorProps;

	private VerifyProperties verifyProps;

	private ForgeClient forge;

	private GitClient git;

	private AdvisorClient advisor;

	private MappingStore mappings;

	private AdvisorEnv advisorEnv;

	private MappingSnapshots snapshots;

	private NoOpCache noOps;

	private SimpleMeterRegistry meters;

	private AdvisorTelemetry telemetry;

	private PrVerifier verifier;

	private VerifyState state;

	private VerifyReport report;

	private CfClient cf;

	private SpaceReaper reaper;

	private ActivityReporter reporter;

	private RepoProcessor processor;

	@BeforeEach
	void setUp() {
		// Isolate upgrade processing unless a test explicitly enables the follow-up patch.
		advisorProps = TestProperties.at(workspace, 1, false);
		verifyProps = TestProperties.verify(workspace);
		forge = mock(ForgeClient.class);
		when(forge.forge()).thenReturn(Forge.GITHUB);
		when(forge.host()).thenReturn("github.com");
		when(forge.listOpenPrsByPrefix(anyString(), anyString())).thenReturn(List.of());
		git = mock(GitClient.class);
		when(git.headSha(any())).thenReturn("commit-1");
		advisor = mock(AdvisorClient.class);
		when(advisor.version()).thenReturn("1.7.3");
		meters = new SimpleMeterRegistry();
		telemetry = new AdvisorTelemetry(ObservationRegistry.NOOP, meters);
		advisorEnv = new AdvisorEnv(advisorProps);
		mappings = new MappingStore(advisorProps, advisor, telemetry, advisorEnv);
		snapshots = new MappingSnapshots(advisorProps);
		Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
		noOps = new NoOpCache(advisorProps, clock, Duration.ofMinutes(30));
		verifier = mock(PrVerifier.class);
		state = mock(VerifyState.class);
		report = mock(VerifyReport.class);
		cf = mock(CfClient.class);
		reaper = mock(SpaceReaper.class);
		reporter = new ActivityReporter(new PrintStream(new ByteArrayOutputStream()), meters);

		processor = new RepoProcessor(advisorProps, verifyProps, TestProperties.loop(), TestProperties.prod(), git,
				advisor, new AdvisorErrorClassifier(advisorProps), new UnmappedDependencyScanner(advisorProps),
				mappings, advisorEnv, snapshots, noOps, telemetry, verifier, state, report, cf, reaper, reporter,
				StageCoordinator.direct(), clock);
	}

	private Path prepareRepo(String slug) throws IOException {
		Path repoDir = verifyProps.repoDir(slug);
		Files.createDirectories(repoDir);
		Files.writeString(repoDir.resolve("pom.xml"), "abc");
		return repoDir;
	}

	@Test
	void fresh_pr_skips_before_cloning_or_fetching() {
		PrSummary fresh = new PrSummary(7, "[AdvisorBot] Spring Boot upgrade + patch", "https://example/7",
				"advisorbot/upgrade-1", "sha", "main", NOW.minus(Duration.ofHours(1)), "open");
		when(forge.listOpenPrsByPrefix("acme/app", "[AdvisorBot]")).thenReturn(List.of(fresh));

		processor.process(forge, "acme/app", "main", true);

		verify(git, never()).ensureFresh(any(), anyString(), any(), anyString());
		verify(forge, never()).getDefaultBranch(anyString());
		verify(advisor, never()).upgradePlanApplySquashAll(any());
		verify(advisor, never()).upgradePlanGet(any());
	}

	@Test
	void verified_no_op_results_are_cached_across_passes_and_restore_build_config_for_patch() throws Exception {
		Path repoDir = prepareRepo("acme/app");
		doAnswer(inv -> {
			Path advisorDir = Files.createDirectories(repoDir.resolve("target/.advisor"));
			Files.writeString(advisorDir.resolve("build-config.json"), "{}");
			Files.writeString(advisorDir.resolve("inputs-hashes.json"), """
					{"pom.xml":"%s"}
					""".formatted(ABC_SHA256));
			return new AdvisorRunResult(AdvisorOutcome.NO_UPGRADE_AVAILABLE,
					new CommandResult(0, "", "", Duration.ZERO), List.of(), Optional.of(List.of()),
					BuildConfigStatus.GENERATED, 0);
		}).when(advisor).upgradePlanApplySquashAll(repoDir);

		doAnswer(inv -> {
			// Simulate git clean -fdx deleting target/.advisor during resetTo.
			Files.deleteIfExists(repoDir.resolve("target/.advisor/build-config.json"));
			Files.deleteIfExists(repoDir.resolve("target/.advisor/inputs-hashes.json"));
			return null;
		}).when(git).resetTo(repoDir, "main");

		AtomicBoolean buildConfigPresentDuringPatch = new AtomicBoolean(false);
		doAnswer(inv -> {
			buildConfigPresentDuringPatch.set(Files.exists(repoDir.resolve("target/.advisor/build-config.json"))
					&& Files.exists(repoDir.resolve("target/.advisor/inputs-hashes.json")));
			return new AdvisorRunResult(AdvisorOutcome.NO_UPGRADE_AVAILABLE,
					new CommandResult(0, "", "", Duration.ZERO), List.of(), Optional.empty(),
					BuildConfigStatus.REUSED, 0);
		}).when(advisor).patchApply(repoDir);
		when(git.hasChanges(repoDir)).thenReturn(false);

		// First pass: misses cache, restores build-config before patch, caches both no-ops.
		processor.process(forge, "acme/app", "main", true);
		assertThat(buildConfigPresentDuringPatch).isTrue();
		verify(advisor, times(1)).upgradePlanApplySquashAll(repoDir);
		verify(advisor, never()).upgradePlanGet(repoDir);
		verify(advisor, times(1)).patchApply(repoDir);
		verify(advisor, never()).buildConfigGet(any());

		// Second pass: both upgrade and patch hit the NoOpCache and skip Advisor entirely.
		processor.process(forge, "acme/app", "main", true);
		verify(advisor, times(1)).upgradePlanApplySquashAll(repoDir);
		verify(advisor, times(1)).patchApply(repoDir);
		assertThat(meters.get("advisor.loop.no_op_cache")
			.tags("operation", "upgrade", "outcome", "hit")
			.counter()
			.count()).isEqualTo(1.0);
		assertThat(meters.get("advisor.loop.no_op_cache")
			.tags("operation", "patch", "outcome", "hit")
			.counter()
			.count()).isEqualTo(1.0);
	}

	@Test
	void direct_apply_with_transitive_missing_mappings_skips_upgrade_plan_get_and_mapping_generation()
			throws Exception {
		Path repoDir = prepareRepo("acme/app");
		AdvisorRunResult appliedWithWarnings = new AdvisorRunResult(AdvisorOutcome.OK,
				new CommandResult(10, "Successfully applied upgrade.\n", "", Duration.ZERO), List.of(),
				Optional.of(List.of("com.netflix.eureka:eureka-core")), BuildConfigStatus.GENERATED, 2);
		when(advisor.upgradePlanApplySquashAll(repoDir)).thenReturn(appliedWithWarnings);
		when(git.hasChanges(repoDir)).thenReturn(true);
		when(verifier.verify(eq(forge), eq("acme/app"), any(), any(), eq(true), eq(false)))
			.thenReturn(VerifyOutcome.skipped("acme/app", 0, "advisorbot/upgrade-1", "commit-1", "dry run"));

		processor.process(forge, "acme/app", "main", true);

		verify(advisor, never()).mappingCreate(any(), anyString());
		verify(advisor, never()).upgradePlanGet(repoDir);
		verify(advisor, times(1)).upgradePlanApplySquashAll(repoDir);
		verify(advisor, never()).patchApply(repoDir);
		verify(verifier).verify(eq(forge), eq("acme/app"), any(), any(), eq(true), eq(false));
	}

	@Test
	void multi_pass_and_patch_after_upgrade_run_when_enabled() throws Exception {
		advisorProps = TestProperties.at(workspace, 3, true);
		processor = new RepoProcessor(advisorProps, verifyProps, TestProperties.loop(), TestProperties.prod(), git,
				advisor, new AdvisorErrorClassifier(advisorProps), new UnmappedDependencyScanner(advisorProps),
				mappings, advisorEnv, snapshots, noOps, telemetry, verifier, state, report, cf, reaper, reporter,
				StageCoordinator.direct(), Clock.fixed(NOW, ZoneOffset.UTC));
		Path repoDir = prepareRepo("acme/app");
		AdvisorRunResult pass1 = new AdvisorRunResult(AdvisorOutcome.OK,
				new CommandResult(0, "applied", "", Duration.ZERO), List.of(), Optional.of(List.of()),
				BuildConfigStatus.GENERATED, 1);
		AdvisorRunResult done = new AdvisorRunResult(AdvisorOutcome.NO_UPGRADE_AVAILABLE,
				new CommandResult(0, "", "", Duration.ZERO), List.of(), Optional.of(List.of()),
				BuildConfigStatus.REUSED, 0);
		when(advisor.upgradePlanApplySquashAll(repoDir)).thenReturn(pass1, done);
		when(advisor.patchApply(repoDir)).thenReturn(
				new AdvisorRunResult(AdvisorOutcome.OK, new CommandResult(0, "patched", "", Duration.ZERO), List.of()));
		when(git.hasChanges(repoDir)).thenReturn(true);
		when(verifier.verify(eq(forge), eq("acme/app"), any(), any(), eq(true), eq(false)))
			.thenReturn(VerifyOutcome.skipped("acme/app", 0, "advisorbot/upgrade-1", "commit-1", "dry run"));

		processor.process(forge, "acme/app", "main", true);

		verify(advisor, never()).upgradePlanGet(repoDir);
		verify(advisor, times(2)).upgradePlanApplySquashAll(repoDir);
		verify(advisor).patchApply(repoDir);
	}

	@Test
	void green_live_run_promotes_verified_droplet_before_tearing_down_verify_space() throws Exception {
		Path repoDir = prepareRepo("acme/app");
		AdvisorRunResult applied = new AdvisorRunResult(AdvisorOutcome.OK,
				new CommandResult(0, "applied", "", Duration.ZERO), List.of(), Optional.of(List.of()),
				BuildConfigStatus.GENERATED, 1);
		when(advisor.upgradePlanApplySquashAll(repoDir)).thenReturn(applied);
		when(git.hasChanges(repoDir)).thenReturn(true);
		String expectedBranch = "advisorbot/upgrade-20261213-120000";
		PrSummary openedPr = new PrSummary(42, "[AdvisorBot] Spring Boot upgrade", "https://example/42", expectedBranch,
				"head-sha", "main", NOW, "open");
		when(forge.listOpenPrsByPrefix("acme/app", "[AdvisorBot]")).thenReturn(List.of(), List.of(openedPr));
		when(cf.home("acme/app")).thenReturn(Map.of("CF_HOME", "/tmp/cf-app"));
		Deployment verifyDep = new Deployment(true, "acme", "app-verify-space", "app-verify-space",
				Optional.of("verify.example"), "", Optional.of("droplet-verified-1"));
		VerifyOutcome passed = new VerifyOutcome(Verdict.PASSED, "acme/app", 42, expectedBranch, "head-sha",
				Optional.of(new BuildOutcome(true, Optional.of(repoDir.resolve("target/app.jar")), Optional.of(17), "",
						Duration.ofSeconds(2))),
				Optional.of(verifyDep), Optional.empty(), "", Optional.empty());
		when(verifier.verify(eq(forge), eq("acme/app"), eq(openedPr), any(), eq(false), eq(true))).thenReturn(passed);
		when(report.comment(passed)).thenReturn("ok");
		when(report.statusDescription(passed)).thenReturn("passed");
		when(forge.mergePr("acme/app", 42, false)).thenReturn(true);
		when(cf.prodDeploy(any(), eq("dashaun-group"), eq("prod"), eq("app"), eq(repoDir), eq(Optional.of(17)),
				eq(Optional.of("droplet-verified-1"))))
			.thenReturn(new Deployment(true, "dashaun-group", "prod", "app", Optional.of("app.apps.internal"), "",
					Optional.of("droplet-prod-1")));

		processor.process(forge, "acme/app", "main", false);

		verify(advisor, never()).upgradePlanGet(repoDir);
		InOrder order = inOrder(verifier, cf);
		order.verify(verifier).verify(eq(forge), eq("acme/app"), eq(openedPr), any(), eq(false), eq(true));
		order.verify(cf)
			.prodDeploy(any(), eq("dashaun-group"), eq("prod"), eq("app"), eq(repoDir), eq(Optional.of(17)),
					eq(Optional.of("droplet-verified-1")));
		order.verify(verifier)
			.teardownSpace(eq(forge), eq("acme/app"), eq(openedPr), any(), eq("acme"), eq("app-verify-space"));
	}

	@Test
	void blocked_apply_with_missing_mappings_batches_validates_and_retries_apply() throws Exception {
		Path repoDir = prepareRepo("acme/app");
		AdvisorRunResult blocked = new AdvisorRunResult(AdvisorOutcome.BLOCKED,
				new CommandResult(10, "", "", Duration.ZERO), List.of(),
				Optional.of(List.of("io.acme:one", "io.acme:two")));
		AdvisorRunResult unblocked = new AdvisorRunResult(AdvisorOutcome.OK,
				new CommandResult(0, "- Step 1:\n", "", Duration.ZERO), List.of(), Optional.of(List.of()),
				BuildConfigStatus.REUSED, 1);
		AdvisorRunResult applied = new AdvisorRunResult(AdvisorOutcome.OK,
				new CommandResult(0, "applied", "", Duration.ZERO), List.of());
		when(advisor.upgradePlanApplySquashAll(repoDir)).thenReturn(blocked, applied);
		when(advisor.upgradePlanGet(repoDir)).thenReturn(unblocked);
		doAnswer(inv -> {
			Path work = inv.getArgument(0);
			String coord = inv.getArgument(1);
			String name = coord.substring(coord.indexOf(':') + 1);
			Path out = Files.createDirectories(work.resolve(".advisor/mappings"));
			Files.writeString(out.resolve(name + ".json"),
					"{\"slug\":\"" + name + "\",\"coordinates\":[\"" + coord + "\"]}");
			return new CommandResult(0, "created", "", Duration.ZERO);
		}).when(advisor).mappingCreate(any(), anyString());
		when(git.hasChanges(repoDir)).thenReturn(false);

		processor.process(forge, "acme/app", "main", true);

		verify(advisor, times(2)).mappingCreate(any(), anyString());
		assertThat(advisorProps.mappingsDir().resolve("one.json")).exists();
		assertThat(advisorProps.mappingsDir().resolve("two.json")).exists();
		verify(advisor, times(1)).upgradePlanGet(repoDir);
		verify(advisor, times(2)).upgradePlanApplySquashAll(repoDir);
		verify(verifier, never()).verify(any(), anyString(), any(), any(), anyBoolean(), anyBoolean());
	}

	@Test
	void demo_base_branch_is_created_from_main_and_used_for_pr_merge_and_prod() throws Exception {
		RepoProcessor demoProcessor = new RepoProcessor(advisorProps, verifyProps, TestProperties.loop("demo/{date}"),
				TestProperties.prod(), git, advisor, new AdvisorErrorClassifier(advisorProps),
				new UnmappedDependencyScanner(advisorProps), mappings, advisorEnv, snapshots, noOps, telemetry,
				verifier, state, report, cf, reaper, reporter, StageCoordinator.direct(),
				Clock.fixed(NOW, ZoneOffset.UTC));
		Path repoDir = prepareRepo("dashaun-group/quote-service");
		when(git.hasRemoteBranch(repoDir, "demo/2026-12-13")).thenReturn(false);
		AdvisorRunResult applied = new AdvisorRunResult(AdvisorOutcome.OK,
				new CommandResult(0, "applied", "", Duration.ZERO), List.of(), Optional.of(List.of()),
				BuildConfigStatus.GENERATED, 1);
		when(advisor.upgradePlanApplySquashAll(repoDir)).thenReturn(applied);
		when(git.hasChanges(repoDir)).thenReturn(true);
		String expectedHead = "advisorbot/upgrade-20261213-120000";
		PrSummary openedPr = new PrSummary(99, "[AdvisorBot] Spring Boot upgrade", "https://example/99", expectedHead,
				"head-sha", "demo/2026-12-13", NOW, "open");
		when(forge.listOpenPrsByPrefix("dashaun-group/quote-service", "[AdvisorBot]")).thenReturn(List.of(),
				List.of(openedPr));
		when(cf.home("dashaun-group/quote-service")).thenReturn(Map.of("CF_HOME", "/tmp/cf-quote"));
		Deployment verifyDep = new Deployment(true, "dashaun-group", "quote-service-upgrade", "quote-service-upgrade",
				Optional.of("verify.example"), "", Optional.of("droplet-1"));
		VerifyOutcome passed = new VerifyOutcome(Verdict.PASSED, "dashaun-group/quote-service", 99, expectedHead,
				"head-sha",
				Optional.of(new BuildOutcome(true, Optional.of(repoDir.resolve("target/app.jar")), Optional.of(17), "",
						Duration.ofSeconds(2))),
				Optional.of(verifyDep), Optional.empty(), "", Optional.empty());
		when(verifier.verify(eq(forge), eq("dashaun-group/quote-service"), eq(openedPr), any(), eq(false), eq(true)))
			.thenReturn(passed);
		when(report.comment(passed)).thenReturn("ok");
		when(report.statusDescription(passed)).thenReturn("passed");
		when(forge.mergePr("dashaun-group/quote-service", 99, false)).thenReturn(true);
		when(cf.prodDeploy(any(), eq("dashaun-group"), eq("prod"), eq("quote-service"), eq(repoDir),
				eq(Optional.of(17)), eq(Optional.of("droplet-1"))))
			.thenReturn(new Deployment(true, "dashaun-group", "prod", "quote-service",
					Optional.of("quote-service.apps.internal"), "", Optional.of("droplet-prod-1")));

		demoProcessor.process(forge, "dashaun-group/quote-service", "main", false);

		verify(git).sync(forge, "dashaun-group/quote-service", repoDir);
		verify(git).resetTo(repoDir, "main");
		verify(git).createBranchFrom(repoDir, "demo/2026-12-13", "main", false);
		verify(forge).setDefaultBranch("dashaun-group/quote-service", "demo/2026-12-13", false);
		verify(forge).createPr(eq("dashaun-group/quote-service"), eq("demo/2026-12-13"), eq(expectedHead), anyString(),
				anyString(), eq(false));
		verify(forge).mergePr("dashaun-group/quote-service", 99, false);
		verify(forge).deleteBranch("dashaun-group/quote-service", expectedHead, false);
		verify(forge, never()).deleteBranch("dashaun-group/quote-service", "demo/2026-12-13", false);
		verify(forge, never()).deleteBranch("dashaun-group/quote-service", "main", false);
		verify(cf).prodDeploy(any(), eq("dashaun-group"), eq("prod"), eq("quote-service"), eq(repoDir),
				eq(Optional.of(17)), eq(Optional.of("droplet-1")));
	}

	@Test
	void existing_demo_branch_is_reused_without_recreating_or_switching_when_already_default() throws Exception {
		RepoProcessor demoProcessor = new RepoProcessor(advisorProps, verifyProps, TestProperties.loop("demo/{date}"),
				TestProperties.prod(), git, advisor, new AdvisorErrorClassifier(advisorProps),
				new UnmappedDependencyScanner(advisorProps), mappings, advisorEnv, snapshots, noOps, telemetry,
				verifier, state, report, cf, reaper, reporter, StageCoordinator.direct(),
				Clock.fixed(NOW, ZoneOffset.UTC));
		Path repoDir = prepareRepo("dashaun-group/quote-service");
		when(git.hasRemoteBranch(repoDir, "demo/2026-12-13")).thenReturn(true);
		when(advisor.upgradePlanApplySquashAll(repoDir)).thenReturn(new AdvisorRunResult(
				AdvisorOutcome.NO_UPGRADE_AVAILABLE, new CommandResult(0, "", "", Duration.ZERO), List.of()));
		when(advisor.patchApply(repoDir)).thenReturn(new AdvisorRunResult(AdvisorOutcome.NO_UPGRADE_AVAILABLE,
				new CommandResult(0, "", "", Duration.ZERO), List.of()));
		when(git.hasChanges(repoDir)).thenReturn(false);

		demoProcessor.process(forge, "dashaun-group/quote-service", "demo/2026-12-13", false);

		verify(git).sync(forge, "dashaun-group/quote-service", repoDir);
		verify(git, times(2)).resetTo(repoDir, "demo/2026-12-13");
		verify(git, never()).createBranchFrom(any(), anyString(), anyString(), anyBoolean());
		verify(forge, never()).setDefaultBranch(anyString(), anyString(), anyBoolean());
	}

	@Test
	void existing_demo_branch_switches_default_branch_when_repo_still_defaults_to_main() throws Exception {
		RepoProcessor demoProcessor = new RepoProcessor(advisorProps, verifyProps, TestProperties.loop("demo/{date}"),
				TestProperties.prod(), git, advisor, new AdvisorErrorClassifier(advisorProps),
				new UnmappedDependencyScanner(advisorProps), mappings, advisorEnv, snapshots, noOps, telemetry,
				verifier, state, report, cf, reaper, reporter, StageCoordinator.direct(),
				Clock.fixed(NOW, ZoneOffset.UTC));
		Path repoDir = prepareRepo("dashaun-group/quote-service");
		when(git.hasRemoteBranch(repoDir, "demo/2026-12-13")).thenReturn(true);
		when(advisor.upgradePlanApplySquashAll(repoDir)).thenReturn(new AdvisorRunResult(
				AdvisorOutcome.NO_UPGRADE_AVAILABLE, new CommandResult(0, "", "", Duration.ZERO), List.of()));
		when(advisor.patchApply(repoDir)).thenReturn(new AdvisorRunResult(AdvisorOutcome.NO_UPGRADE_AVAILABLE,
				new CommandResult(0, "", "", Duration.ZERO), List.of()));
		when(git.hasChanges(repoDir)).thenReturn(false);

		demoProcessor.process(forge, "dashaun-group/quote-service", "main", false);

		verify(git, never()).createBranchFrom(any(), anyString(), anyString(), anyBoolean());
		verify(forge).setDefaultBranch("dashaun-group/quote-service", "demo/2026-12-13", false);
	}

	@Test
	void demo_branch_is_not_created_on_repositories_without_build_files() throws Exception {
		RepoProcessor demoProcessor = new RepoProcessor(advisorProps, verifyProps, TestProperties.loop("demo/{date}"),
				TestProperties.prod(), git, advisor, new AdvisorErrorClassifier(advisorProps),
				new UnmappedDependencyScanner(advisorProps), mappings, advisorEnv, snapshots, noOps, telemetry,
				verifier, state, report, cf, reaper, reporter, StageCoordinator.direct(),
				Clock.fixed(NOW, ZoneOffset.UTC));
		Path repoDir = verifyProps.repoDir("dashaun-group/.github");
		Files.createDirectories(repoDir);
		when(git.hasRemoteBranch(repoDir, "demo/2026-12-13")).thenReturn(false);

		demoProcessor.process(forge, "dashaun-group/.github", "main", false);

		verify(git).sync(forge, "dashaun-group/.github", repoDir);
		verify(git, never()).createBranchFrom(any(), anyString(), anyString(), anyBoolean());
		verify(forge, never()).setDefaultBranch(anyString(), anyString(), anyBoolean());
		verify(advisor, never()).upgradePlanApplySquashAll(any());
	}

	@Test
	void demo_branch_seeds_from_main_if_default_branch_was_left_on_older_demo_branch() throws Exception {
		RepoProcessor demoProcessor = new RepoProcessor(advisorProps, verifyProps, TestProperties.loop("demo/{date}"),
				TestProperties.prod(), git, advisor, new AdvisorErrorClassifier(advisorProps),
				new UnmappedDependencyScanner(advisorProps), mappings, advisorEnv, snapshots, noOps, telemetry,
				verifier, state, report, cf, reaper, reporter, StageCoordinator.direct(),
				Clock.fixed(NOW, ZoneOffset.UTC));
		Path repoDir = prepareRepo("dashaun-group/quote-service");
		when(git.hasRemoteBranch(repoDir, "demo/2026-12-13")).thenReturn(false);
		when(git.hasRemoteBranch(repoDir, "main")).thenReturn(true);
		when(advisor.upgradePlanApplySquashAll(repoDir)).thenReturn(new AdvisorRunResult(
				AdvisorOutcome.NO_UPGRADE_AVAILABLE, new CommandResult(0, "", "", Duration.ZERO), List.of()));
		when(advisor.patchApply(repoDir)).thenReturn(new AdvisorRunResult(AdvisorOutcome.NO_UPGRADE_AVAILABLE,
				new CommandResult(0, "", "", Duration.ZERO), List.of()));
		when(git.hasChanges(repoDir)).thenReturn(false);

		demoProcessor.process(forge, "dashaun-group/quote-service", "demo/2026-12-01", true);

		verify(git).resetTo(repoDir, "main");
		verify(git).createBranchFrom(repoDir, "demo/2026-12-13", "main", true);
		verify(forge).setDefaultBranch("dashaun-group/quote-service", "demo/2026-12-13", true);
	}

	@Test
	void open_prs_targeting_other_base_branches_do_not_skip_or_get_closed() throws Exception {
		RepoProcessor demoProcessor = new RepoProcessor(advisorProps, verifyProps, TestProperties.loop("demo/{date}"),
				TestProperties.prod(), git, advisor, new AdvisorErrorClassifier(advisorProps),
				new UnmappedDependencyScanner(advisorProps), mappings, advisorEnv, snapshots, noOps, telemetry,
				verifier, state, report, cf, reaper, reporter, StageCoordinator.direct(),
				Clock.fixed(NOW, ZoneOffset.UTC));
		Path repoDir = prepareRepo("dashaun-group/quote-service");
		PrSummary freshOther = new PrSummary(5, "[AdvisorBot] Spring Boot upgrade", "https://example/5",
				"advisorbot/upgrade-old1", "sha1", "demo/2026-12-12", NOW.minus(Duration.ofHours(1)), "open");
		PrSummary staleOther = new PrSummary(4, "[AdvisorBot] Spring Boot upgrade", "https://example/4",
				"advisorbot/upgrade-old2", "sha2", "main", NOW.minus(Duration.ofHours(48)), "open");
		when(forge.listOpenPrsByPrefix("dashaun-group/quote-service", "[AdvisorBot]"))
			.thenReturn(List.of(freshOther, staleOther));
		when(git.hasRemoteBranch(repoDir, "demo/2026-12-13")).thenReturn(true);
		when(advisor.upgradePlanApplySquashAll(repoDir)).thenReturn(new AdvisorRunResult(
				AdvisorOutcome.NO_UPGRADE_AVAILABLE, new CommandResult(0, "", "", Duration.ZERO), List.of()));
		when(advisor.patchApply(repoDir)).thenReturn(new AdvisorRunResult(AdvisorOutcome.NO_UPGRADE_AVAILABLE,
				new CommandResult(0, "", "", Duration.ZERO), List.of()));
		when(git.hasChanges(repoDir)).thenReturn(false);

		demoProcessor.process(forge, "dashaun-group/quote-service", "main", false);

		verify(git).sync(forge, "dashaun-group/quote-service", repoDir);
		verify(forge, never()).closePr(eq("dashaun-group/quote-service"), anyInt(), anyBoolean());
		verify(forge, never()).deleteBranch(eq("dashaun-group/quote-service"), anyString(), anyBoolean());
	}

}

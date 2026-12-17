package dev.dashaun.advisor.verifyloop.pipeline;

import dev.dashaun.advisor.verifyloop.advisor.AdvisorClient;
import dev.dashaun.advisor.verifyloop.advisor.AdvisorEnv;
import dev.dashaun.advisor.verifyloop.advisor.AdvisorErrorClassifier;
import dev.dashaun.advisor.verifyloop.advisor.AdvisorRunResult;
import dev.dashaun.advisor.verifyloop.advisor.BuildConfigArtifacts;
import dev.dashaun.advisor.verifyloop.advisor.ErrorKind;
import dev.dashaun.advisor.verifyloop.advisor.UnmappedDependencyScanner;
import dev.dashaun.advisor.verifyloop.build.BuildOutcome;
import dev.dashaun.advisor.verifyloop.cf.CfClient;
import dev.dashaun.advisor.verifyloop.cf.Deployment;
import dev.dashaun.advisor.verifyloop.cf.SpaceNamer;
import dev.dashaun.advisor.verifyloop.cf.SpaceReaper;
import dev.dashaun.advisor.verifyloop.config.AdvisorProperties;
import dev.dashaun.advisor.verifyloop.config.LoopProperties;
import dev.dashaun.advisor.verifyloop.config.ProdProperties;
import dev.dashaun.advisor.verifyloop.config.VerifyProperties;
import dev.dashaun.advisor.verifyloop.forge.CheckState;
import dev.dashaun.advisor.verifyloop.forge.ForgeClient;
import dev.dashaun.advisor.verifyloop.forge.model.PrSummary;
import dev.dashaun.advisor.verifyloop.git.GitClient;
import dev.dashaun.advisor.verifyloop.mapping.MappingAddition;
import dev.dashaun.advisor.verifyloop.mapping.MappingSnapshots;
import dev.dashaun.advisor.verifyloop.mapping.MappingStore;
import dev.dashaun.advisor.verifyloop.telemetry.AdvisorTelemetry;
import dev.dashaun.advisor.verifyloop.ui.Activity;
import dev.dashaun.advisor.verifyloop.ui.ActivityReporter;
import dev.dashaun.advisor.verifyloop.verify.PrVerifier;
import dev.dashaun.advisor.verifyloop.verify.Verdict;
import dev.dashaun.advisor.verifyloop.verify.VerifyOutcome;
import dev.dashaun.advisor.verifyloop.verify.VerifyReport;
import dev.dashaun.advisor.verifyloop.verify.VerifyState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * One repository, the whole cycle: run advisor concurrently against an isolated mapping
 * snapshot, open one pull request carrying the squashed upgrade and the patch together,
 * verify it (build, CVE delta, deploy to a throwaway space, smoke test), report the
 * verdict on the same pull request, merge it when green, and deploy the merged version
 * to the production fleet.
 *
 * <p>
 * The open half applies every step of the plan in one pass via {@code advisor
 * upgrade-plan apply --squash-all} and runs {@code advisor patch apply} immediately
 * after on the same branch: one pull request, one verdict, one merge, one deploy.
 *
 * <p>
 * The merge gate is the green verdict only: build + deploy + smoke. The CVE delta stays
 * informational in the comment and never blocks a merge.
 */
@Component
public class RepoProcessor {

	private static final Logger log = LoggerFactory.getLogger(RepoProcessor.class);

	private static final DateTimeFormatter BRANCH_TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
		.withZone(ZoneOffset.UTC);

	private final AdvisorProperties advisorProps;

	private final VerifyProperties props;

	private final LoopProperties loop;

	private final ProdProperties prod;

	private final GitClient git;

	private final AdvisorClient advisor;

	private final AdvisorErrorClassifier classifier;

	private final UnmappedDependencyScanner unmapped;

	private final MappingStore mappings;

	private final AdvisorEnv advisorEnv;

	private final MappingSnapshots snapshots;

	private final NoOpCache noOps;

	private final AdvisorTelemetry telemetry;

	private final PrVerifier verifier;

	private final VerifyState state;

	private final VerifyReport report;

	private final CfClient cf;

	private final SpaceReaper reaper;

	private final ActivityReporter reporter;

	private final StageCoordinator stages;

	private final Clock clock;

	public RepoProcessor(AdvisorProperties advisorProps, VerifyProperties props, LoopProperties loop,
			ProdProperties prod, GitClient git, AdvisorClient advisor, AdvisorErrorClassifier classifier,
			UnmappedDependencyScanner unmapped, MappingStore mappings, AdvisorEnv advisorEnv,
			MappingSnapshots snapshots, NoOpCache noOps, AdvisorTelemetry telemetry, PrVerifier verifier,
			VerifyState state, VerifyReport report, CfClient cf, SpaceReaper reaper, ActivityReporter reporter,
			StageCoordinator stages, Clock clock) {
		this.advisorProps = advisorProps;
		this.props = props;
		this.loop = loop;
		this.prod = prod;
		this.git = git;
		this.advisor = advisor;
		this.classifier = classifier;
		this.unmapped = unmapped;
		this.mappings = mappings;
		this.advisorEnv = advisorEnv;
		this.snapshots = snapshots;
		this.noOps = noOps;
		this.telemetry = telemetry;
		this.verifier = verifier;
		this.state = state;
		this.report = report;
		this.cf = cf;
		this.reaper = reaper;
		this.reporter = reporter;
		this.stages = stages;
		this.clock = clock;
	}

	public void process(ForgeClient forge, String slug, boolean dryRun) {
		process(forge, slug, null, dryRun);
	}

	public void process(ForgeClient forge, String slug, String defaultBranch, boolean dryRun) {
		process(forge, slug, defaultBranch, loop.resolveBaseBranch(clock).orElse(null), dryRun);
	}

	public void process(ForgeClient forge, String slug, String defaultBranch, String configuredBaseBranch,
			boolean dryRun) {
		boolean customBase = configuredBaseBranch != null && !configuredBaseBranch.isBlank();
		String repoDefault = (defaultBranch == null || defaultBranch.isBlank()) ? null : defaultBranch;
		String branch = customBase ? configuredBaseBranch
				: (repoDefault != null ? repoDefault : forge.getDefaultBranch(slug));

		// Check for a fresh bot PR targeting this base branch before cloning or fetching:
		// returning here keeps a re-run cheap without touching git or advisor, and leaves
		// PRs targeting other branches untouched.
		List<PrSummary> prs = forge.listOpenPrsByPrefix(slug, advisorProps.botPrefix())
			.stream()
			.filter(pr -> branch.equals(pr.baseRefName()))
			.toList();
		if (hasFreshPr(prs)) {
			reporter.skip(slug, Activity.freshRequest(forge.forge()));
			return;
		}

		Path workdir = props.repoDir(slug);
		boolean targetExistsOnOrigin = true;
		String currentDefault = repoDefault;
		String effectiveSeed = null;

		try {
			if (!customBase) {
				git.ensureFresh(forge, slug, workdir, branch);
			}
			else {
				currentDefault = repoDefault != null ? repoDefault : forge.getDefaultBranch(slug);
				git.sync(forge, slug, workdir);
				targetExistsOnOrigin = git.hasRemoteBranch(workdir, branch);
				if (targetExistsOnOrigin) {
					git.resetTo(workdir, branch);
				}
				else {
					effectiveSeed = resolveSeedBranch(workdir, currentDefault);
					git.resetTo(workdir, effectiveSeed);
				}
			}
		}
		catch (Exception e) {
			if (git.isCloned(workdir) && git.hasNoCommits(workdir)) {
				// An empty repository clones fine but has no branch to check out. Nothing
				// to do, and reporting it as a failure would overstate the damage in the
				// summary.
				log.debug("{} is an empty repository; skipping", slug);
				return;
			}
			log.warn("clone/refresh failed for {}", slug, e);
			reporter.fail(slug, Activity.CLONE);
			return;
		}

		// Only Maven and Gradle projects are in scope; everything else is silently
		// ignored before creating any remote base branch.
		if (!hasBuildFile(workdir)) {
			return;
		}

		if (customBase) {
			if (!targetExistsOnOrigin) {
				try {
					git.createBranchFrom(workdir, branch, effectiveSeed, dryRun);
					forge.setDefaultBranch(slug, branch, dryRun);
					if (!dryRun) {
						reporter.success(slug, Activity.BASE_BRANCH);
					}
				}
				catch (Exception e) {
					log.warn("could not create or set default base branch {} on {}", branch, slug, e);
					reporter.fail(slug, Activity.BASE_BRANCH);
					return;
				}
			}
			else if (!branch.equals(currentDefault)) {
				try {
					forge.setDefaultBranch(slug, branch, dryRun);
					if (!dryRun) {
						reporter.success(slug, Activity.BASE_BRANCH);
					}
				}
				catch (Exception e) {
					log.warn("could not set default base branch {} on {}", branch, slug, e);
					reporter.fail(slug, Activity.BASE_BRANCH);
					return;
				}
			}
		}

		if (!closeStalePrs(forge, slug, prs, dryRun)) {
			return;
		}

		String head = stages.withLocalSlot(() -> runAdvisorPhase(forge, slug, workdir, branch, dryRun));
		if (head == null) {
			return;
		}

		// From here on the pull request exists (or would, without --dry-run), so the
		// verifying half takes over: same checkout, no second clone.
		PrSummary pr;
		Map<String, String> env;
		if (dryRun) {
			pr = new PrSummary(0, props.botPrefix() + " (dry run)", "dry-run://" + slug, head,
					git.headSha(workdir), branch, clock.instant(), "open");
			env = Map.of();
		}
		else {
			pr = findPr(forge, slug, head, branch);
			if (pr == null) {
				log.warn("the pull request for branch {} on {} did not appear", head, slug);
				reporter.fail(slug, Activity.upgradeRequest(forge.forge()));
				return;
			}
			env = cf.home(slug);
			reapOrphans(env, slug, pr, dryRun);
			setStatus(forge, slug, pr.headSha(), CheckState.PENDING, "Verification in progress", null, dryRun);
		}

		boolean deferTeardown = !dryRun && loop.merge() && prod.enabled();
		VerifyOutcome outcome = verifier.verify(forge, slug, pr, env, dryRun, deferTeardown);
		boolean deferredSpaceOpen = deferTeardown && outcome.passed() && outcome.deployment().isPresent();
		try {
			publish(forge, slug, pr, outcome, dryRun);
			if (!dryRun && outcome.verdict() != Verdict.SKIPPED) {
				state.record(slug, pr.number(), outcome.headSha(), outcome.verdict());
			}

			if (dryRun || !outcome.passed()) {
				return;
			}
			if (loop.merge()) {
				mergeAndDeploy(forge, slug, workdir, head, pr, outcome, env, dryRun);
			}
		}
		finally {
			if (deferredSpaceOpen) {
				Deployment verified = outcome.deployment().orElseThrow();
				verifier.teardownSpace(forge, slug, pr, env, verified.org(), verified.space());
			}
		}
	}

	/**
	 * Squash-merges a green pull request and deploys the merged version to production.
	 *
	 * <p>
	 * A pull request that cannot be merged is commented and left open for a human - the
	 * bot never closes what it did not prove dead. If the merge succeeded but production
	 * did not, that is a fail row and a comment; the pull request is already merged and
	 * stays merged.
	 */
	private void mergeAndDeploy(ForgeClient forge, String slug, Path workdir, String head, PrSummary pr,
			VerifyOutcome outcome, Map<String, String> env, boolean dryRun) {
		if (!forge.mergePr(slug, pr.number(), dryRun)) {
			reporter.fail(slug, Activity.of(Activity.MERGE, forge.forge(), pr.number()));
			try {
				forge.comment(slug, pr.number(),
						"### ⚠️ Could not merge\n\nThe verification passed but the merge was refused "
								+ "(the base may have moved). The pull request is left open for a human.",
						dryRun);
			}
			catch (RuntimeException e) {
				log.warn("could not comment merge failure on {}#{}", slug, pr.number(), e);
			}
			return;
		}
		reporter.success(slug, Activity.of(Activity.MERGE, forge.forge(), pr.number()));
		// The head branch has served its purpose; the squash commit carries the change.
		try {
			forge.deleteBranch(slug, head, dryRun);
		}
		catch (RuntimeException e) {
			log.debug("could not delete merged branch {} on {}: {}", head, slug, e.getMessage());
		}
		state.record(slug, pr.number(), outcome.headSha(), Verdict.MERGED);

		if (!prod.enabled()) {
			return;
		}
		Deployment deployment = stages.withCfSlot(() -> cf.prodDeploy(env, prod.org(), prod.space(), appName(slug),
				workdir, outcome.build().flatMap(BuildOutcome::javaVersion),
				outcome.deployment().flatMap(Deployment::dropletGuid)));
		if (deployment.started()) {
			reporter.success(slug, Activity.of(Activity.PROD, forge.forge(), pr.number()));
			try {
				forge.comment(slug, pr.number(), mergedAndDeployed(prod, pr, deployment), dryRun);
			}
			catch (RuntimeException e) {
				log.warn("could not comment deployment on {}#{}", slug, pr.number(), e);
			}
		}
		else {
			reporter.fail(slug, Activity.of(Activity.PROD, forge.forge(), pr.number()));
			try {
				forge.comment(slug, pr.number(),
						"### ⚠️ Merged, but the production deploy failed\n\n```\n"
								+ clipForComment(deployment.diagnostics()) + "\n```\n",
						dryRun);
			}
			catch (RuntimeException e) {
				log.warn("could not comment deploy failure on {}#{}", slug, pr.number(), e);
			}
		}
	}

	/**
	 * Runs the Advisor open phase under the local CPU gate: applies {@code advisor
	 * upgrade-plan apply --squash-all} directly without an upfront {@code upgrade-plan
	 * get}, falling back to the mapping-generation loop only when Advisor reports missing
	 * mappings, and to a patch-only PR when no upgrade applies.
	 */
	private String runAdvisorPhase(ForgeClient forge, String slug, Path workdir, String defaultBranch, boolean dryRun) {
		String repository = forge.forge() + "/" + forge.host() + "/" + slug;
		String commit = git.headSha(workdir);
		String version = commit == null || commit.isBlank() ? "" : advisor.version();
		Optional<BuildConfigArtifacts> artifacts = Optional.empty();
		BuildConfigTracker buildConfig = new BuildConfigTracker();
		try {
			try (var snapshot = snapshots.open()) {
				String key = noOps.key(commit, version, snapshot.revision(), defaultBranch);
				if (noOps.hit(repository, "upgrade", key)) {
					telemetry.recordNoOpCache("upgrade", "hit");
					reporter.skip(slug, Activity.UPGRADE_PLAN_APPLY);
				}
				else {
					if (key != null) {
						telemetry.recordNoOpCache("upgrade", "miss");
					}
					String upgradeBranch = advisorProps.branches().upgradePrefix() + BRANCH_TS.format(clock.instant());
					if (!startBranch(slug, workdir, upgradeBranch)) {
						reporter.fail(slug, Activity.UPGRADE_PLAN_APPLY);
						return null;
					}
					log.info("{}: upgrade-plan apply --squash-all (pass 1)", slug);
					AdvisorRunResult firstApply = advisorEnv.withMappings(snapshot.directory(),
							() -> advisor.upgradePlanApplySquashAll(workdir));
					buildConfig.record(slug, "upgrade_plan_apply", firstApply);

					if (firstApply.ok()) {
						reporter.success(slug, Activity.UPGRADE_PLAN_APPLY);
						return finishCombinedPr(forge, slug, workdir, defaultBranch, upgradeBranch, firstApply, 1,
								AdvisorClient.stepCount(firstApply), dryRun, buildConfig);
					}

					if (firstApply.noUpgrade()) {
						reporter.skip(slug, Activity.UPGRADE_PLAN_APPLY);
						if (firstApply.reportedMissingMappings().filter(List::isEmpty).isPresent()) {
							noOps.remember(repository, "upgrade", key);
							if (key != null) {
								telemetry.recordNoOpCache("upgrade", "store");
							}
						}
						artifacts = BuildConfigArtifacts.capture(workdir, commit);
					}
					else {
						AdvisorRunResult resolved = resolveMissingMappings(slug, workdir, firstApply, buildConfig);
						if (resolved != null && resolved.ok()) {
							return finishCombinedPr(forge, slug, workdir, defaultBranch, upgradeBranch, resolved, 0, 0,
									dryRun, buildConfig);
						}
						if (resolved != null && resolved.noUpgrade()) {
							noOps.remember(repository, "upgrade", key);
							if (key != null) {
								telemetry.recordNoOpCache("upgrade", "store");
							}
						}
						else {
							if (firstApply.blocked()) {
								reporter.skip(slug, Activity.UPGRADE_PLAN_APPLY);
							}
							else if (firstApply.errored()) {
								reporter.fail(slug, Activity.UPGRADE_PLAN_APPLY);
							}
						}
						artifacts = BuildConfigArtifacts.capture(workdir, commit);
					}
				}
			}

			try (var snapshot = snapshots.open()) {
				String key = noOps.key(commit, version, snapshot.revision(), defaultBranch);
				if (noOps.hit(repository, "patch", key)) {
					telemetry.recordNoOpCache("patch", "hit");
					reporter.skip(slug, Activity.patchRequest(forge.forge()));
					return null;
				}
				if (key != null) {
					telemetry.recordNoOpCache("patch", "miss");
				}
				var reusable = artifacts;
				PatchOutcome patchResult = advisorEnv.withMappings(snapshot.directory(),
						() -> openPatchOnlyPr(forge, slug, workdir, defaultBranch, dryRun, reusable, buildConfig));
				if (patchResult.noOp()) {
					noOps.remember(repository, "patch", key);
					if (key != null) {
						telemetry.recordNoOpCache("patch", "store");
					}
				}
				return patchResult.headBranch();
			}
		}
		finally {
			buildConfig.logSummary(slug);
		}
	}

	/**
	 * Installs the mappings named in a blocked or errored Advisor result and validates
	 * them in an isolated snapshot via read-only {@code upgrade-plan get} before
	 * publishing.
	 * @return a usable plan, a verified empty plan, or {@code null} when none could be
	 * produced
	 */
	private AdvisorRunResult resolveMissingMappings(String slug, Path workdir, AdvisorRunResult initial,
			BuildConfigTracker buildConfig) {
		Set<String> attempted = new HashSet<>();
		int budget = -1;
		AdvisorRunResult plan = initial;

		while (plan != null) {
			if (plan.ok()) {
				return plan;
			}
			List<String> untried = requestedMappings(plan).stream()
				.distinct()
				.filter(coordinate -> !attempted.contains(coordinate))
				.toList();
			if (!plan.errored() && budget < 0 && !untried.isEmpty()) {
				budget = attempted.size() + untried.size();
				log.info("{} needs {} mapping(s)", slug, untried.size());
			}
			int remaining = plan.errored() ? 1 : Math.max(0, budget - attempted.size());
			List<String> coordinates = untried.stream().limit(remaining).toList();
			if (coordinates.isEmpty()) {
				boolean verifiedNoOp = plan.noUpgrade() && attempted.isEmpty()
						&& plan.reportedMissingMappings().filter(List::isEmpty).isPresent();
				return verifiedNoOp ? plan : null;
			}

			attempted.addAll(coordinates);
			List<Map<String, byte[]>> generated;
			try (var committed = snapshots.open()) {
				generated = advisorEnv.withMappings(committed.directory(), () -> mappings.generateBatch(coordinates));
			}
			plan = validateAndPublish(slug, workdir, coordinates, generated, attempted, buildConfig);
		}
		return null;
	}

	private void reportUpgradePlan(String slug, AdvisorRunResult plan) {
		if (plan.errored()) {
			reporter.fail(slug, Activity.UPGRADE_PLAN_GET);
		}
		else if (plan.blocked()) {
			reporter.skip(slug, Activity.UPGRADE_PLAN_GET);
		}
		else {
			reporter.success(slug, Activity.UPGRADE_PLAN_GET);
		}
	}

	private List<String> requestedMappings(AdvisorRunResult plan) {
		if (plan.errored()) {
			ErrorKind kind = classifier.classify(plan.diagnosticText());
			return kind instanceof ErrorKind.MissingMapping missing ? List.of(missing.coordinate()) : List.of();
		}
		return plan.reportedMissingMappings().orElseGet(() -> unmapped.scan(plan.command().combined()));
	}

	private AdvisorRunResult validateAndPublish(String slug, Path workdir, List<String> coordinates,
			List<Map<String, byte[]>> generated, Set<String> attempted, BuildConfigTracker buildConfig) {
		// If another repository committed first, validate against its newer mappings.
		for (int retry = 0; retry < 3; retry++) {
			try (var candidate = snapshots.open()) {
				ValidationAttempt attempt = advisorEnv.withMappings(candidate.directory(),
						() -> installAndValidate(slug, workdir, coordinates, generated, attempted, buildConfig));
				if (attempt.acceptedPlan() == null) {
					reportValidation(slug, attempt);
					return null;
				}
				if (snapshots.publish(candidate)) {
					reportValidation(slug, attempt);
					return attempt.acceptedPlan();
				}
				log.debug("Mapping store changed while validating {}; retrying ({}/3)", slug, retry + 1);
			}
		}
		log.warn("Mapping store changed repeatedly while validating {}", slug);
		reporter.fail(slug, Activity.MAPPING_CREATE);
		return null;
	}

	private ValidationAttempt installAndValidate(String slug, Path workdir, List<String> coordinates,
			List<Map<String, byte[]>> generated, Set<String> attempted, BuildConfigTracker buildConfig) {
		List<MappingAddition> additions = new ArrayList<>();
		List<Boolean> createOutcomes = new ArrayList<>(coordinates.size());
		boolean accepted = false;
		try {
			for (int i = 0; i < coordinates.size(); i++) {
				Optional<MappingAddition> added = mappings.install(coordinates.get(i), generated.get(i));
				if (added.isPresent()) {
					additions.add(added.get());
					createOutcomes.add(true);
				}
				else {
					createOutcomes.add(false);
				}
			}
			if (additions.isEmpty()) {
				return new ValidationAttempt(null, createOutcomes, null, 0);
			}

			AdvisorRunResult plan = advisor.upgradePlanGet(workdir);
			buildConfig.record(slug, "upgrade_plan_get", plan);
			List<String> missing = requestedMappings(plan);
			accepted = plan.errored() ? missing.stream().anyMatch(coordinate -> !attempted.contains(coordinate))
					: additions.stream().noneMatch(addition -> missing.contains(addition.coordinate()));
			return new ValidationAttempt(accepted ? plan : null, createOutcomes, plan, accepted ? 0 : additions.size());
		}
		finally {
			if (!accepted) {
				rollbackMappings(additions);
			}
		}
	}

	private void reportValidation(String slug, ValidationAttempt attempt) {
		for (boolean created : attempt.createOutcomes()) {
			if (created) {
				reporter.success(slug, Activity.MAPPING_CREATE);
			}
			else {
				reporter.fail(slug, Activity.MAPPING_CREATE);
			}
		}
		if (attempt.validationPlan() != null) {
			reportUpgradePlan(slug, attempt.validationPlan());
		}
		for (int i = 0; i < attempt.rolledBack(); i++) {
			reporter.success(slug, Activity.MAPPING_ROLLBACK);
		}
	}

	private void rollbackMappings(List<MappingAddition> additions) {
		// Mappings may merge into the same file. Restore backups in reverse write order.
		for (MappingAddition addition : additions.reversed()) {
			mappings.rollback(addition);
		}
	}

	/**
	 * Completes any remaining squashed apply passes (when {@code maxPlanPasses > 1} or
	 * after missing mappings were resolved), optionally runs {@code patch apply}, and
	 * opens one pull request carrying the whole upgrade.
	 * @return the head branch, or {@code null} when advisor produced no change
	 */
	private String finishCombinedPr(ForgeClient forge, String slug, Path workdir, String defaultBranch, String branch,
			AdvisorRunResult summaryResult, int initialPasses, int initialSteps, boolean dryRun,
			BuildConfigTracker buildConfig) {
		int passes = initialPasses;
		int totalSteps = initialSteps;
		int maxPasses = advisorProps.maxPlanPasses();
		while (passes < maxPasses) {
			log.info("{}: upgrade-plan apply --squash-all (pass {})", slug, passes + 1);
			AdvisorRunResult apply;
			try (var applied = snapshots.open()) {
				apply = advisorEnv.withMappings(applied.directory(), () -> advisor.upgradePlanApplySquashAll(workdir));
			}
			buildConfig.record(slug, "upgrade_plan_apply", apply);
			if (apply.noUpgrade()) {
				break;
			}
			if (apply.blocked() || apply.errored()) {
				AdvisorRunResult resolved = resolveMissingMappings(slug, workdir, apply, buildConfig);
				if (resolved != null && resolved.ok()) {
					try (var retried = snapshots.open()) {
						apply = advisorEnv.withMappings(retried.directory(),
								() -> advisor.upgradePlanApplySquashAll(workdir));
					}
					buildConfig.record(slug, "upgrade_plan_apply", apply);
				}
			}
			if (apply.blocked()) {
				reporter.skip(slug, Activity.UPGRADE_PLAN_APPLY);
				return passes > 0 ? openCombinedResult(forge, slug, workdir, defaultBranch, branch, totalSteps, passes,
						summaryResult, null, dryRun) : null;
			}
			if (apply.errored()) {
				reporter.fail(slug, Activity.UPGRADE_PLAN_APPLY);
				return passes > 0 ? openCombinedResult(forge, slug, workdir, defaultBranch, branch, totalSteps, passes,
						summaryResult, null, dryRun) : null;
			}
			if (apply.noUpgrade()) {
				break;
			}
			int steps = AdvisorClient.stepCount(apply);
			if (steps == 0 && passes == 0) {
				steps = AdvisorClient.stepCount(summaryResult);
			}
			totalSteps += steps;
			reporter.success(slug, Activity.UPGRADE_PLAN_APPLY);
			passes++;
		}

		// Optionally run patch apply on the same branch after the upgrade pass.
		AdvisorRunResult patch = null;
		if (advisorProps.patchAfterUpgrade()) {
			try (var patched = snapshots.open()) {
				patch = advisorEnv.withMappings(patched.directory(), () -> advisor.patchApply(workdir));
			}
			buildConfig.record(slug, "patch_apply", patch);
			if (patch.blocked()) {
				reporter.skip(slug, Activity.PATCH_APPLY);
			}
			else if (patch.errored()) {
				reporter.fail(slug, Activity.PATCH_APPLY);
			}
			else {
				reporter.success(slug, Activity.PATCH_APPLY);
			}
		}

		return openCombinedResult(forge, slug, workdir, defaultBranch, branch, totalSteps, passes, summaryResult, patch,
				dryRun);
	}

	private String openCombinedResult(ForgeClient forge, String slug, Path workdir, String defaultBranch, String branch,
			int totalSteps, int passes, AdvisorRunResult summaryResult, AdvisorRunResult patch, boolean dryRun) {
		String title = props.botPrefix()
				+ (patch != null && patch.ok() ? " Spring Boot upgrade + patch" : " Spring Boot upgrade");
		return openPr(forge, slug, workdir, defaultBranch, branch, Activity.upgradeRequest(forge.forge()), dryRun,
				title, upgradeBody(totalSteps, passes, summaryResult, patch))
			.headBranch();
	}

	/** No upgrade plan (or none producible): the patch alone is still worth a PR. */
	private PatchOutcome openPatchOnlyPr(ForgeClient forge, String slug, Path workdir, String defaultBranch,
			boolean dryRun, Optional<BuildConfigArtifacts> artifacts, BuildConfigTracker buildConfig) {
		try {
			git.resetTo(workdir, defaultBranch);
		}
		catch (Exception e) {
			log.warn("reset before patch failed for {}", slug, e);
			reporter.fail(slug, Activity.PATCH_APPLY);
			return PatchOutcome.none();
		}
		artifacts.ifPresent(saved -> buildConfig.recordRestore(saved.restore(workdir, git.headSha(workdir))));
		String branch = advisorProps.branches().patchPrefix() + BRANCH_TS.format(clock.instant());
		if (!startBranch(slug, workdir, branch)) {
			reporter.fail(slug, Activity.PATCH_APPLY);
			return PatchOutcome.none();
		}
		AdvisorRunResult patch = advisor.patchApply(workdir);
		buildConfig.record(slug, "patch_apply", patch);
		if (patch.blocked()) {
			reporter.skip(slug, Activity.PATCH_APPLY);
			return PatchOutcome.none();
		}
		if (patch.errored()) {
			reporter.fail(slug, Activity.PATCH_APPLY);
			return PatchOutcome.none();
		}
		reporter.success(slug, Activity.PATCH_APPLY);
		OpenPrResult opened = openPr(forge, slug, workdir, defaultBranch, branch, Activity.patchRequest(forge.forge()),
				dryRun, props.botPrefix() + " Dependency patch upgrades",
				"Generated by `advisor patch apply`.\n\n"
						+ "No upgrade plan was available, so this pull request carries only the\n"
						+ "patch-level dependency upgrades.");
		return new PatchOutcome(opened.headBranch(), patch.noUpgrade() && opened.noChanges());
	}

	/** Commits, pushes and opens a PR when advisor actually changed something. */
	private OpenPrResult openPr(ForgeClient forge, String slug, Path workdir, String base, String head,
			String activity, boolean dryRun, String title, String body) {
		try {
			if (!git.hasChanges(workdir)) {
				reporter.skip(slug, activity);
				return new OpenPrResult(null, true);
			}
			git.addAll(workdir);
			git.commit(workdir, title);
			git.push(workdir, head, dryRun);
			forge.createPr(slug, base, head, title, body, dryRun);
			reporter.success(slug, activity);
			return new OpenPrResult(head, false);
		}
		catch (Exception e) {
			log.warn("opening the pull request failed for {}", slug, e);
			reporter.fail(slug, activity);
			return new OpenPrResult(null, false);
		}
	}

	private record ValidationAttempt(AdvisorRunResult acceptedPlan, List<Boolean> createOutcomes,
			AdvisorRunResult validationPlan, int rolledBack) {
	}

	private record OpenPrResult(String headBranch, boolean noChanges) {
	}

	private record PatchOutcome(String headBranch, boolean noOp) {
		static PatchOutcome none() {
			return new PatchOutcome(null, false);
		}
	}

	private final class BuildConfigTracker {

		private int generated;

		private int rebuilt;

		private int reused;

		private int restored;

		void record(String slug, String command, AdvisorRunResult result) {
			if (result == null) {
				return;
			}
			switch (result.buildConfigStatus()) {
				case GENERATED -> {
					generated++;
					if (generated == 1) {
						telemetry.recordBuildConfig(command, "generated");
					}
					else {
						rebuilt++;
						telemetry.recordBuildConfig(command, "rebuilt");
						log.info("{} rebuilt Advisor build configuration during {} (generation #{} in this pass)", slug,
								command, generated);
					}
				}
				case REUSED -> {
					reused++;
					telemetry.recordBuildConfig(command, "reused");
				}
				case NONE -> {
				}
			}
		}

		void recordRestore(boolean restoredNow) {
			if (restoredNow) {
				restored++;
				telemetry.recordBuildConfig("patch_apply", "restored");
			}
			else {
				telemetry.recordBuildConfig("patch_apply", "restore_skipped");
			}
		}

		void logSummary(String slug) {
			if (generated > 0 || reused > 0 || restored > 0) {
				log.debug("{} build-config summary: generated={}, rebuilt={}, reused={}, restored={}", slug, generated,
						rebuilt, reused, restored);
			}
		}

	}

	private String upgradeBody(int totalSteps, int passes, AdvisorRunResult plan, AdvisorRunResult patch) {
		StringBuilder sb = new StringBuilder();
		sb.append("Generated by `advisor upgrade-plan apply --squash-all`, applied in ").append(passes)
			.append(" pass(es)");
		if (totalSteps > 0) {
			sb.append(", ").append(totalSteps).append(" plan step(s) in total");
		}
		if (patch != null && patch.ok()) {
			sb.append(", followed by `advisor patch apply`");
		}
		sb.append(".\n\n");
		if (plan != null && plan.command() != null && plan.command().stdout() != null
				&& !plan.command().stdout().isBlank()) {
			sb.append("<details><summary>Upgrade output</summary>\n\n```\n")
				.append(tail(plan.command().stdout(), 60))
				.append("\n```\n</details>\n");
		}
		if (patch != null && patch.ok() && patch.command() != null && patch.command().stdout() != null
				&& !patch.command().stdout().isBlank()) {
			sb.append("<details><summary>patch apply output</summary>\n\n```\n")
				.append(tail(patch.command().stdout(), 40))
				.append("\n```\n</details>\n");
		}
		return sb.toString();
	}

	private boolean startBranch(String slug, Path workdir, String branch) {
		try {
			git.setIdentity(workdir);
			git.checkoutNewBranch(workdir, branch);
			return true;
		}
		catch (Exception e) {
			log.warn("could not create branch {} on {}", branch, slug, e);
			return false;
		}
	}

	private boolean hasFreshPr(List<PrSummary> prs) {
		return prs.stream().anyMatch(pr -> ageOf(pr).compareTo(advisorProps.staleness()) < 0);
	}

	/**
	 * Deletes every stale bot pull request so this pass can recreate it.
	 * @return true when all stale PRs were cleared and this pass may continue
	 */
	private boolean closeStalePrs(ForgeClient forge, String slug, List<PrSummary> prs, boolean dryRun) {
		for (PrSummary pr : prs) {
			try {
				forge.closePr(slug, pr.number(), dryRun);
				forge.deleteBranch(slug, pr.headRefName(), dryRun);
				reporter.success(slug, Activity.staleRequestDelete(forge.forge()));
			}
			catch (Exception e) {
				log.warn("could not delete stale PR {}#{}", slug, pr.number(), e);
				reporter.fail(slug, Activity.staleRequestDelete(forge.forge()));
				return false; // could not clear it, so do not open a duplicate alongside it
			}
		}
		return true;
	}

	private PrSummary findPr(ForgeClient forge, String slug, String headBranch, String baseBranch) {
		return forge.listOpenPrsByPrefix(slug, advisorProps.botPrefix())
			.stream()
			.filter(pr -> headBranch.equals(pr.headRefName()) && baseBranch.equals(pr.baseRefName()))
			.findFirst()
			.orElse(null);
	}

	/**
	 * Guard against accidentally seeding a new demo branch from an older {@code demo/*}
	 * branch if a previous tool temporarily switched the repository's default branch.
	 */
	private String resolveSeedBranch(Path workdir, String seedBranch) {
		String fallback = advisorProps.defaultBranchFallback();
		if (seedBranch != null && seedBranch.startsWith("demo/") && fallback != null && !fallback.isBlank()
				&& !seedBranch.equals(fallback) && git.hasRemoteBranch(workdir, fallback)) {
			log.info("default branch is {}; seeding new base branch from {} instead", seedBranch, fallback);
			return fallback;
		}
		return seedBranch;
	}

	private void reapOrphans(Map<String, String> env, String slug, PrSummary pr, boolean dryRun) {
		Set<String> live = new LinkedHashSet<>();
		live.add(SpaceNamer.forBranch(slug, pr.headRefName()));
		try {
			for (String deleted : reaper.reap(env, SpaceNamer.orgFor(slug), slug, live, dryRun)) {
				reporter.success(slug, Activity.REAP + " " + deleted.substring(deleted.lastIndexOf('-') + 1));
			}
		}
		catch (RuntimeException e) {
			// Housekeeping must never cost a repository its verification.
			log.warn("could not reap orphan spaces for {}", slug, e);
		}
	}

	private void publish(ForgeClient forge, String slug, PrSummary pr, VerifyOutcome outcome, boolean dryRun) {
		if (outcome.verdict() == Verdict.SKIPPED) {
			reporter.skip(slug, Activity.of(Activity.REPORT, forge.forge(), pr.number()));
			return;
		}
		if (!props.report().comment() && !props.report().status()) {
			return;
		}
		String url = outcome.deployment().map(Deployment::url).filter(s -> !s.isBlank()).orElse(pr.url());
		boolean ok = true;
		if (props.report().comment()) {
			try {
				forge.comment(slug, pr.number(), report.comment(outcome), dryRun);
			}
			catch (RuntimeException e) {
				log.warn("could not comment on {}#{}", slug, pr.number(), e);
				ok = false;
			}
		}
		if (props.report().status()) {
			setStatus(forge, slug, outcome.headSha(), outcome.passed() ? CheckState.SUCCESS : CheckState.FAILURE,
					report.statusDescription(outcome), url, dryRun);
		}
		if (ok) {
			reporter.success(slug, Activity.of(Activity.REPORT, forge.forge(), pr.number()));
		}
		else {
			reporter.fail(slug, Activity.of(Activity.REPORT, forge.forge(), pr.number()));
		}
	}

	private void setStatus(ForgeClient forge, String slug, String sha, CheckState state, String description,
			String url, boolean dryRun) {
		if (!props.report().status())
			return;
		try {
			forge.setStatus(slug, sha, state, description, url, dryRun);
		}
		catch (RuntimeException e) {
			log.warn("could not set {} status on {}@{}", state, slug, sha, e);
		}
	}

	private String mergedAndDeployed(ProdProperties prod, PrSummary pr, Deployment deployment) {
		StringBuilder sb = new StringBuilder("### 🚀 Merged and deployed\n\n");
		sb.append("Squash-merged");
		if (pr.baseRefName() != null && !pr.baseRefName().isBlank()) {
			sb.append(" into `").append(pr.baseRefName()).append("`");
		}
		sb.append(" and pushed to `").append(prod.org()).append("/").append(prod.space())
			.append("` as `").append(deployment.app()).append("`");
		deployment.route()
			.filter(r -> !r.isBlank())
			.ifPresent(route -> sb.append(" at <https://").append(route).append(">"));
		sb.append(".\n\nThe gateway landing page will show the new version and a fresh startup time within 10 seconds.");
		return sb.toString();
	}

	private static String clipForComment(String s) {
		if (s == null || s.isBlank())
			return "(no output)";
		String[] lines = s.strip().split("\\R");
		int from = Math.max(0, lines.length - 40);
		StringBuilder sb = new StringBuilder();
		for (int i = from; i < lines.length; i++)
			sb.append(lines[i]).append('\n');
		return sb.toString();
	}

	private static String tail(String output, int lines) {
		if (output == null || output.isBlank())
			return "(no output)";
		String[] all = output.strip().split("\\R");
		int from = Math.max(0, all.length - lines);
		StringBuilder sb = new StringBuilder();
		for (int i = from; i < all.length; i++)
			sb.append(all[i]).append('\n');
		return sb.toString();
	}

	private Duration ageOf(PrSummary pr) {
		return pr.createdAt() == null ? Duration.ZERO : Duration.between(pr.createdAt(), clock.instant());
	}

	private static String appName(String slug) {
		return slug.substring(slug.lastIndexOf('/') + 1);
	}

	private static boolean hasBuildFile(Path repoDir) {
		return Files.exists(repoDir.resolve("pom.xml")) || Files.exists(repoDir.resolve("build.gradle"))
				|| Files.exists(repoDir.resolve("build.gradle.kts"));
	}

}

package dev.dashaun.advisor.verifyloop.verify;

import dev.dashaun.advisor.verifyloop.build.BuildOutcome;
import dev.dashaun.advisor.verifyloop.build.MavenBuilder;
import dev.dashaun.advisor.verifyloop.cf.CfClient;
import dev.dashaun.advisor.verifyloop.cf.CfProperties;
import dev.dashaun.advisor.verifyloop.cf.Deployment;
import dev.dashaun.advisor.verifyloop.cf.SpaceNamer;
import dev.dashaun.advisor.verifyloop.config.VerifyProperties;
import dev.dashaun.advisor.verifyloop.forge.ForgeClient;
import dev.dashaun.advisor.verifyloop.forge.model.PrSummary;
import dev.dashaun.advisor.verifyloop.git.GitClient;
import dev.dashaun.advisor.verifyloop.pipeline.StageCoordinator;
import dev.dashaun.advisor.verifyloop.scan.CveScan;
import dev.dashaun.advisor.verifyloop.scan.CveScanner;
import dev.dashaun.advisor.verifyloop.smoke.SmokeResult;
import dev.dashaun.advisor.verifyloop.smoke.SmokeTester;
import dev.dashaun.advisor.verifyloop.ui.Activity;
import dev.dashaun.advisor.verifyloop.ui.ActivityReporter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * Verifies one pull request: build, deploy, smoke, tear down.
 *
 * <pre>
 * (a) checkout   the head branch, pristine
 * (b) gate       skip anything that is not a Maven project
 * (c) build      mvn clean verify - one invocation, verify already packages
 * (c1) scan      trivy against the new jar and the one it branched from
 * (d) space      cf org (created if missing) + a fresh space named for the branch
 * (e) deploy     cf push --no-start, set the JRE, cf start
 * (f) smoke      the repository's own smoke profile, or the health endpoint
 * (g) teardown   delete the space
 * </pre>
 *
 * <p>
 * The stages are strictly sequential and each one's failure is terminal for that pull
 * request, which is what lets the report name the stage that stopped rather than only
 * that something did.
 */
@Component
public class PrVerifier {

	private static final Logger log = LoggerFactory.getLogger(PrVerifier.class);

	// Each PR has its own space. Keep the app name short because --random-route
	// appends a variable-length suffix to it within a single 63-character DNS label.
	private static final String VERIFY_APP = "verify";

	private final GitClient git;

	private final MavenBuilder maven;

	private final CfClient cf;

	private final SmokeTester smoke;

	private final CveScanner cves;

	private final CfProperties cfProps;

	private final VerifyProperties props;

	private final ActivityReporter reporter;

	private final StageCoordinator stages;

	public PrVerifier(GitClient git, MavenBuilder maven, CfClient cf, SmokeTester smoke, CveScanner cves,
			CfProperties cfProps, VerifyProperties props, ActivityReporter reporter, StageCoordinator stages) {
		this.git = git;
		this.maven = maven;
		this.cf = cf;
		this.smoke = smoke;
		this.cves = cves;
		this.cfProps = cfProps;
		this.props = props;
		this.reporter = reporter;
		this.stages = stages;
	}

	public VerifyOutcome verify(ForgeClient forge, String slug, PrSummary pr, Map<String, String> env, boolean dryRun) {
		return verify(forge, slug, pr, env, dryRun, false);
	}

	/**
	 * @param deferTeardown when {@code true} and verification passes, leaves the verify
	 * space standing so the caller can promote the staged droplet to production before
	 * calling {@link #teardownSpace}.
	 */
	public VerifyOutcome verify(ForgeClient forge, String slug, PrSummary pr, Map<String, String> env, boolean dryRun,
			boolean deferTeardown) {
		String branch = pr.headRefName();
		Path repoDir = props.repoDir(slug);

		if (!dryRun) {
			try {
				git.checkoutBranch(forge, slug, repoDir, branch);
			}
			catch (RuntimeException e) {
				log.warn("could not check out {} of {}", branch, slug, e);
				reporter.fail(slug, Activity.of(Activity.CHECKOUT, forge.forge(), pr.number()));
				return failure(slug, pr, Optional.empty(), Optional.empty(), Optional.empty(),
						"could not check out " + branch);
			}
		}

		// The commit that was actually built, not the one the forge reported. They are
		// normally the same; when they are not, a force-push landed mid-pass and the
		// verdict belongs to what was on disk.
		String head = Optional.ofNullable(git.headSha(repoDir)).orElse(pr.headSha());

		if (!maven.isMavenProject(repoDir)) {
			return VerifyOutcome.skipped(slug, pr.number(), branch, head, "not a Maven project");
		}

		BuildOutcome build = stages.withLocalSlot(() -> maven.build(repoDir));
		report(forge, slug, pr, Activity.BUILD, build.succeeded());
		if (!build.succeeded()) {
			return failure(slug, pr, Optional.of(build), Optional.empty(), Optional.empty(), "build failed");
		}

		Path builtJar = build.jar().orElseThrow();
		if (dryRun) {
			// Informational, and deliberately included on dry runs: the scan touches
			// nothing outside the workspace, so a dry run still produces the comparison.
			Optional<CveScan> scan = scan(forge, slug, pr, repoDir, builtJar);
			reporter.skip(slug, Activity.of(Activity.DEPLOY, forge.forge(), pr.number()));
			return VerifyOutcome.skipped(slug, pr.number(), branch, head, "dry run: built but not deployed")
				.withCves(scan);
		}

		// Overlap the informational CVE scan (and any cold baseline build) with remote CF
		// staging and startup. Always joined only after releasing the CF stage permit so
		// neither stage can wait on the other.
		CompletableFuture<Optional<CveScan>> scanFuture = cves.enabled()
				? stages.submitAsync(() -> scan(forge, slug, pr, repoDir, builtJar))
				: CompletableFuture.completedFuture(Optional.empty());

		String org = SpaceNamer.orgFor(slug);
		String space = SpaceNamer.forBranch(slug, branch);
		record DeployStage(Deployment deployment, String failureReason) {
		}
		DeployStage deployStage = stages.withCfSlot(() -> {
			if (!cf.ensureOrg(env, org)) {
				return new DeployStage(null, "Cloud Foundry org " + org + " is missing and could not be created");
			}
			if (!cf.createAndTargetSpace(env, org, space)) {
				return new DeployStage(null, "could not create space " + org + "/" + space);
			}
			Deployment dep = cf.push(env, org, space, VERIFY_APP, builtJar, build.javaVersion(), disableDiscovery(slug));
			return new DeployStage(dep, dep.started() ? null : "deploy failed");
		});

		if (deployStage.deployment() == null) {
			reporter.fail(slug, Activity.of(Activity.DEPLOY, forge.forge(), pr.number()));
			return failure(slug, pr, Optional.of(build), Optional.empty(), Optional.empty(),
					deployStage.failureReason())
				.withCves(awaitScan(slug, pr, scanFuture));
		}

		Deployment deployment = deployStage.deployment();
		report(forge, slug, pr, Activity.DEPLOY, deployment.started());
		if (!deployment.started()) {
			teardown(forge, slug, pr, env, org, space, false);
			return failure(slug, pr, Optional.of(build), Optional.of(deployment), Optional.empty(), "deploy failed")
				.withCves(awaitScan(slug, pr, scanFuture));
		}

		// smoke.enabled=false: no check runs, the verdict gates on build + deploy only, and
		// the report says the smoke stage was skipped rather than passed.
		SmokeResult smokeResult = smoke.enabled()
				? smoke.test(repoDir, deployment.url())
				: new SmokeResult(true, SmokeResult.Kind.DISABLED, "smoke checks disabled by configuration",
						Duration.ZERO);
		if (smoke.enabled()) {
			report(forge, slug, pr, Activity.SMOKE, smokeResult.passed());
		}
		if (!smokeResult.passed() || !deferTeardown) {
			teardown(forge, slug, pr, env, org, space, smokeResult.passed());
		}

		Optional<CveScan> scan = awaitScan(slug, pr, scanFuture);
		if (!smokeResult.passed()) {
			return failure(slug, pr, Optional.of(build), Optional.of(deployment), Optional.of(smokeResult),
					"smoke failed")
				.withCves(scan);
		}
		return new VerifyOutcome(Verdict.PASSED, slug, pr.number(), branch, head, Optional.of(build),
				Optional.of(deployment), Optional.of(smokeResult), "", scan);
	}

	/**
	 * A verification deploy does not need service discovery - except on the registry
	 * itself, whose auto-configuration requires the client beans that disabling removes.
	 */
	static boolean disableDiscovery(String slug) {
		return !slug.endsWith("eureka-server");
	}

	/**
	 * Scans the jar and reports the comparison as a measurement rather than a verdict.
	 *
	 * <p>
	 * The row goes through {@link ActivityReporter#detail} for the same reason the
	 * Dependency-Track row does: "-3 +1, 7 left" is neither a success nor a failure, and
	 * counting it in the summary would inflate it with rows that never represented work
	 * that could have gone wrong. A scan that could not run at all is a skip, because
	 * that one is a gap in the report a reader should see.
	 */
	private Optional<CveScan> scan(ForgeClient forge, String slug, PrSummary pr, Path repoDir, Path jar) {
		if (!cves.enabled()) {
			return Optional.empty();
		}
		String label = Activity.of(Activity.SCAN, forge.forge(), pr.number());
		Optional<CveScan> scan;
		try {
			scan = cves.scan(forge, slug, pr, repoDir, jar);
		}
		catch (RuntimeException e) {
			// A verdict about whether the pull request works must not depend on the
			// scanner working.
			log.warn("vulnerability scan failed for {}#{}", slug, pr.number(), e);
			scan = Optional.empty();
		}
		if (scan.isEmpty()) {
			reporter.skip(slug, label);
		}
		else {
			reporter.detail(slug, label, scan.get().summary());
		}
		return scan;
	}

	/** Tears down a verification space whose teardown was deferred for droplet promotion. */
	public void teardownSpace(ForgeClient forge, String slug, PrSummary pr, Map<String, String> env, String org,
			String space) {
		teardown(forge, slug, pr, env, org, space, true);
	}

	private Optional<CveScan> awaitScan(String slug, PrSummary pr, CompletableFuture<Optional<CveScan>> future) {
		try {
			return future.join();
		}
		catch (RuntimeException e) {
			log.warn("asynchronous vulnerability scan failed for {}#{}", slug, pr.number(), e);
			return Optional.empty();
		}
	}

	/**
	 * A passing verification always tears its space down; a failing one is kept only when
	 * configured, because the space is the evidence. Teardown runs asynchronously so
	 * deleting a throwaway space never blocks the next repository or holds up the pass.
	 */
	private void teardown(ForgeClient forge, String slug, PrSummary pr, Map<String, String> env, String org,
			String space, boolean passed) {
		if (!passed && cfProps.keepSpaceOnFailure()) {
			reporter.skip(slug, Activity.of(Activity.TEARDOWN, forge.forge(), pr.number()));
			return;
		}
		stages.submitBackground(() -> {
			cf.deleteSpace(env, org, space);
			reporter.success(slug, Activity.of(Activity.TEARDOWN, forge.forge(), pr.number()));
		});
	}

	private void report(ForgeClient forge, String slug, PrSummary pr, String activity, boolean ok) {
		String label = Activity.of(activity, forge.forge(), pr.number());
		if (ok) {
			reporter.success(slug, label);
		}
		else {
			reporter.fail(slug, label);
		}
	}

	private static VerifyOutcome failure(String slug, PrSummary pr, Optional<BuildOutcome> build,
			Optional<Deployment> deployment, Optional<SmokeResult> smoke, String reason) {
		String head = pr.headSha();
		return new VerifyOutcome(Verdict.FAILED, slug, pr.number(), pr.headRefName(), head, build, deployment, smoke,
				reason);
	}

}

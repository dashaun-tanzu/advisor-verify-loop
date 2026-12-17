package dev.dashaun.advisor.verifyloop.verify;

import dev.dashaun.advisor.verifyloop.build.BuildOutcome;
import dev.dashaun.advisor.verifyloop.cf.Deployment;
import dev.dashaun.advisor.verifyloop.scan.CveScan;
import dev.dashaun.advisor.verifyloop.smoke.SmokeResult;

import java.util.Optional;

/**
 * Everything one pull request's verification produced, in the order it happened. Each
 * stage is absent when the one before it failed, which is what lets the report say where
 * things stopped rather than only that they did.
 *
 * <p>
 * {@code cves} is the exception to that shape. It is a measurement of the pull request
 * rather than a stage of it: it can be present on a failed verification, absent from a
 * passing one, and it never contributes to the verdict.
 */
public record VerifyOutcome(Verdict verdict, String slug, int number, String branch, String headSha,
		Optional<BuildOutcome> build, Optional<Deployment> deployment, Optional<SmokeResult> smoke, String reason,
		Optional<CveScan> cves) {

	/** Without a scan, which is every stage that fails before the jar exists. */
	public VerifyOutcome(Verdict verdict, String slug, int number, String branch, String headSha,
			Optional<BuildOutcome> build, Optional<Deployment> deployment, Optional<SmokeResult> smoke, String reason) {
		this(verdict, slug, number, branch, headSha, build, deployment, smoke, reason, Optional.empty());
	}

	public static VerifyOutcome skipped(String slug, int number, String branch, String headSha, String reason) {
		return new VerifyOutcome(Verdict.SKIPPED, slug, number, branch, headSha, Optional.empty(), Optional.empty(),
				Optional.empty(), reason);
	}

	/**
	 * Attaches the vulnerability scan. Separate from construction because the scan
	 * happens once, after the build, and then belongs to whichever outcome the remaining
	 * stages produce.
	 */
	public VerifyOutcome withCves(Optional<CveScan> scan) {
		return new VerifyOutcome(verdict, slug, number, branch, headSha, build, deployment, smoke, reason, scan);
	}

	public boolean passed() {
		return verdict == Verdict.PASSED;
	}

}

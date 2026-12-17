package dev.dashaun.advisor.verifyloop.verify;

import dev.dashaun.advisor.verifyloop.build.BuildOutcome;
import dev.dashaun.advisor.verifyloop.cf.Deployment;
import dev.dashaun.advisor.verifyloop.scan.CveDelta;
import dev.dashaun.advisor.verifyloop.scan.CveScan;
import dev.dashaun.advisor.verifyloop.scan.Finding;
import dev.dashaun.advisor.verifyloop.smoke.SmokeResult;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * Turns a verification into the comment that goes on the pull request, and the one-line
 * description that goes on the commit status.
 *
 * <p>
 * The comment leads with the verdict and the stage table, because that is what a reviewer
 * reads. Failure output goes underneath in a collapsed block: it is the reason anyone
 * would open the comment at all, and it is far too long to lead with.
 *
 * <p>
 * Between them sits the vulnerability comparison, which is the answer to the question a
 * dependency upgrade was opened to ask.
 */
@Component
public class VerifyReport {

	public String comment(VerifyOutcome outcome) {
		StringBuilder sb = new StringBuilder();
		sb.append(outcome.passed() ? "### ✅ Verification passed" : "### ❌ Verification failed").append("\n\n");
		sb.append("| Stage | Result | Took |\n|---|---|---|\n");
		row(sb, "Build", buildResult(outcome.build()), outcome.build().map(BuildOutcome::elapsed));
		row(sb, "Deploy", deployResult(outcome.deployment()), Optional.empty());
		row(sb, "Smoke", smokeResult(outcome.smoke()), outcome.smoke().map(SmokeResult::elapsed));
		sb.append('\n');

		outcome.deployment()
			.flatMap(Deployment::route)
			.ifPresent(route -> sb.append("Deployed to `")
				.append(outcome.deployment().get().org())
				.append(" / ")
				.append(outcome.deployment().get().space())
				.append("` at <https://")
				.append(route)
				.append(">\n\n"));

		outcome.cves().ifPresent(scan -> sb.append(vulnerabilities(scan)));

		failureDetail(outcome).ifPresent(detail -> sb.append("<details><summary>Output</summary>\n\n```\n")
			.append(detail.strip())
			.append("\n```\n</details>\n\n"));

		sb.append("<sub>Verified `")
			.append(shortSha(outcome.headSha()))
			.append("` on branch `")
			.append(outcome.branch())
			.append("` by advisor-verify-loop</sub>");
		return sb.toString();
	}

	/** GitHub caps a status description at 140 characters, so this stays short. */
	public String statusDescription(VerifyOutcome outcome) {
		if (outcome.verdict() == Verdict.SKIPPED) {
			return "Skipped: " + outcome.reason();
		}
		if (outcome.passed()) {
			if (outcome.smoke().map(s -> s.kind() == SmokeResult.Kind.DISABLED).orElse(false)) {
				return "Built and deployed to Cloud Foundry (smoke checks disabled)" + closesSuffix(outcome);
			}
			String how = outcome.smoke().map(s -> s.kind().label()).orElse("verification");
			return "Built, deployed to Cloud Foundry and passed " + how + closesSuffix(outcome);
		}
		return "Failed at " + failedStage(outcome) + closesSuffix(outcome);
	}

	/** How many rows of any one table are worth reading on a pull request. */
	private static final int MAX_ROWS = 20;

	/**
	 * The vulnerability comparison.
	 *
	 * <p>
	 * Vulnerabilities the pull request <i>introduced</i> are given their own heading and
	 * their own table, immediately under the count. An upgrade that closes three and
	 * opens one is exactly the case this section exists to catch, and a report that led
	 * with the three and buried the one would be worse than no report at all.
	 *
	 * <p>
	 * When there is no baseline the findings are still listed, labelled as a list rather
	 * than a comparison. Reporting "closes 0" for a comparison that was never made would
	 * be a false statement about the pull request.
	 */
	String vulnerabilities(CveScan scan) {
		StringBuilder sb = new StringBuilder("### 🔒 Vulnerabilities\n\n");
		if (scan.delta().isEmpty()) {
			sb.append("No comparison: ").append(scan.baselineNote()).append(". ");
			if (scan.found().isEmpty()) {
				sb.append("Nothing found in the jar this pull request builds.\n\n");
			}
			else {
				sb.append("Present in the jar this pull request builds:\n\n");
				sb.append(findingsTable(scan.found()));
			}
			return sb.append(provenance(scan)).toString();
		}

		CveDelta delta = scan.delta().get();
		sb.append(headline(delta)).append("\n\n");
		if (!delta.closed().isEmpty()) {
			sb.append("| Closed | Severity | Package | Version |\n|---|---|---|---|\n");
			for (CveDelta.Closed c : capped(delta.closed())) {
				sb.append("| ")
					.append(link(c.was()))
					.append(" | ")
					.append(c.was().severityLabel())
					.append(" | `")
					.append(c.was().pkg())
					.append("` | ")
					.append(c.transition())
					.append(" |\n");
			}
			sb.append(more(delta.closed().size())).append('\n');
		}
		if (!delta.introduced().isEmpty()) {
			sb.append("#### ⚠️ Introduced by this pull request\n\n").append(findingsTable(delta.introduced()));
		}
		return sb.append(provenance(scan)).toString();
	}

	private static String headline(CveDelta delta) {
		if (delta.isQuiet()) {
			return "**Closes none.** " + delta.remaining().size() + " still present, unchanged by this pull request.";
		}
		StringBuilder sb = new StringBuilder("**Closes ").append(delta.closed().size()).append("**");
		if (!delta.introduced().isEmpty()) {
			sb.append(", **introduces ").append(delta.introduced().size()).append("**");
		}
		return sb.append(". ").append(delta.remaining().size()).append(" still present.").toString();
	}

	private static String findingsTable(List<Finding> findings) {
		StringBuilder sb = new StringBuilder(
				"| CVE | Severity | Package | Installed | Fixed in |\n|---|---|---|---|---|\n");
		for (Finding f : capped(findings)) {
			sb.append("| ")
				.append(link(f))
				.append(" | ")
				.append(f.severityLabel())
				.append(" | `")
				.append(f.pkg())
				.append("` | ")
				.append(f.installedVersion())
				.append(" | ")
				.append(f.fixedVersion() == null || f.fixedVersion().isBlank() ? "no fix" : f.fixedVersion())
				.append(" |\n");
		}
		return sb.append(more(findings.size())).append('\n').toString();
	}

	private static <T> List<T> capped(List<T> all) {
		return all.size() <= MAX_ROWS ? all : all.subList(0, MAX_ROWS);
	}

	private static String more(int total) {
		return total <= MAX_ROWS ? "" : "\n…and " + (total - MAX_ROWS) + " more.\n";
	}

	private static String link(Finding f) {
		return f.url() == null || f.url().isBlank() ? f.id() : "[" + f.id() + "](" + f.url() + ")";
	}

	/**
	 * Which scanner and which database the numbers came from. Without it a comment read
	 * weeks later cannot be told apart from one whose counts came from a database that
	 * has since moved.
	 */
	private static String provenance(CveScan scan) {
		return "<sub>" + scan.provenance() + scan.baselineSha().map(s -> " · compared against `" + s + "`").orElse("")
				+ " · scanned the jar that was deployed</sub>\n\n";
	}

	/**
	 * Appended to the commit status, which GitHub truncates at 140 characters. Only ever
	 * added when something was actually closed, so the short form stays short.
	 */
	private static String closesSuffix(VerifyOutcome outcome) {
		int closed = outcome.cves().flatMap(CveScan::delta).map(d -> d.closed().size()).orElse(0);
		return closed == 0 ? "" : ", closes " + closed + (closed == 1 ? " CVE" : " CVEs");
	}

	String failedStage(VerifyOutcome outcome) {
		if (outcome.build().map(b -> !b.succeeded()).orElse(true))
			return "build";
		if (outcome.deployment().map(d -> !d.started()).orElse(true))
			return "deploy";
		return "smoke";
	}

	/**
	 * The output of whichever stage failed. Only one is ever shown: the stages are
	 * sequential, so everything before the failure succeeded and has nothing to explain.
	 */
	private Optional<String> failureDetail(VerifyOutcome outcome) {
		if (outcome.passed())
			return Optional.empty();
		return switch (failedStage(outcome)) {
			case "build" -> outcome.build().map(BuildOutcome::output).filter(s -> !s.isBlank());
			case "deploy" -> outcome.deployment().map(Deployment::diagnostics).filter(s -> !s.isBlank());
			default -> outcome.smoke().map(SmokeResult::detail).filter(s -> !s.isBlank());
		};
	}

	private static String buildResult(Optional<BuildOutcome> build) {
		return build.map(b -> b.succeeded() ? "passed" : "**failed**").orElse("not reached");
	}

	private static String deployResult(Optional<Deployment> d) {
		return d.map(v -> v.started() ? "started" : "**failed**").orElse("not reached");
	}

	private static String smokeResult(Optional<SmokeResult> s) {
		return s.map(v -> v.kind() == SmokeResult.Kind.DISABLED ? "skipped (disabled)"
				: (v.passed() ? "passed" : "**failed**") + " (" + v.kind().label() + ")").orElse("not reached");
	}

	private static void row(StringBuilder sb, String stage, String result, Optional<Duration> took) {
		sb.append("| ")
			.append(stage)
			.append(" | ")
			.append(result)
			.append(" | ")
			.append(took.map(VerifyReport::human).orElse("—"))
			.append(" |\n");
	}

	private static String human(Duration d) {
		long seconds = d.toSeconds();
		// A health check that answers on the first poll really does take under a second,
		// and printing "0s" for it reads as though the stage never ran.
		if (seconds == 0) {
			return "<1s";
		}
		return seconds < 60 ? seconds + "s" : (seconds / 60) + "m " + (seconds % 60) + "s";
	}

	private static String shortSha(String sha) {
		if (sha == null || sha.length() < 8)
			return sha == null ? "unknown" : sha;
		return sha.substring(0, 8);
	}

}

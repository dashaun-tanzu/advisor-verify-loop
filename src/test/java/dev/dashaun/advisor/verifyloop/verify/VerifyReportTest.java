package dev.dashaun.advisor.verifyloop.verify;

import dev.dashaun.advisor.verifyloop.build.BuildOutcome;
import dev.dashaun.advisor.verifyloop.cf.Deployment;
import dev.dashaun.advisor.verifyloop.scan.CveDelta;
import dev.dashaun.advisor.verifyloop.scan.CveScan;
import dev.dashaun.advisor.verifyloop.scan.Finding;
import dev.dashaun.advisor.verifyloop.scan.ScanReport;
import dev.dashaun.advisor.verifyloop.smoke.SmokeResult;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class VerifyReportTest {

	private final VerifyReport report = new VerifyReport();

	private static final BuildOutcome GOOD_BUILD = new BuildOutcome(true, Optional.of(Path.of("app.jar")),
			Optional.of(25), "BUILD SUCCESS", Duration.ofMinutes(2));

	private static final Deployment RUNNING = new Deployment(true, "dashaun-demo", "petclinic-upgrade-1",
			"petclinic-upgrade-1", Optional.of("petclinic-upgrade-1.apps.example.com"), "");

	@Test
	void a_passing_report_names_the_route_and_the_space() {
		VerifyOutcome outcome = new VerifyOutcome(Verdict.PASSED, "dashaun-demo/spring-petclinic", 12,
				"advisorbot/upgrade-20260827-201203", "abc1234567", Optional.of(GOOD_BUILD), Optional.of(RUNNING),
				Optional.of(new SmokeResult(true, SmokeResult.Kind.HEALTH, "UP", Duration.ofSeconds(20))), "");
		String body = report.comment(outcome);
		assertThat(body).contains("Verification passed")
			.contains("dashaun-demo / petclinic-upgrade-1")
			.contains("https://petclinic-upgrade-1.apps.example.com")
			.contains("abc12345")
			.contains("advisorbot/upgrade-20260827-201203");
	}

	@Test
	void the_report_says_which_check_actually_ran() {
		VerifyOutcome healthOnly = passing(new SmokeResult(true, SmokeResult.Kind.HEALTH, "UP", Duration.ZERO));
		VerifyOutcome ownTests = passing(new SmokeResult(true, SmokeResult.Kind.MAVEN_PROFILE, "ok", Duration.ZERO));
		assertThat(report.comment(healthOnly)).contains("health check");
		assertThat(report.comment(ownTests)).contains("smoke tests");
		assertThat(report.statusDescription(ownTests)).contains("smoke tests");
	}

	@Test
	void a_failed_build_stops_the_report_at_the_build() {
		VerifyOutcome outcome = new VerifyOutcome(Verdict.FAILED, "org/repo", 3, "advisorbot/patch-1", "sha",
				Optional.of(BuildOutcome.failed("COMPILATION ERROR", Duration.ofMinutes(1))), Optional.empty(),
				Optional.empty(), "build failed");
		assertThat(report.failedStage(outcome)).isEqualTo("build");
		assertThat(report.comment(outcome)).contains("Verification failed")
			.contains("COMPILATION ERROR")
			.contains("not reached");
	}

	@Test
	void a_failed_deploy_shows_the_application_logs() {
		VerifyOutcome outcome = new VerifyOutcome(Verdict.FAILED, "org/repo", 3, "advisorbot/upgrade-1", "sha",
				Optional.of(GOOD_BUILD),
				Optional.of(Deployment.failed("org", "space", "app", "UnsupportedClassVersionError")), Optional.empty(),
				"deploy failed");
		assertThat(report.failedStage(outcome)).isEqualTo("deploy");
		assertThat(report.comment(outcome)).contains("UnsupportedClassVersionError");
	}

	/**
	 * Only the failing stage's output is shown. The stages are sequential, so everything
	 * before it succeeded and has nothing to explain.
	 */
	@Test
	void a_failed_smoke_does_not_dump_the_successful_build_log() {
		VerifyOutcome outcome = new VerifyOutcome(Verdict.FAILED, "org/repo", 3, "advisorbot/upgrade-1", "sha",
				Optional.of(GOOD_BUILD), Optional.of(RUNNING),
				Optional.of(new SmokeResult(false, SmokeResult.Kind.HEALTH, "never reported UP", Duration.ZERO)),
				"smoke failed");
		assertThat(report.failedStage(outcome)).isEqualTo("smoke");
		assertThat(report.comment(outcome)).contains("never reported UP").doesNotContain("BUILD SUCCESS");
	}

	/**
	 * A health check that answers on the first poll really does take under a second, and
	 * printing "0s" for it reads as though the stage never ran.
	 */
	@Test
	void a_sub_second_stage_is_not_reported_as_zero() {
		assertThat(
				report.comment(passing(new SmokeResult(true, SmokeResult.Kind.HEALTH, "UP", Duration.ofMillis(300)))))
			.contains("<1s")
			.doesNotContain("| 0s |");
	}

	/** GitHub rejects a status description longer than 140 characters. */
	@Test
	void the_status_description_stays_short() {
		assertThat(
				report.statusDescription(passing(new SmokeResult(true, SmokeResult.Kind.HEALTH, "UP", Duration.ZERO))))
			.hasSizeLessThanOrEqualTo(140);
	}

	private static final SmokeResult SMOKE_OK = new SmokeResult(true, SmokeResult.Kind.HEALTH, "UP",
			Duration.ofSeconds(3));

	private static VerifyOutcome passing(SmokeResult smoke) {
		return new VerifyOutcome(Verdict.PASSED, "org/repo", 1, "advisorbot/upgrade-1", "abc1234567",
				Optional.of(GOOD_BUILD), Optional.of(RUNNING), Optional.of(smoke), "");
	}

	// --- the vulnerability comparison ---------------------------------------------

	private static Finding finding(String id, String pkg, String version, String severity) {
		return new Finding(id, pkg, version, "2.0", severity, id, "https://example.test/" + id);
	}

	private static CveScan scan(ScanReport before, ScanReport after) {
		return CveScan.of(after.findings(), CveDelta.between(before, after), "abc12345", "trivy 0.74.0");
	}

	@Test
	void the_comment_says_which_vulnerabilities_the_upgrade_closes() {
		ScanReport before = new ScanReport(List.of(finding("CVE-1", "org:lib", "1.0", "HIGH")),
				Map.of("org:lib", "1.0"));
		ScanReport after = new ScanReport(List.of(), Map.of("org:lib", "1.2"));

		String body = report.comment(passing(SMOKE_OK).withCves(Optional.of(scan(before, after))));

		assertThat(body).contains("Vulnerabilities")
			.contains("**Closes 1**")
			.contains("CVE-1")
			.contains("1.0 → 1.2")
			.contains("compared against `abc12345`")
			.contains("trivy 0.74.0");
	}

	/**
	 * An upgrade that closes three and opens one is the case this section exists to
	 * catch, so the one must be as visible as the three.
	 */
	@Test
	void an_introduced_vulnerability_gets_its_own_heading() {
		ScanReport before = new ScanReport(List.of(finding("CVE-1", "org:lib", "1.0", "HIGH")),
				Map.of("org:lib", "1.0"));
		ScanReport after = new ScanReport(List.of(finding("CVE-2", "org:lib", "2.0", "CRITICAL")),
				Map.of("org:lib", "2.0"));

		String body = report.comment(passing(SMOKE_OK).withCves(Optional.of(scan(before, after))));

		assertThat(body).contains("**introduces 1**").contains("Introduced by this pull request").contains("CVE-2");
	}

	/**
	 * Reporting "closes 0" for a comparison that was never made would be a false
	 * statement about the pull request.
	 */
	@Test
	void an_unmeasured_comparison_is_never_reported_as_closing_nothing() {
		CveScan noBaseline = CveScan.withoutBaseline(List.of(finding("CVE-9", "org:lib", "1.0", "HIGH")),
				"`abc12345` could not be built", "trivy 0.74.0");

		String body = report.comment(passing(SMOKE_OK).withCves(Optional.of(noBaseline)));

		assertThat(body).contains("No comparison").contains("could not be built").contains("CVE-9");
		assertThat(body).doesNotContain("Closes");
	}

	@Test
	void an_upgrade_that_closes_nothing_says_so_plainly() {
		ScanReport same = new ScanReport(List.of(finding("CVE-1", "org:lib", "1.0", "LOW")), Map.of("org:lib", "1.0"));
		String body = report.comment(passing(SMOKE_OK).withCves(Optional.of(scan(same, same))));
		assertThat(body).contains("**Closes none.**").contains("1 still present");
	}

	/** A verification with no scan at all carries no section, not an empty one. */
	@Test
	void a_verification_without_a_scan_says_nothing_about_vulnerabilities() {
		assertThat(report.comment(passing(SMOKE_OK))).doesNotContain("Vulnerabilities");
	}

	/**
	 * GitHub truncates a status at 140 characters, so the suffix has to earn its place.
	 */
	@Test
	void the_commit_status_mentions_closed_vulnerabilities_and_stays_short() {
		ScanReport before = new ScanReport(List.of(finding("CVE-1", "org:lib", "1.0", "HIGH")),
				Map.of("org:lib", "1.0"));
		ScanReport after = new ScanReport(List.of(), Map.of("org:lib", "1.2"));

		VerifyOutcome closes = passing(SMOKE_OK).withCves(Optional.of(scan(before, after)));
		VerifyOutcome closesNothing = passing(SMOKE_OK);

		assertThat(report.statusDescription(closes)).contains("closes 1 CVE").hasSizeLessThanOrEqualTo(140);
		assertThat(report.statusDescription(closesNothing)).doesNotContain("closes");
	}

}

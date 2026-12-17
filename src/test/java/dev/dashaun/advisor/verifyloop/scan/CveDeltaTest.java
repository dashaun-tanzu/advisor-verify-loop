package dev.dashaun.advisor.verifyloop.scan;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class CveDeltaTest {

	private static Finding finding(String id, String pkg, String version, String severity) {
		return new Finding(id, pkg, version, "9.9.9", severity, id + " in " + pkg, "https://example.test/" + id);
	}

	private static ScanReport report(List<Finding> findings, Map<String, String> packages) {
		return new ScanReport(findings, packages);
	}

	@Test
	void a_vulnerability_gone_from_the_pull_request_is_closed() {
		ScanReport before = report(List.of(finding("CVE-1", "org:lib", "1.0", "HIGH")), Map.of("org:lib", "1.0"));
		ScanReport after = report(List.of(), Map.of("org:lib", "1.2"));

		CveDelta delta = CveDelta.between(before, after);

		assertThat(delta.closed()).singleElement().satisfies(c -> {
			assertThat(c.was().id()).isEqualTo("CVE-1");
			assertThat(c.transition()).isEqualTo("1.0 → 1.2");
		});
		assertThat(delta.introduced()).isEmpty();
		assertThat(delta.remaining()).isEmpty();
	}

	/** A library dropped altogether closes its CVEs just as surely as one upgraded. */
	@Test
	void a_dependency_that_is_no_longer_bundled_reads_as_removed() {
		ScanReport before = report(List.of(finding("CVE-1", "org:lib", "1.0", "HIGH")), Map.of("org:lib", "1.0"));
		CveDelta delta = CveDelta.between(before, report(List.of(), Map.of()));
		assertThat(delta.closed()).singleElement().extracting(CveDelta.Closed::transition).isEqualTo("1.0 → removed");
	}

	/**
	 * The case the whole feature exists to catch: an upgrade that shuts three
	 * vulnerabilities and opens one.
	 */
	@Test
	void a_vulnerability_only_the_pull_request_has_is_introduced() {
		ScanReport before = report(List.of(finding("CVE-1", "org:lib", "1.0", "HIGH")), Map.of("org:lib", "1.0"));
		ScanReport after = report(List.of(finding("CVE-2", "org:lib", "2.0", "CRITICAL")), Map.of("org:lib", "2.0"));

		CveDelta delta = CveDelta.between(before, after);

		assertThat(delta.closed()).extracting(c -> c.was().id()).containsExactly("CVE-1");
		assertThat(delta.introduced()).extracting(Finding::id).containsExactly("CVE-2");
		assertThat(delta.isQuiet()).isFalse();
	}

	/**
	 * Findings are paired on the identifier and the package, never the version. Keying on
	 * the version - what an upgrade changes by definition - would report every untouched
	 * vulnerability as one closed and an unrelated one introduced.
	 */
	@Test
	void the_same_vulnerability_at_a_new_version_is_still_present_not_closed_and_reintroduced() {
		ScanReport before = report(List.of(finding("CVE-1", "org:lib", "1.0", "HIGH")), Map.of("org:lib", "1.0"));
		ScanReport after = report(List.of(finding("CVE-1", "org:lib", "1.1", "HIGH")), Map.of("org:lib", "1.1"));

		CveDelta delta = CveDelta.between(before, after);

		assertThat(delta.closed()).isEmpty();
		assertThat(delta.introduced()).isEmpty();
		assertThat(delta.remaining()).extracting(Finding::id).containsExactly("CVE-1");
	}

	/** The same identifier against two different libraries is two vulnerabilities. */
	@Test
	void one_identifier_in_two_packages_is_tracked_separately() {
		ScanReport before = report(
				List.of(finding("CVE-1", "org:a", "1.0", "HIGH"), finding("CVE-1", "org:b", "1.0", "HIGH")),
				Map.of("org:a", "1.0", "org:b", "1.0"));
		ScanReport after = report(List.of(finding("CVE-1", "org:b", "1.0", "HIGH")),
				Map.of("org:a", "2.0", "org:b", "1.0"));

		CveDelta delta = CveDelta.between(before, after);

		assertThat(delta.closed()).extracting(c -> c.was().pkg()).containsExactly("org:a");
		assertThat(delta.remaining()).extracting(Finding::pkg).containsExactly("org:b");
	}

	@Test
	void an_upgrade_that_moves_nothing_is_quiet() {
		ScanReport same = report(List.of(finding("CVE-1", "org:lib", "1.0", "LOW")), Map.of("org:lib", "1.0"));
		CveDelta delta = CveDelta.between(same, same);
		assertThat(delta.isQuiet()).isTrue();
		assertThat(delta.remaining()).hasSize(1);
	}

	@Test
	void the_most_severe_findings_come_first() {
		ScanReport before = report(List.of(), Map.of());
		ScanReport after = report(List.of(finding("CVE-LOW", "org:a", "1.0", "LOW"),
				finding("CVE-CRIT", "org:b", "1.0", "CRITICAL"), finding("CVE-MED", "org:c", "1.0", "MEDIUM")),
				Map.of());

		CveDelta delta = CveDelta.between(before, after);

		assertThat(delta.introduced()).extracting(Finding::id).containsExactly("CVE-CRIT", "CVE-MED", "CVE-LOW");
	}

}

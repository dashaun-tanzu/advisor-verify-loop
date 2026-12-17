package dev.dashaun.advisor.verifyloop.scan;

import dev.dashaun.advisor.verifyloop.process.CommandResult;
import dev.dashaun.advisor.verifyloop.process.CommandRunner;
import dev.dashaun.advisor.verifyloop.support.TestProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TrivyScannerTest {

	private final List<List<String>> calls = new ArrayList<>();

	/** Trivy writes its report to the path given after {@code --output}. */
	private CommandRunner writing(String json) {
		return (dir, timeout, env, argv) -> {
			calls.add(argv);
			try {
				Files.writeString(Path.of(argv.get(argv.indexOf("--output") + 1)), json);
			}
			catch (IOException e) {
				throw new AssertionError(e);
			}
			return new CommandResult(0, "", "", Duration.ZERO);
		};
	}

	private TrivyScanner scanner(CommandRunner runner) {
		return new TrivyScanner(runner, TestProperties.scan());
	}

	/**
	 * The single most important assertion in this package. Measured on trivy 0.74.0,
	 * {@code trivy fs} against a Spring Boot jar reports zero language-specific files and
	 * exits zero - an empty report indistinguishable from a clean one. Every pull request
	 * would then silently claim to close nothing.
	 */
	@Test
	void the_subcommand_is_rootfs_because_fs_finds_nothing_in_a_jar(@TempDir Path tmp) throws IOException {
		Path jar = Files.createFile(tmp.resolve("app.jar"));
		scanner(writing("{}")).scan(jar);
		assertThat(calls).singleElement(org.assertj.core.api.InstanceOfAssertFactories.list(String.class))
			.contains("rootfs")
			.doesNotContain("fs");
	}

	/** A closed CVE leaves no finding to read its new version from. */
	@Test
	void every_resolved_package_is_listed_not_only_the_vulnerable_ones(@TempDir Path tmp) throws IOException {
		Path jar = Files.createFile(tmp.resolve("app.jar"));
		scanner(writing("{}")).scan(jar);
		assertThat(calls.get(0)).contains("--list-all-pkgs");
	}

	/**
	 * Trivy's database moves daily. Two halves of one comparison scanned against
	 * different databases would report a CVE published in between as introduced by the
	 * pull request, so only the first scan of a pass may refresh it.
	 */
	@Test
	void the_first_scan_of_a_pass_updates_the_database_and_the_rest_are_pinned_to_it(@TempDir Path tmp)
			throws IOException {
		Path jar = Files.createFile(tmp.resolve("app.jar"));
		TrivyScanner scanner = scanner(writing("{}"));
		scanner.scan(jar);
		scanner.scan(jar);
		assertThat(calls.get(0)).doesNotContain("--skip-db-update");
		assertThat(calls.get(1)).contains("--skip-db-update", "--skip-java-db-update");
	}

	@Test
	void warm_up_downloads_databases_and_pins_all_subsequent_scans(@TempDir Path tmp) throws IOException {
		Path jar = Files.createFile(tmp.resolve("app.jar"));
		TrivyScanner scanner = scanner((dir, timeout, env, argv) -> {
			calls.add(argv);
			int outputIdx = argv.indexOf("--output");
			if (outputIdx >= 0) {
				try {
					Files.writeString(Path.of(argv.get(outputIdx + 1)), "{}");
				}
				catch (IOException e) {
					throw new AssertionError(e);
				}
			}
			return new CommandResult(0, "", "", Duration.ZERO);
		});

		scanner.warmUp();
		scanner.scan(jar);

		assertThat(calls).hasSize(3);
		assertThat(calls.get(0)).contains("rootfs", "--download-db-only");
		assertThat(calls.get(1)).contains("rootfs", "--download-java-db-only");
		assertThat(calls.get(2)).contains("--skip-db-update", "--skip-java-db-update");
	}

	/** A failed scan is an absent answer, never an empty one. */
	@Test
	void a_failing_trivy_reports_nothing_rather_than_a_clean_jar(@TempDir Path tmp) throws IOException {
		Path jar = Files.createFile(tmp.resolve("app.jar"));
		TrivyScanner scanner = scanner((dir, timeout, env, argv) -> new CommandResult(1, "", "boom", Duration.ZERO));
		assertThat(scanner.scan(jar)).isEmpty();
	}

	@Test
	void the_report_carries_findings_and_the_full_package_list() throws Exception {
		ScanReport report = scanner(writing("{}")).parse(TRIVY_OUTPUT);
		assertThat(report.findings()).extracting(Finding::id).containsExactly("CVE-2026-1000", "CVE-2026-49844");
		assertThat(report.findings().get(0).severityLabel()).isEqualTo("CRITICAL");
		assertThat(report.versionOf("org.apache.logging.log4j:log4j-api")).contains("2.24.3");
		assertThat(report.versionOf("com.example:not-vulnerable")).contains("1.4.0");
	}

	/**
	 * Sorted most severe first, so the top of a truncated table is the part that matters.
	 */
	@Test
	void findings_are_ordered_by_severity() throws Exception {
		ScanReport report = scanner(writing("{}")).parse(TRIVY_OUTPUT);
		assertThat(report.findings()).extracting(Finding::severityLabel).containsExactly("CRITICAL", "MEDIUM");
	}

	@Test
	void a_report_with_no_results_parses_to_nothing_found() throws Exception {
		assertThat(scanner(writing("{}")).parse("{\"SchemaVersion\":2}").findings()).isEmpty();
	}

	private static final String TRIVY_OUTPUT = """
			{
			  "SchemaVersion": 2,
			  "ArtifactName": "app.jar",
			  "Results": [
			    {
			      "Target": "Java",
			      "Class": "lang-pkgs",
			      "Type": "jar",
			      "Packages": [
			        { "Name": "org.apache.logging.log4j:log4j-api", "Version": "2.24.3" },
			        { "Name": "com.example:not-vulnerable", "Version": "1.4.0" }
			      ],
			      "Vulnerabilities": [
			        {
			          "VulnerabilityID": "CVE-2026-49844",
			          "PkgName": "org.apache.logging.log4j:log4j-api",
			          "InstalledVersion": "2.24.3",
			          "FixedVersion": "2.25.5, 2.26.1",
			          "Status": "fixed",
			          "Severity": "MEDIUM",
			          "Title": "Malformed JSON output",
			          "PrimaryURL": "https://avd.aquasec.com/nvd/cve-2026-49844"
			        },
			        {
			          "VulnerabilityID": "CVE-2026-1000",
			          "PkgName": "com.example:not-vulnerable",
			          "InstalledVersion": "1.4.0",
			          "FixedVersion": "1.4.1",
			          "Severity": "CRITICAL",
			          "Title": "Something serious",
			          "PrimaryURL": "https://example.test/cve-2026-1000"
			        }
			      ]
			    }
			  ]
			}
			""";

}

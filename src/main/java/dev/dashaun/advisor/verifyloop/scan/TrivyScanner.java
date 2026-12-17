package dev.dashaun.advisor.verifyloop.scan;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import dev.dashaun.advisor.verifyloop.process.CommandResult;
import dev.dashaun.advisor.verifyloop.process.CommandRunner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The only place the {@code trivy} binary is spelled.
 *
 * <p>
 * Two things about this are load-bearing and easy to undo by accident.
 *
 * <p>
 * <b>The subcommand is {@code rootfs}, not {@code fs}.</b> Measured on trivy 0.74.0:
 * {@code trivy fs} against a Spring Boot jar logs {@code Number of language-specific
 * files num=0} and exits <i>zero</i> with an empty report - it never runs the jar
 * analyser at all. That is the worst possible failure for this feature, because an empty
 * report is indistinguishable from a clean one, and every pull request would silently
 * claim to close nothing. {@code rootfs} treats the jar as a filesystem, finds the
 * libraries under {@code BOOT-INF/lib} and reports them. {@link TrivyScannerTest} pins
 * the subcommand for this reason.
 *
 * <p>
 * <b>One database per pass.</b> Trivy's vulnerability database moves daily. A comparison
 * whose two halves were scanned against different databases would report a CVE published
 * between them as introduced by the pull request. So the first scan of a pass is allowed
 * to refresh the database and every scan after it is pinned to what that one downloaded.
 */
@Component
public class TrivyScanner {

	private static final Logger log = LoggerFactory.getLogger(TrivyScanner.class);

	/**
	 * Not {@code fs}. See the class javadoc - {@code fs} silently finds nothing in a jar.
	 */
	static final String SUBCOMMAND = "rootfs";

	private final CommandRunner runner;

	private final ScanProperties props;

	private final ObjectMapper mapper = new JsonMapper();

	/**
	 * Set once the vulnerability and Java databases have been refreshed for this pass;
	 * every scan after that is pinned to the same database snapshot.
	 */
	private volatile boolean databasePinned;

	private final Object dbInitLock = new Object();

	private Optional<String> provenance;

	public TrivyScanner(CommandRunner runner, ScanProperties props) {
		this.runner = runner;
		this.props = props;
	}

	/**
	 * True when trivy is installed. A missing binary is reported as a skipped scan, never
	 * as a failed verification: this application's verdict is about whether the pull
	 * request works, and that does not depend on the reviewer's toolchain.
	 */
	public boolean available() {
		return version().isPresent();
	}

	/**
	 * Something like {@code trivy 0.74.0 · vulnerability DB 2026-08-31}, for the comment
	 * footer. Without it a comment read weeks later cannot be told apart from one whose
	 * numbers came from a different database.
	 */
	public synchronized Optional<String> version() {
		if (provenance == null) {
			provenance = readVersion();
		}
		return provenance;
	}

	private Optional<String> readVersion() {
		CommandResult r = runner.run(null, props.timeout(), props.binary(), "--version", "--format", "json");
		if (!r.ok()) {
			log.debug("trivy is unavailable: {}", r.shortStderr());
			return Optional.empty();
		}
		try {
			JsonNode root = mapper.readTree(r.stdout());
			String v = root.path("Version").asString("unknown");
			String db = root.path("VulnerabilityDB").path("UpdatedAt").asString("");
			return Optional.of(db.isBlank() ? "trivy " + v
					: "trivy " + v + " · vulnerability DB " + db.substring(0, Math.min(10, db.length())));
		}
		catch (Exception e) {
			// Present but unreadable is still present. The version banner is a nicety;
			// refusing to scan over it would trade the whole feature for a footer.
			log.debug("could not parse `trivy --version` output: {}", e.getMessage());
			return Optional.of("trivy");
		}
	}

	/**
	 * Refreshes both Trivy databases once up front before parallel workers start so scans
	 * can immediately pass {@code --skip-db-update --skip-java-db-update} without racing
	 * on the Trivy cache lock.
	 */
	public void warmUp() {
		synchronized (dbInitLock) {
			if (databasePinned) {
				return;
			}
			CommandResult vulnDb = runner.run(null, props.timeout(), props.binary(), SUBCOMMAND, "--download-db-only");
			if (!vulnDb.ok()) {
				log.warn("trivy vulnerability DB warm-up failed (exit {}): {}", vulnDb.exitCode(),
						vulnDb.shortStderr());
				return;
			}
			CommandResult javaDb = runner.run(null, props.timeout(), props.binary(), SUBCOMMAND,
					"--download-java-db-only");
			if (!javaDb.ok()) {
				log.warn("trivy Java DB warm-up failed (exit {}): {}", javaDb.exitCode(), javaDb.shortStderr());
				return;
			}
			databasePinned = true;
			synchronized (this) {
				// Re-read provenance after refresh so the footer reports the updated DB date.
				provenance = null;
			}
			log.info("warmed up and pinned Trivy vulnerability and Java databases");
		}
	}

	/** Scans one jar, or returns empty when trivy could not produce a report. */
	public Optional<ScanReport> scan(Path jar) {
		if (!databasePinned) {
			synchronized (dbInitLock) {
				return runScan(jar);
			}
		}
		return runScan(jar);
	}

	private Optional<ScanReport> runScan(Path jar) {
		Path report = jar.resolveSibling(jar.getFileName() + ".trivy.json");
		List<String> argv = new ArrayList<>(
				List.of(props.binary(), SUBCOMMAND, "--scanners", "vuln", "--format", "json",
						// Every resolved library, not only the vulnerable ones: a closed
						// CVE
						// leaves behind no finding to read its new version from.
						"--list-all-pkgs",
						// Written to a file rather than read off stdout, because the
						// runner caps
						// captured output at 1 MiB and a truncated report is invalid
						// JSON.
						"--output", report.toAbsolutePath().toString()));
		if (props.severities() != null && !props.severities().isEmpty()) {
			argv.add("--severity");
			argv.add(String.join(",", props.severities()));
		}
		if (props.ignoreUnfixed()) {
			argv.add("--ignore-unfixed");
		}
		argv.addAll(pinnedDatabaseFlags());
		argv.add(jar.toAbsolutePath().toString());

		try {
			CommandResult r = runner.run(jar.getParent(), props.timeout(), argv);
			if (!r.ok()) {
				log.warn("trivy failed on {} (exit {}): {}", jar.getFileName(), r.exitCode(), r.shortStderr());
				return Optional.empty();
			}
			markDatabasePinned();
			return Optional.of(parse(Files.readString(report, StandardCharsets.UTF_8)));
		}
		catch (Exception e) {
			log.warn("could not read trivy output for {}: {}", jar.getFileName(), e.getMessage());
			return Optional.empty();
		}
		finally {
			try {
				Files.deleteIfExists(report);
			}
			catch (IOException e) {
				log.debug("could not delete {}: {}", report, e.getMessage());
			}
		}
	}

	/**
	 * Empty for the first scan of the pass, which is allowed to download; the skip flags
	 * for every scan after it, which must see the same database.
	 */
	List<String> pinnedDatabaseFlags() {
		return databasePinned ? List.of("--skip-db-update", "--skip-java-db-update") : List.of();
	}

	private void markDatabasePinned() {
		databasePinned = true;
	}

	ScanReport parse(String json) throws Exception {
		JsonNode root = mapper.readTree(json);
		List<Finding> findings = new ArrayList<>();
		Map<String, String> packages = new LinkedHashMap<>();
		for (JsonNode result : root.path("Results")) {
			for (JsonNode v : result.path("Vulnerabilities")) {
				findings.add(mapper.treeToValue(v, Finding.class));
			}
			for (JsonNode p : result.path("Packages")) {
				String name = p.path("Name").asString("");
				String version = p.path("Version").asString("");
				if (!name.isBlank() && !version.isBlank()) {
					packages.putIfAbsent(name, version);
				}
			}
		}
		findings.sort(Comparator.comparingInt(Finding::severityRank).thenComparing(Finding::key));
		return new ScanReport(List.copyOf(findings), Map.copyOf(packages));
	}

}

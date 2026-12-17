package dev.dashaun.advisor.verifyloop.scan;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * One vulnerability in one bundled library, as trivy reports it.
 *
 * <p>
 * The field names are trivy's own, mapped rather than renamed, so that anyone comparing
 * this against {@code trivy rootfs --format json} output is reading the same words.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record Finding(@JsonProperty("VulnerabilityID") String id, @JsonProperty("PkgName") String pkg,
		@JsonProperty("InstalledVersion") String installedVersion, @JsonProperty("FixedVersion") String fixedVersion,
		@JsonProperty("Severity") String severity, @JsonProperty("Title") String title,
		@JsonProperty("PrimaryURL") String url) {

	private static final List<String> SEVERITY_ORDER = List.of("CRITICAL", "HIGH", "MEDIUM", "LOW");

	/**
	 * What makes two findings the same vulnerability across a version change.
	 *
	 * <p>
	 * Deliberately the identifier and the package, not the package URL: the version is
	 * exactly what an upgrade changes, so keying on it would report every closed CVE as
	 * one vulnerability removed and an unrelated one introduced.
	 */
	public String key() {
		return id + " " + pkg;
	}

	/** Sorts CRITICAL first, and anything trivy could not grade last. */
	public int severityRank() {
		int i = SEVERITY_ORDER.indexOf(severity == null ? "" : severity.toUpperCase());
		return i < 0 ? SEVERITY_ORDER.size() : i;
	}

	public String severityLabel() {
		return severity == null || severity.isBlank() ? "UNKNOWN" : severity.toUpperCase();
	}

}

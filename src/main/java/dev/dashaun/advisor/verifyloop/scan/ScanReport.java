package dev.dashaun.advisor.verifyloop.scan;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * One scan of one jar: what is wrong with it, and what is in it.
 *
 * @param findings the vulnerabilities, most severe first
 * @param packageVersions every library trivy resolved, by name. This is what lets a
 * closed vulnerability be reported as a version transition - "2.24.3 to 2.25.5" - rather
 * than only as an absence, because a fixed CVE leaves no finding behind to read the new
 * version from.
 */
public record ScanReport(List<Finding> findings, Map<String, String> packageVersions) {

	public static ScanReport empty() {
		return new ScanReport(List.of(), Map.of());
	}

	public Optional<String> versionOf(String pkg) {
		return Optional.ofNullable(packageVersions.get(pkg));
	}

}

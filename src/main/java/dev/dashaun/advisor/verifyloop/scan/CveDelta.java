package dev.dashaun.advisor.verifyloop.scan;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * What changed between the commit a pull request branched from and the pull request
 * itself.
 *
 * <p>
 * All three lists matter, and {@link #introduced()} matters most. An upgrade that closes
 * three vulnerabilities and opens one is precisely the case this feature exists to catch,
 * and a report that led with the three would be worse than no report at all.
 *
 * @param closed present in the baseline, gone from the pull request
 * @param introduced present in the pull request, absent from the baseline
 * @param remaining present in both, untouched by this pull request
 */
public record CveDelta(List<Closed> closed, List<Finding> introduced, List<Finding> remaining) {

	/**
	 * A vulnerability this pull request removed, and the version it landed on.
	 *
	 * @param nowVersion the library's version after the upgrade, or empty when the
	 * library is no longer bundled at all
	 */
	public record Closed(Finding was, Optional<String> nowVersion) {

		public String transition() {
			return was.installedVersion() + " → " + nowVersion.orElse("removed");
		}

	}

	public static CveDelta between(ScanReport baseline, ScanReport head) {
		Set<String> headKeys = keysOf(head);
		Set<String> baselineKeys = keysOf(baseline);

		List<Closed> closed = new ArrayList<>();
		for (Finding f : baseline.findings()) {
			if (!headKeys.contains(f.key())) {
				closed.add(new Closed(f, head.versionOf(f.pkg())));
			}
		}
		List<Finding> introduced = new ArrayList<>();
		List<Finding> remaining = new ArrayList<>();
		for (Finding f : head.findings()) {
			(baselineKeys.contains(f.key()) ? remaining : introduced).add(f);
		}

		closed.sort(Comparator.comparingInt((Closed c) -> c.was().severityRank()).thenComparing(c -> c.was().key()));
		introduced.sort(bySeverity());
		remaining.sort(bySeverity());
		return new CveDelta(List.copyOf(closed), List.copyOf(introduced), List.copyOf(remaining));
	}

	/** True when the pull request moved nothing, in either direction. */
	public boolean isQuiet() {
		return closed.isEmpty() && introduced.isEmpty();
	}

	private static Comparator<Finding> bySeverity() {
		return Comparator.comparingInt(Finding::severityRank).thenComparing(Finding::key);
	}

	private static Set<String> keysOf(ScanReport report) {
		Set<String> keys = new LinkedHashSet<>();
		for (Finding f : report.findings()) {
			keys.add(f.key());
		}
		return keys;
	}

}

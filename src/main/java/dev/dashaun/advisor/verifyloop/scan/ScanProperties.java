package dev.dashaun.advisor.verifyloop.scan;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.List;

/**
 * Configuration for the vulnerability scan that answers the question a dependency upgrade
 * exists to answer: which CVEs does this pull request actually close?
 */
@ConfigurationProperties(prefix = "scan")
public record ScanProperties(
		/**
		 * Scanning is informational and never changes a verdict, so turning it off only
		 * removes a section from the comment.
		 */
		boolean enabled, String binary,
		/**
		 * Severities reported. Applied identically to both sides of the comparison, so
		 * narrowing it narrows the delta rather than skewing it.
		 */
		List<String> severities,
		/**
		 * Hide vulnerabilities with no fix available. Off by default: an unfixed
		 * vulnerability simply never moves, so it lands in "still present" and tells a
		 * reviewer something true about the code being shipped.
		 */
		boolean ignoreUnfixed, Duration timeout, Baseline baseline) {

	/**
	 * The build of the commit this pull request branched from, which is the only thing a
	 * "closes" claim can honestly be measured against.
	 */
	public record Baseline(boolean enabled,
			/**
			 * Only the jar is wanted, so the tests are skipped. The baseline commit's
			 * tests are not this pull request's problem, and running them would double
			 * the cost of every cache miss.
			 */
			List<String> arguments,
			/** Baseline jars kept per repository before the oldest are deleted. */
			int keep) {
	}

}

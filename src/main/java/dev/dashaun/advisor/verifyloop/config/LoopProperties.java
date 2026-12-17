package dev.dashaun.advisor.verifyloop.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Optional;

/**
 * The loop's own settings: what happens to a pull request after it verifies green, how
 * many local vs. Cloud Foundry stages may run at once, and which base branch pull
 * requests target.
 *
 * @param merge            squash-merge a green pull request
 * @param parallelism      default concurrency inherited by unset stage limits
 * @param localParallelism max concurrent local Advisor/Maven executions (0 inherits
 *                         {@code parallelism})
 * @param cfParallelism    max concurrent Cloud Foundry deploy operations (0 inherits
 *                         {@code parallelism})
 * @param baseBranch       target base branch for pull requests; supports {@code {date}}
 *                         (expanded to {@code YYYY-MM-DD} in local time). Set to
 *                         {@code default} or blank to use each repository's own default
 *                         branch.
 */
@ConfigurationProperties(prefix = "loop")
public record LoopProperties(boolean merge, int parallelism, int localParallelism, int cfParallelism,
		String baseBranch) {

	public static final String DEFAULT_BRANCH_SENTINEL = "default";

	public static final String DATE_PLACEHOLDER = "{date}";

	private static final DateTimeFormatter ISO_DATE = DateTimeFormatter.ISO_LOCAL_DATE;

	public LoopProperties {
		if (parallelism < 1) {
			parallelism = 1;
		}
		if (localParallelism < 0) {
			localParallelism = 0;
		}
		if (cfParallelism < 0) {
			cfParallelism = 0;
		}
	}

	public int effectiveLocalParallelism() {
		return localParallelism > 0 ? localParallelism : parallelism;
	}

	public int effectiveCfParallelism() {
		return cfParallelism > 0 ? cfParallelism : parallelism;
	}

	/**
	 * Resolves the configured base branch for a pass using {@code clock}'s local date, or
	 * returns {@link Optional#empty()} when each repository's own default branch should
	 * be used.
	 */
	public Optional<String> resolveBaseBranch(Clock clock) {
		if (baseBranch == null) {
			return Optional.empty();
		}
		String trimmed = baseBranch.trim();
		if (trimmed.isEmpty() || DEFAULT_BRANCH_SENTINEL.equalsIgnoreCase(trimmed)) {
			return Optional.empty();
		}
		if (trimmed.contains(DATE_PLACEHOLDER)) {
			trimmed = trimmed.replace(DATE_PLACEHOLDER, ISO_DATE.format(LocalDate.now(clock)));
		}
		return Optional.of(trimmed);
	}
}

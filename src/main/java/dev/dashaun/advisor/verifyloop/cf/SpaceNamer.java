package dev.dashaun.advisor.verifyloop.cf;

import java.util.Locale;

/**
 * Turns a bot branch into its Cloud Foundry verification space name.
 *
 * <p>
 * {@code dashaun-demo/quote-service} on branch
 * {@code advisorbot/upgrade-20260827-201203} becomes the space
 * {@code quote-service-upgrade-20260827-201203} in the org {@code dashaun-demo}.
 *
 * <p>
 * The repository name is part of it, not just the branch suffix. A space name has to be
 * unique within its org, and advisor-loop stamps its branches with a timestamp to the
 * second - two repositories whose pull requests were opened in the same second would
 * otherwise collide, which is rare enough to never appear in testing and confusing enough
 * to cost an afternoon.
 */
public final class SpaceNamer {

	/** Preserve existing space names across verification runs and cleanup. */
	static final int MAX_LENGTH = 38;

	private SpaceNamer() {
	}

	/**
	 * @param slug the repository, {@code namespace/name}
	 * @param branch the pull request's head branch
	 */
	public static String forBranch(String slug, String branch) {
		String repo = slug == null ? "" : slug.substring(slug.lastIndexOf('/') + 1);
		String suffix = branch == null ? "" : branch.substring(branch.lastIndexOf('/') + 1);
		String joined = suffix.isEmpty() ? repo : repo + "-" + suffix;
		String name = sanitize(joined);
		if (name.isEmpty()) {
			throw new IllegalArgumentException("Cannot derive a space name from " + slug + " @ " + branch);
		}
		if (name.length() <= MAX_LENGTH) {
			return name;
		}
		// Trim from the front. The tail carries the branch timestamp, which is the part
		// that makes the name unique; the repository name is the expendable half.
		return trimDashes(name.substring(name.length() - MAX_LENGTH));
	}

	/** The Cloud Foundry org a repository deploys into: its forge namespace, verbatim. */
	public static String orgFor(String slug) {
		int slash = slug == null ? -1 : slug.indexOf('/');
		if (slash <= 0) {
			throw new IllegalArgumentException("Not a namespace/name slug: " + slug);
		}
		return slug.substring(0, slash);
	}

	private static String sanitize(String s) {
		StringBuilder sb = new StringBuilder(s.length());
		for (char c : s.toLowerCase(Locale.ROOT).toCharArray()) {
			boolean legal = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
			if (legal) {
				sb.append(c);
			}
			else if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '-') {
				sb.append('-');
			}
		}
		return trimDashes(sb.toString());
	}

	private static String trimDashes(String s) {
		int from = 0;
		int to = s.length();
		while (from < to && s.charAt(from) == '-')
			from++;
		while (to > from && s.charAt(to - 1) == '-')
			to--;
		return s.substring(from, to);
	}

}

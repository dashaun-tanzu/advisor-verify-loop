package dev.dashaun.advisor.verifyloop.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

@ConfigurationProperties(prefix = "verify")
public record VerifyProperties(
		/** GitHub organizations. Each is also the Cloud Foundry org deployed into. */
		List<String> orgs,
		/** Root of all work; clones, cf homes and state live under here. */
		Path workspace,
		/**
		 * Exact title prefix identifying a bot pull request. Must match advisor-loop's
		 * {@code advisor.bot-prefix}, or this application sees nothing at all.
		 */
		String botPrefix, String gitBinary, String ghBinary, String githubHost, GitLab gitlab,
		String defaultBranchFallback,
		/**
		 * Branch prefixes advisor-loop uses. A pull request's head branch must start with
		 * one of these; the remainder becomes the Cloud Foundry space name.
		 */
		List<String> branchPrefixes, boolean skipArchived, boolean skipForks, boolean skipPrivate, boolean dryRun,
		/** Post the verdict back to the pull request as a comment and a commit status. */
		Report report, Build build, ProcessTimeouts process) {

	public record GitLab(List<String> groups, String host, String binary, boolean includeSubgroups) {
	}

	public record Report(boolean comment, boolean status, String statusContext) {
	}

	/** Driving the pull request's own Maven build. */
	public record Build(String mavenBinary, List<String> goals, Duration timeout) {
	}

	public record ProcessTimeouts(Duration timeoutPerCommand) {
	}

	public Path clonesDir() {
		return workspace.resolve("repos");
	}

	/**
	 * The working copy this application does everything in, for one repository. One clone
	 * per repository is deliberate: the open half and the verify half used to run in two
	 * applications with two clones, and re-cloning costs tens of seconds per repository
	 * per pass. Clones and baselines live under {@code <workspace>/<org>/<repo>}, so
	 * deleting the workspace is the reset.
	 */
	public Path repoDir(String slug) {
		String[] parts = slug.split("/", 2);
		return workspace.resolve(parts[0]).resolve(parts[1]);
	}

	/**
	 * Root for the per-repository {@code CF_HOME} directories. The cf CLI keeps its
	 * target in a single config file, so every repository gets its own.
	 */
	/**
	 * Baseline jars for the vulnerability comparison, keyed by the commit they were built
	 * from. Keeping them under the workspace means deleting the workspace rebuilds them,
	 * which is the safe direction to be wrong in.
	 */
	public Path baselinesDir() {
		return workspace.resolve("baselines");
	}

	public Path cfHomesDir() {
		return workspace.resolve("cf");
	}
}

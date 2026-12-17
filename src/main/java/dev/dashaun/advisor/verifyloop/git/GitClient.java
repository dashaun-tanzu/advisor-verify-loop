package dev.dashaun.advisor.verifyloop.git;

import dev.dashaun.advisor.verifyloop.config.AdvisorProperties;
import dev.dashaun.advisor.verifyloop.config.VerifyProperties;
import dev.dashaun.advisor.verifyloop.forge.ForgeClient;
import dev.dashaun.advisor.verifyloop.process.CommandFailedException;
import dev.dashaun.advisor.verifyloop.process.CommandResult;
import dev.dashaun.advisor.verifyloop.process.CommandRunner;
import dev.dashaun.advisor.verifyloop.process.Retry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Git for the whole loop: check branches out, build them, and - because this application
 * also opens the pull requests - commit, push, and create branches. Still no force-push,
 * and nothing is ever deleted from the forge's history.
 */
@Component
public class GitClient {

	private static final Logger log = LoggerFactory.getLogger(GitClient.class);

	/**
	 * Advisor writes {@code .advisor/} into the repository root and drives Maven/Gradle,
	 * which fill {@code target/} and {@code build/}. None of that belongs in a pull
	 * request, and left untracked it also makes {@code git status} look dirty when
	 * advisor changed nothing at all.
	 */
	private static final List<String> LOCAL_EXCLUDES = List.of(".advisor/", "target/", "build/");

	private final CommandRunner runner;

	private final VerifyProperties props;

	private final AdvisorProperties advisor;

	public GitClient(CommandRunner runner, VerifyProperties props, AdvisorProperties advisor) {
		this.runner = runner;
		this.props = props;
		this.advisor = advisor;
	}

	public boolean isCloned(Path repoDir) {
		return Files.exists(repoDir.resolve(".git"));
	}

	public void clone(ForgeClient forge, String slug, Path target) {
		try {
			Files.createDirectories(target.getParent());
		}
		catch (IOException e) {
			throw new UncheckedIOException("Cannot create parent of " + target, e);
		}
		runner.runOrThrow(target.getParent(), timeout(), props.gitBinary(), "clone", forge.cloneUrl(slug),
				target.getFileName().toString());
	}

	/**
	 * Brings the working copy to a pristine copy of {@code branch} as origin has it.
	 *
	 * <p>
	 * Always fetches, resets and cleans. A verification that inherited a stale
	 * {@code target/} from the previous pull request would either build the wrong bytes
	 * or, worse, deploy them - so the tree is made pristine every time rather than
	 * trusted.
	 *
	 * <p>
	 * The branch is expected on {@code origin}: advisor-loop pushes its
	 * {@code advisorbot/*} branches to the repository itself, not to a fork. A pull
	 * request from a fork would not resolve here, and is reported as a failure rather
	 * than silently verifying the wrong commit.
	 */
	public void checkoutBranch(ForgeClient forge, String slug, Path target, String branch) {
		if (!isCloned(target)) {
			clone(forge, slug, target);
			useForgeCredentials(forge, target);
		}
		else {
			try {
				runner.runOrThrow(target, timeout(), props.gitBinary(), "fetch", "--prune", "origin");
			}
			catch (CommandFailedException e) {
				log.warn("fetch failed for {} ({}); re-cloning", slug, e.getMessage());
				deleteRecursively(target);
				clone(forge, slug, target);
				useForgeCredentials(forge, target);
			}
		}
		runner.runOrThrow(target, timeout(), props.gitBinary(), "checkout", "-B", branch, "origin/" + branch);
		runner.runOrThrow(target, timeout(), props.gitBinary(), "reset", "--hard", "origin/" + branch);
		runner.runOrThrow(target, timeout(), props.gitBinary(), "clean", "-fdx");
	}

	/**
	 * Routes HTTPS credentials for the forge's host through its own CLI. Clones use
	 * HTTPS, and a machine configured for SSH git operations has no HTTPS credential of
	 * its own; delegating to the forge CLI reuses the authentication the rest of this
	 * application already depends on, and setting it on the clone leaves the machine's
	 * global git config untouched.
	 */
	public void useForgeCredentials(ForgeClient forge, Path repoDir) {
		runner.run(repoDir, timeout(), props.gitBinary(), "config", "credential.https://" + forge.host() + ".helper",
				"!" + forge.cliBinary() + " auth git-credential");
	}

	/**
	 * Brings a second working copy to one exact commit, detached.
	 *
	 * <p>
	 * Used only for the vulnerability baseline, which is built from the commit a pull
	 * request branched off rather than from any branch. Still read-only: a detached
	 * checkout creates no branch and nothing is ever pushed from it.
	 */
	public void checkoutSha(ForgeClient forge, String slug, Path target, String sha) {
		if (!isCloned(target)) {
			clone(forge, slug, target);
			useForgeCredentials(forge, target);
		}
		else {
			runner.run(target, timeout(), props.gitBinary(), "fetch", "--prune", "origin");
		}
		runner.runOrThrow(target, timeout(), props.gitBinary(), "checkout", "--detach", sha);
		runner.runOrThrow(target, timeout(), props.gitBinary(), "reset", "--hard", sha);
		runner.runOrThrow(target, timeout(), props.gitBinary(), "clean", "-fdx");
	}

	/**
	 * The commit where {@code branch} left {@code base}, or {@code null} when the two
	 * have no common ancestor.
	 *
	 * <p>
	 * This, not the tip of the default branch, is what a pull request must be compared
	 * against. Diffing against the tip would credit - or blame - the pull request for
	 * every unrelated commit that landed on the default branch since the bot cut its
	 * branch.
	 */
	public String mergeBase(Path repoDir, String base, String branch) {
		CommandResult r = runner.run(repoDir, timeout(), props.gitBinary(), "merge-base", base, branch);
		return r.ok() && !r.stdout().isBlank() ? r.stdout().trim() : null;
	}

	/** The commit the working copy is on, or {@code null} when it has none. */
	public String headSha(Path repoDir) {
		CommandResult r = runner.run(repoDir, timeout(), props.gitBinary(), "rev-parse", "HEAD");
		return r.ok() && !r.stdout().isBlank() ? r.stdout().trim() : null;
	}

	/**
	 * Clones the repository if absent, or fetches and prunes {@code origin} when already
	 * cloned. Re-clones when a fetch fails so a corrupted working copy recovers cleanly.
	 */
	public void sync(ForgeClient forge, String slug, Path target) {
		if (!isCloned(target)) {
			clone(forge, slug, target);
			configureClone(forge, target);
			return;
		}
		try {
			runner.runOrThrow(target, timeout(), props.gitBinary(), "fetch", "--prune", "origin");
		}
		catch (CommandFailedException e) {
			log.warn("sync failed for {} ({}); re-cloning", slug, e.getMessage());
			deleteRecursively(target);
			clone(forge, slug, target);
		}
		configureClone(forge, target);
	}

	/** True when {@code origin/<branch>} exists in the local remote-tracking refs. */
	public boolean hasRemoteBranch(Path repoDir, String branch) {
		return runner
			.run(repoDir, timeout(), props.gitBinary(), "rev-parse", "--verify", "--quiet",
					"refs/remotes/origin/" + branch)
			.ok();
	}

	/**
	 * Creates {@code branch} at {@code origin/<seedBranch>} (or local {@code seedBranch}
	 * when no remote-tracking ref exists) and pushes it to {@code origin} unless
	 * {@code dryRun} is true.
	 */
	public void createBranchFrom(Path repoDir, String branch, String seedBranch, boolean dryRun) {
		String seedRef = hasRemoteBranch(repoDir, seedBranch) ? "origin/" + seedBranch : seedBranch;
		runner.runOrThrow(repoDir, timeout(), props.gitBinary(), "checkout", "-B", branch, seedRef);
		push(repoDir, branch, dryRun);
	}

	/**
	 * Brings the working copy to a pristine copy of {@code defaultBranch}. Always resets
	 * and cleans, so a half-applied upgrade from an earlier pass is never inherited.
	 */
	public void ensureFresh(ForgeClient forge, String slug, Path target, String defaultBranch) {
		if (!isCloned(target)) {
			clone(forge, slug, target);
			configureClone(forge, target);
			resetTo(target, defaultBranch);
			return;
		}
		try {
			runner.runOrThrow(target, timeout(), props.gitBinary(), "fetch", "--prune", "origin");
			resetTo(target, defaultBranch);
		}
		catch (CommandFailedException e) {
			log.warn("ensureFresh failed for {} ({}); re-cloning", slug, e.getMessage());
			deleteRecursively(target);
			clone(forge, slug, target);
			configureClone(forge, target);
			resetTo(target, defaultBranch);
			return;
		}
		configureClone(forge, target);
	}

	/** Per-clone setup that must survive a re-clone: credentials and local excludes. */
	private void configureClone(ForgeClient forge, Path target) {
		useForgeCredentials(forge, target);
		excludeBuildArtifacts(target);
	}

	/**
	 * Registers {@link #LOCAL_EXCLUDES} in the clone's {@code .git/info/exclude}. This is
	 * local to the clone and never committed. Excludes only apply to untracked files, so
	 * a repository that genuinely tracks one of these paths still reports its
	 * modifications.
	 */
	public void excludeBuildArtifacts(Path repoDir) {
		Path exclude = repoDir.resolve(".git/info/exclude");
		try {
			Files.createDirectories(exclude.getParent());
			List<String> existing = Files.exists(exclude) ? Files.readAllLines(exclude) : new ArrayList<>();
			List<String> missing = LOCAL_EXCLUDES.stream().filter(e -> !existing.contains(e)).toList();
			if (missing.isEmpty())
				return;
			StringBuilder sb = new StringBuilder();
			if (!existing.isEmpty() && !existing.get(existing.size() - 1).isBlank())
				sb.append('\n');
			sb.append("# added by advisor-verify-loop\n");
			missing.forEach(e -> sb.append(e).append('\n'));
			Files.writeString(exclude, sb.toString(), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
		}
		catch (IOException e) {
			log.warn("Could not write local excludes for {}: {}", repoDir, e.getMessage());
		}
	}

	/**
	 * Discards all local work and returns to {@code origin/<branch>} (or local
	 * {@code branch} during a dry run when the remote branch has not been pushed yet).
	 */
	public void resetTo(Path repoDir, String branch) {
		String targetRef = hasRemoteBranch(repoDir, branch) ? "origin/" + branch : branch;
		runner.runOrThrow(repoDir, timeout(), props.gitBinary(), "checkout", "-B", branch, targetRef);
		runner.runOrThrow(repoDir, timeout(), props.gitBinary(), "reset", "--hard", targetRef);
		runner.runOrThrow(repoDir, timeout(), props.gitBinary(), "clean", "-fdx");
	}

	public void checkout(Path repoDir, String branch) {
		runner.runOrThrow(repoDir, timeout(), props.gitBinary(), "checkout", branch);
	}

	/**
	 * True when the clone contains no commits, which is how an empty GitHub repository
	 * looks after a successful clone. Such a repo has nothing to upgrade and is not a
	 * failure.
	 */
	public boolean hasNoCommits(Path repoDir) {
		return !runner.run(repoDir, timeout(), props.gitBinary(), "rev-parse", "--verify", "HEAD").ok();
	}

	public void setIdentity(Path repoDir) {
		runner.runOrThrow(repoDir, timeout(), props.gitBinary(), "config", "user.name", advisor.git().userName());
		runner.runOrThrow(repoDir, timeout(), props.gitBinary(), "config", "user.email", advisor.git().userEmail());
		// Automated AdvisorBot commits run unattended (e.g. inside screen) without a
		// human signing key unlocked; disable inherited global commit.gpgsign so git
		// commit never blocks waiting for a passphrase prompt.
		runner.runOrThrow(repoDir, timeout(), props.gitBinary(), "config", "commit.gpgsign", "false");
	}

	public void checkoutNewBranch(Path repoDir, String branch) {
		CommandResult exists = runner.run(repoDir, timeout(), props.gitBinary(), "rev-parse", "--verify", branch);
		if (exists.ok()) {
			runner.run(repoDir, timeout(), props.gitBinary(), "branch", "-D", branch);
		}
		runner.runOrThrow(repoDir, timeout(), props.gitBinary(), "checkout", "-b", branch);
	}

	public boolean hasChanges(Path repoDir) {
		CommandResult r = runner.runOrThrow(repoDir, timeout(), props.gitBinary(), "status", "--porcelain");
		return !r.stdout().isBlank();
	}

	public void addAll(Path repoDir) {
		runner.runOrThrow(repoDir, timeout(), props.gitBinary(), "add", "-A");
	}

	public void commit(Path repoDir, String message) {
		runner.runOrThrow(repoDir, timeout(), props.gitBinary(), "commit", "--no-gpg-sign", "-m", message);
	}

	public void push(Path repoDir, String branch, boolean dryRun) {
		if (dryRun) {
			log.info("[dry-run] git push origin {}", branch);
			return;
		}
		Retry.withBackoff(3, Duration.ofSeconds(5), () -> {
			runner.runOrThrow(repoDir, timeout(), props.gitBinary(), "push", "-u", "origin", branch);
			return null;
		}, "push of " + branch, log);
	}

	private Duration timeout() {
		return props.process().timeoutPerCommand();
	}

	private static void deleteRecursively(Path dir) {
		if (!Files.exists(dir))
			return;
		try (var s = Files.walk(dir)) {
			for (Path p : s.sorted(Comparator.reverseOrder()).toList()) {
				Files.deleteIfExists(p);
			}
		}
		catch (IOException e) {
			log.warn("Failed to delete {}: {}", dir, e.getMessage());
		}
	}

}

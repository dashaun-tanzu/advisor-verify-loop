package dev.dashaun.advisor.verifyloop.forge;

import dev.dashaun.advisor.verifyloop.forge.model.PrSummary;
import dev.dashaun.advisor.verifyloop.forge.model.RepoSummary;

import java.util.List;

/**
 * Everything the loop needs from a code host, so the pipeline never mentions GitHub or
 * GitLab.
 *
 * <p>
 * "PR" is used throughout for what GitLab calls a merge request;
 * {@link Forge#changeRequestAbbrev()} supplies the right word for anything the user sees.
 *
 * <p>
 * This application both opens and answers the bot's pull requests. What it deliberately
 * does not do is close a pull request it could not merge - a non-mergeable one gets a
 * comment and stays open for a human.
 */
public interface ForgeClient {

	Forge forge();

	/** True when the CLI for this forge is present and authenticated. */
	boolean authStatus();

	/** Every repository in the namespace. */
	List<RepoSummary> listRepos(String namespace);

	String getDefaultBranch(String slug);

	/** Switches the repository's default branch on the forge (leaving prior branches intact). */
	void setDefaultBranch(String slug, String branch, boolean dryRun);

	/** Open bot pull/merge requests whose title starts with {@code titlePrefix}. */
	List<PrSummary> listOpenPrsByPrefix(String slug, String titlePrefix);

	/** Opens a pull request and returns its URL. */
	String createPr(String slug, String base, String head, String title, String body, boolean dryRun);

	/** Closes a pull request; used only for stale bot pull requests this app opened. */
	void closePr(String slug, int number, boolean dryRun);

	/** Deletes a branch; used to clean up behind a merged or superseded bot pull request. */
	void deleteBranch(String slug, String branch, boolean dryRun);

	/**
	 * Squash-merges a pull request.
	 * @return true when the forge accepted the merge
	 */
	boolean mergePr(String slug, int number, boolean dryRun);

	/** Posts the verdict as a comment on the pull request. */
	void comment(String slug, int number, String body, boolean dryRun);

	/**
	 * Attaches the verdict to {@code sha} as a commit status, which is what turns the
	 * pull request's own header green or red.
	 *
	 * <p>
	 * Best effort: a forge that rejects the status must not turn a green verification
	 * red.
	 */
	void setStatus(String slug, String sha, CheckState state, String description, String targetUrl, boolean dryRun);

	/** HTTPS URL used to clone {@code slug} from this forge. */
	String cloneUrl(String slug);

	/** Host name used for git credential configuration, e.g. {@code github.com}. */
	String host();

	/** CLI binary providing {@code auth git-credential} for HTTPS clones. */
	String cliBinary();

}

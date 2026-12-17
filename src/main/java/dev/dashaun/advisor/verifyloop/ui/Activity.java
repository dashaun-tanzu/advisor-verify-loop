package dev.dashaun.advisor.verifyloop.ui;

import dev.dashaun.advisor.verifyloop.forge.Forge;

/** The activity names shown in the middle column of the run output. */
public final class Activity {

	public static final String LIST_REPOS = "list repos";

	public static final String CLONE = "clone";

	public static final String BASE_BRANCH = "base branch";

	public static final String BUILD_CONFIG_GET = "build-config get";

	public static final String UPGRADE_PLAN_GET = "upgrade-plan get";

	public static final String UPGRADE_PLAN_APPLY = "upgrade-plan apply";

	public static final String PATCH_APPLY = "patch apply";

	public static final String MAPPING_CREATE = "mapping create";

	public static final String MAPPING_ROLLBACK = "mapping rollback";

	public static final String CHECKOUT = "checkout";

	public static final String BUILD = "mvn verify";

	public static final String DEPLOY = "cf push";

	public static final String SMOKE = "smoke";

	/**
	 * Comparing the pull request's vulnerabilities against the commit it branched from.
	 */
	public static final String SCAN = "cve scan";

	/** Posting the verdict back to the pull request. */
	public static final String REPORT = "report";

	public static final String MERGE = "merge";

	public static final String PROD = "prod deploy";

	public static final String TEARDOWN = "space delete";

	/** Deleting a space left behind by an earlier pass. */
	public static final String REAP = "orphan space";

	/**
	 * The pull request's head has not moved since it was last answered, so nothing is
	 * rebuilt. This is the row that makes a re-run cheap.
	 */
	public static final String UNCHANGED = "unchanged";

	/** Suffixes an activity with the pull request it belongs to, e.g. {@code merge PR 12}. */
	public static String of(String activity, Forge forge, int number) {
		return activity + " " + forge.changeRequestAbbrev() + " " + number;
	}

	/** A repository with a bot pull request younger than the staleness window. */
	public static String freshRequest(Forge forge) {
		return "fresh " + forge.changeRequestAbbrev().toLowerCase();
	}

	/** A bot pull request older than the staleness window, deleted to make room. */
	public static String staleRequestDelete(Forge forge) {
		return "stale " + forge.changeRequestAbbrev().toLowerCase() + " delete";
	}

	public static String upgradeRequest(Forge forge) {
		return "upgrade " + forge.changeRequestAbbrev().toLowerCase();
	}

	public static String patchRequest(Forge forge) {
		return "patch " + forge.changeRequestAbbrev().toLowerCase();
	}

	private Activity() {
	}

}

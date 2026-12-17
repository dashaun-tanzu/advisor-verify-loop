package dev.dashaun.advisor.verifyloop.verify;

/** How far a pull request got. */
public enum Verdict {

	/** Built, deployed, and answered its smoke tests. */
	PASSED,
	/** The build, the deployment or the smoke tests failed. */
	FAILED,
	/** Not a Maven project, or nothing this application knows how to verify. */
	SKIPPED,
	/** Verified green and squash-merged; recorded so a re-run does not redo it. */
	MERGED

}

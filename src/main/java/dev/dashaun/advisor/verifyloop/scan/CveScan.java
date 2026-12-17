package dev.dashaun.advisor.verifyloop.scan;

import java.util.List;
import java.util.Optional;

/**
 * The vulnerability half of a verification: what is in the jar that was deployed, and -
 * when a baseline could be built - what this pull request changed about it.
 *
 * <p>
 * This never contributes to the verdict. A scan that cannot run, or a baseline that
 * cannot be built, removes a section from the comment and nothing else; a pull request is
 * red only when it fails to build, deploy or smoke test.
 *
 * @param found every vulnerability in the pull request's own jar
 * @param delta absent when there is no baseline to compare against
 * @param baselineSha the commit the comparison was made against, so a reader can tell
 * what "closes" was measured relative to
 * @param baselineNote why there is no delta, when there is none. Saying so is the point:
 * an unmeasured comparison reported as "closes 0" is a false statement about the pull
 * request, and the one thing this feature must never do.
 * @param provenance the trivy and database versions the numbers came from
 */
public record CveScan(List<Finding> found, Optional<CveDelta> delta, String baselineNote, Optional<String> baselineSha,
		String provenance) {

	public static CveScan withoutBaseline(List<Finding> found, String note, String provenance) {
		return new CveScan(found, Optional.empty(), note, Optional.empty(), provenance);
	}

	public static CveScan of(List<Finding> found, CveDelta delta, String baselineSha, String provenance) {
		return new CveScan(found, Optional.of(delta), "", Optional.of(baselineSha), provenance);
	}

	/** The one-line form for the activity table, e.g. {@code -3 +1, 7 left}. */
	public String summary() {
		return delta
			.map(d -> "-" + d.closed().size() + " +" + d.introduced().size() + ", " + d.remaining().size() + " left")
			.orElseGet(() -> found.size() + " found, no baseline");
	}

}

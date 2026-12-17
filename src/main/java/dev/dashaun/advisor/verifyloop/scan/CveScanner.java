package dev.dashaun.advisor.verifyloop.scan;

import dev.dashaun.advisor.verifyloop.config.VerifyProperties;
import dev.dashaun.advisor.verifyloop.forge.ForgeClient;
import dev.dashaun.advisor.verifyloop.forge.model.PrSummary;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.Optional;

/**
 * Answers, for one pull request, the question a dependency upgrade exists to answer:
 * which vulnerabilities does this close?
 *
 * <p>
 * The subject of both scans is the executable jar - the same artifact that is pushed to
 * Cloud Foundry, not the POM. It is what actually ships, it carries the resolved
 * transitive dependencies with no resolution of this application's own, and stage (e) has
 * already built it, so scanning costs about a second.
 *
 * <p>
 * Nothing here can fail a verification. Every path that cannot produce an answer produces
 * an honest absence instead, because the one unacceptable outcome is a pull request
 * reported as closing nothing when nothing was measured.
 */
@Component
public class CveScanner {

	private static final Logger log = LoggerFactory.getLogger(CveScanner.class);

	private final TrivyScanner trivy;

	private final BaselineJars baselines;

	private final ScanProperties props;

	private final VerifyProperties verify;

	public CveScanner(TrivyScanner trivy, BaselineJars baselines, ScanProperties props, VerifyProperties verify) {
		this.trivy = trivy;
		this.baselines = baselines;
		this.props = props;
		this.verify = verify;
	}

	/**
	 * True when a scan would be attempted at all, so callers can stay silent otherwise.
	 */
	public boolean enabled() {
		return props.enabled();
	}

	/** Refreshes and pins Trivy databases once before parallel workers start scanning. */
	public void warmUp() {
		if (!props.enabled() || !trivy.available()) {
			return;
		}
		trivy.warmUp();
	}

	/**
	 * @param repoDir the pull request's working copy, already on its head commit
	 * @param jar the jar that was built from it
	 * @return empty only when no scan could be run at all
	 */
	public Optional<CveScan> scan(ForgeClient forge, String slug, PrSummary pr, Path repoDir, Path jar) {
		if (!props.enabled()) {
			return Optional.empty();
		}
		Optional<String> provenance = trivy.version();
		if (provenance.isEmpty()) {
			log.info("`{}` is not available; no vulnerability comparison will be reported", props.binary());
			return Optional.empty();
		}
		Optional<ScanReport> head = trivy.scan(jar);
		if (head.isEmpty()) {
			return Optional.empty();
		}

		Baseline baseline = baselineFor(forge, slug, pr, repoDir);
		if (baseline.report().isEmpty()) {
			return Optional.of(CveScan.withoutBaseline(head.get().findings(), baseline.note(), provenance.get()));
		}
		return Optional.of(CveScan.of(head.get().findings(), CveDelta.between(baseline.report().get(), head.get()),
				shortSha(baseline.sha()), provenance.get()));
	}

	/**
	 * The baseline, or the reason there is not one. The reason is carried rather than
	 * logged away because it is printed on the pull request: a reviewer who is shown a
	 * vulnerability list with no comparison needs to know it is not a claim that the
	 * upgrade changed nothing.
	 */
	private Baseline baselineFor(ForgeClient forge, String slug, PrSummary pr, Path repoDir) {
		if (!props.baseline().enabled()) {
			return new Baseline(Optional.empty(), "", "baseline comparison is disabled");
		}
		Optional<String> mergeBase = baselines.mergeBase(repoDir, baseBranch(forge, slug, pr), pr.headRefName());
		if (mergeBase.isEmpty()) {
			return new Baseline(Optional.empty(), "", "the branch and its base share no common commit");
		}
		Optional<Path> baselineJar = baselines.jarFor(forge, slug, mergeBase.get());
		if (baselineJar.isEmpty()) {
			return new Baseline(Optional.empty(), mergeBase.get(),
					"`" + shortSha(mergeBase.get()) + "` could not be built");
		}
		Optional<ScanReport> report = trivy.scan(baselineJar.get());
		if (report.isEmpty()) {
			return new Baseline(Optional.empty(), mergeBase.get(),
					"`" + shortSha(mergeBase.get()) + "` could not be scanned");
		}
		return new Baseline(report, mergeBase.get(), "");
	}

	/**
	 * The pull request's own base branch, which is what it will actually merge into.
	 * Falls back to the repository default only when the forge did not report one.
	 */
	private String baseBranch(ForgeClient forge, String slug, PrSummary pr) {
		if (pr.baseRefName() != null && !pr.baseRefName().isBlank()) {
			return pr.baseRefName();
		}
		try {
			String def = forge.getDefaultBranch(slug);
			if (def != null && !def.isBlank()) {
				return def;
			}
		}
		catch (RuntimeException e) {
			log.debug("could not read the default branch of {}: {}", slug, e.getMessage());
		}
		return verify.defaultBranchFallback();
	}

	private static String shortSha(String sha) {
		return sha.length() <= 8 ? sha : sha.substring(0, 8);
	}

	private record Baseline(Optional<ScanReport> report, String sha, String note) {
	}

}

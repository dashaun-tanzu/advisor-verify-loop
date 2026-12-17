package dev.dashaun.advisor.verifyloop.scan;

import dev.dashaun.advisor.verifyloop.build.BuildOutcome;
import dev.dashaun.advisor.verifyloop.build.MavenBuilder;
import dev.dashaun.advisor.verifyloop.config.VerifyProperties;
import dev.dashaun.advisor.verifyloop.forge.ForgeClient;
import dev.dashaun.advisor.verifyloop.git.GitClient;
import dev.dashaun.advisor.verifyloop.pipeline.StageCoordinator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * The jar of the commit a pull request branched from, built once and kept.
 *
 * <p>
 * This is the expensive half of the feature, and the cache is what makes it affordable.
 * The key is the merge base, which is the same commit for every open bot pull request on
 * a repository, so one baseline build serves all of them and survives until the default
 * branch actually moves. It is the same bargain {@code VerifyState} makes: pay once for
 * something that has not changed.
 *
 * <p>
 * The jar is cached, not the findings. Trivy's database moves daily, so cached findings
 * would be compared against a pull request scanned days later and report vulnerabilities
 * published in between as introduced by the upgrade. Rescanning the kept jar on every
 * pass costs under a second and keeps both halves of the comparison honest.
 *
 * <p>
 * The baseline is built in its own checkout directory. Reusing the pull request's working
 * copy would mean checking out the base commit, building, and checking the branch back
 * out - which throws away the jar that was just verified and deployed.
 */
@Component
public class BaselineJars {

	private static final Logger log = LoggerFactory.getLogger(BaselineJars.class);

	private final GitClient git;

	private final MavenBuilder maven;

	private final VerifyProperties props;

	private final ScanProperties scan;

	private final StageCoordinator stages;

	public BaselineJars(GitClient git, MavenBuilder maven, VerifyProperties props, ScanProperties scan,
			StageCoordinator stages) {
		this.git = git;
		this.maven = maven;
		this.props = props;
		this.scan = scan;
		this.stages = stages;
	}

	/**
	 * The commit {@code branch} left {@code baseBranch}, as the pull request's own clone
	 * sees it. Falls back to the local {@code baseBranch} ref when {@code origin/<base>}
	 * does not exist (such as a dry run against a not-yet-pushed demo branch).
	 */
	public Optional<String> mergeBase(Path prRepoDir, String baseBranch, String branch) {
		String sha = git.mergeBase(prRepoDir, "origin/" + baseBranch, branch);
		if (sha == null) {
			sha = git.mergeBase(prRepoDir, baseBranch, branch);
		}
		return Optional.ofNullable(sha);
	}

	/**
	 * The baseline jar for one commit, built if this is the first time it is asked for.
	 */
	public Optional<Path> jarFor(ForgeClient forge, String slug, String sha) {
		Path cached = cachePath(slug, sha);
		if (Files.isRegularFile(cached)) {
			log.debug("baseline for {}@{} is cached", slug, sha);
			return Optional.of(cached);
		}
		return build(forge, slug, sha).flatMap(jar -> store(jar, cached));
	}

	private Optional<Path> build(ForgeClient forge, String slug, String sha) {
		Path workDir = props.repoDir(slug).resolveSibling(props.repoDir(slug).getFileName() + "__baseline");
		try {
			git.checkoutSha(forge, slug, workDir, sha);
		}
		catch (RuntimeException e) {
			log.warn("could not check out baseline {}@{}: {}", slug, sha, e.getMessage());
			return Optional.empty();
		}
		if (!maven.isMavenProject(workDir)) {
			return Optional.empty();
		}
		BuildOutcome outcome = stages.withLocalSlot(() -> maven.build(workDir, scan.baseline().arguments()));
		if (!outcome.succeeded()) {
			// Entirely ordinary: the baseline is why the pull request exists, and an old
			// commit that no longer builds is a reason to report no comparison, never a
			// reason to fail the pull request that fixes it.
			log.info("baseline {}@{} does not build; no comparison will be reported", slug, sha);
			return Optional.empty();
		}
		return outcome.jar();
	}

	private Optional<Path> store(Path jar, Path cached) {
		try {
			Files.createDirectories(cached.getParent());
			Files.copy(jar, cached, StandardCopyOption.REPLACE_EXISTING);
			prune(cached.getParent());
			return Optional.of(cached);
		}
		catch (IOException e) {
			// The jar is still usable for this pass; only the saving is lost. Pruning is
			// deliberately not attempted here - the fallback path lives inside the
			// repository's own target/ directory, and sweeping that would delete build
			// output this application does not own.
			log.warn("could not cache baseline jar at {}: {}", cached, e.getMessage());
			return Optional.of(jar);
		}
	}

	/**
	 * Keeps the most recent baselines per repository. Boot jars run to tens of megabytes
	 * and the default branch moves, so without this the workspace grows without bound.
	 */
	private void prune(Path dir) {
		int keep = Math.max(1, scan.baseline().keep());
		try (var s = Files.list(dir)) {
			List<Path> jars = s.filter(Files::isRegularFile)
				.filter(p -> p.getFileName().toString().endsWith(".jar"))
				.sorted(Comparator.comparingLong(BaselineJars::modifiedAt).reversed())
				.toList();
			for (Path old : jars.subList(Math.min(keep, jars.size()), jars.size())) {
				Files.deleteIfExists(old);
			}
		}
		catch (IOException e) {
			log.debug("could not prune baselines in {}: {}", dir, e.getMessage());
		}
	}

	private Path cachePath(String slug, String sha) {
		return props.baselinesDir().resolve(slug.replace('/', '_')).resolve(sha + ".jar");
	}

	private static long modifiedAt(Path p) {
		try {
			return Files.getLastModifiedTime(p).toMillis();
		}
		catch (IOException e) {
			return 0L;
		}
	}

}

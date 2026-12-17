package dev.dashaun.advisor.verifyloop.cf;

import dev.dashaun.advisor.verifyloop.config.VerifyProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Deletes verification spaces whose pull request is no longer open.
 *
 * <p>
 * Teardown at the end of a verification handles the ordinary case, but not the two that
 * actually fill an org up: a pass that crashed or was interrupted before it could tear
 * down, and a pull request that was merged or closed while its space was still standing.
 * Without a sweep, those accumulate until the org runs out of quota - which surfaces as
 * an unrelated repository failing to push, days later.
 *
 * <p>
 * Matching is deliberately narrow. Only spaces named
 * {@code <this repository>-<branch prefix>-...} are considered, so a space someone
 * created by hand is never touched, and {@code spring-petclinic} never reaps
 * {@code spring-petclinic-1}'s spaces.
 */
@Component
public class SpaceReaper {

	private static final Logger log = LoggerFactory.getLogger(SpaceReaper.class);

	private final CfClient cf;

	private final CfProperties cfProps;

	private final VerifyProperties props;

	public SpaceReaper(CfClient cf, CfProperties cfProps, VerifyProperties props) {
		this.cf = cf;
		this.cfProps = cfProps;
		this.props = props;
	}

	/**
	 * @param live the spaces that belong to pull requests still open right now
	 * @return the spaces that were deleted
	 */
	public List<String> reap(Map<String, String> env, String org, String slug, Set<String> live, boolean dryRun) {
		if (!cfProps.reapOrphans()) {
			return List.of();
		}
		List<String> prefixes = spacePrefixes(slug);
		List<String> deleted = new ArrayList<>();
		for (String space : cf.listSpaces(env, org)) {
			if (live.contains(space))
				continue;
			if (prefixes.stream().noneMatch(space::startsWith))
				continue;
			if (dryRun) {
				log.info("[dry-run] would delete orphan space {}/{}", org, space);
				continue;
			}
			cf.deleteSpace(env, org, space);
			deleted.add(space);
		}
		return deleted;
	}

	/**
	 * {@code spring-petclinic} + {@code advisorbot/upgrade-} becomes
	 * {@code spring-petclinic-upgrade-}. Including the branch keyword is what stops the
	 * prefix from also matching a differently-named repository's spaces.
	 */
	List<String> spacePrefixes(String slug) {
		String repo = slug.substring(slug.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-");
		List<String> out = new ArrayList<>();
		for (String branchPrefix : props.branchPrefixes()) {
			String keyword = branchPrefix.substring(branchPrefix.lastIndexOf('/') + 1);
			out.add(repo + "-" + keyword.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-"));
		}
		return out;
	}

}

package dev.dashaun.advisor.verifyloop.pipeline;

import dev.dashaun.advisor.verifyloop.config.VerifyProperties;
import dev.dashaun.advisor.verifyloop.forge.ForgeClient;
import dev.dashaun.advisor.verifyloop.forge.Target;
import dev.dashaun.advisor.verifyloop.forge.model.RepoSummary;
import dev.dashaun.advisor.verifyloop.ui.Activity;
import dev.dashaun.advisor.verifyloop.ui.ActivityReporter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Lists every repository in one namespace: a GitHub organization or a GitLab group,
 * which is also the Cloud Foundry org its test spaces deploy into. The dispatching to
 * workers belongs to {@link Pipeline}; this class only decides which repositories are in
 * scope.
 */
@Component
public class NamespaceProcessor {

	private static final Logger log = LoggerFactory.getLogger(NamespaceProcessor.class);

	private final VerifyProperties props;

	private final ActivityReporter reporter;

	public NamespaceProcessor(VerifyProperties props, ActivityReporter reporter) {
		this.props = props;
		this.reporter = reporter;
	}

	/**
	 * The repositories of {@code target} this pass should process.
	 * @param repoFilter when non-empty, only repositories whose full slug or bare name
	 * appears here are processed. Everything else is passed over in silence.
	 */
	public List<RepoSummary> repos(ForgeClient forge, Target target, Set<String> repoFilter) {
		List<RepoSummary> repos;
		try {
			repos = forge.listRepos(target.namespace());
		}
		catch (Exception e) {
			log.warn("could not list repositories for {}", target, e);
			reporter.fail(target.namespace(), Activity.LIST_REPOS);
			return List.of();
		}
		List<RepoSummary> inScope = new ArrayList<>();
		for (RepoSummary repo : repos) {
			if (!matches(repoFilter, repo.nameWithOwner()))
				continue;
			if (props.skipArchived() && repo.isArchived())
				continue;
			if (props.skipForks() && repo.isFork())
				continue;
			if (props.skipPrivate() && repo.isPrivate())
				continue;
			inScope.add(repo);
		}
		return inScope;
	}

	/**
	 * Accepts either the full {@code namespace/name} slug or just the repository name.
	 */
	static boolean matches(Set<String> filter, String slug) {
		if (filter == null || filter.isEmpty())
			return true;
		String bare = slug.substring(slug.lastIndexOf('/') + 1);
		for (String wanted : filter) {
			if (wanted.equalsIgnoreCase(slug) || wanted.equalsIgnoreCase(bare))
				return true;
		}
		return false;
	}

}

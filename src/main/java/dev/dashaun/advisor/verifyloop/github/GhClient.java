package dev.dashaun.advisor.verifyloop.github;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import dev.dashaun.advisor.verifyloop.config.VerifyProperties;
import dev.dashaun.advisor.verifyloop.forge.CheckState;
import dev.dashaun.advisor.verifyloop.forge.Forge;
import dev.dashaun.advisor.verifyloop.forge.ForgeClient;
import dev.dashaun.advisor.verifyloop.forge.model.PrSummary;
import dev.dashaun.advisor.verifyloop.forge.model.RepoSummary;
import dev.dashaun.advisor.verifyloop.process.CommandResult;
import dev.dashaun.advisor.verifyloop.process.CommandRunner;
import dev.dashaun.advisor.verifyloop.process.Retry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;

import java.time.Duration;
import java.util.List;

@Component
public class GhClient implements ForgeClient {

	private static final Logger log = LoggerFactory.getLogger(GhClient.class);

	private final CommandRunner runner;

	private final VerifyProperties props;

	private final ObjectMapper mapper = JsonMapper.builder().build();

	public GhClient(CommandRunner runner, VerifyProperties props) {
		this.runner = runner;
		this.props = props;
	}

	@Override
	public Forge forge() {
		return Forge.GITHUB;
	}

	@Override
	public String cloneUrl(String slug) {
		return "https://" + host() + "/" + slug + ".git";
	}

	@Override
	public String host() {
		return props.githubHost();
	}

	@Override
	public String cliBinary() {
		return props.ghBinary();
	}

	@Override
	public boolean authStatus() {
		return runner.run(null, timeout(), props.ghBinary(), "auth", "status").ok();
	}

	@Override
	public List<RepoSummary> listRepos(String org) {
		CommandResult r = runner.runOrThrow(null, timeout(), props.ghBinary(), "repo", "list", org, "--limit", "1000",
				"--json", "name,nameWithOwner,defaultBranchRef,isArchived,isFork,isPrivate");
		List<RawRepo> raw = readJson(r.stdout(), new TypeReference<>() {
		});
		return raw.stream()
			.map(rr -> new RepoSummary(rr.name(), rr.nameWithOwner(),
					rr.defaultBranchRef() == null ? props.defaultBranchFallback() : rr.defaultBranchRef().name(),
					rr.isArchived(), rr.isFork(), rr.isPrivate()))
			.toList();
	}

	@Override
	public String getDefaultBranch(String slug) {
		CommandResult r = runner.run(null, timeout(), props.ghBinary(), "repo", "view", slug, "--json",
				"defaultBranchRef", "-q", ".defaultBranchRef.name");
		if (!r.ok() || r.stdout().isBlank())
			return props.defaultBranchFallback();
		return r.stdout().trim();
	}

	@Override
	public void setDefaultBranch(String slug, String branch, boolean dryRun) {
		if (dryRun) {
			log.info("[dry-run] gh repo edit {} --default-branch {}", slug, branch);
			return;
		}
		Retry.withBackoff(3, Duration.ofSeconds(5), () -> {
			runner.runOrThrow(null, timeout(), props.ghBinary(), "repo", "edit", slug, "--default-branch", branch);
			return null;
		}, "gh repo edit --default-branch on " + slug, log);
	}

	/**
	 * {@code headRefOid} is requested alongside the branch name because the branch is
	 * what gets checked out and the commit is what gets remembered and reported on.
	 */
	@Override
	public List<PrSummary> listOpenPrsByPrefix(String slug, String titlePrefix) {
		CommandResult r = runner.run(null, timeout(), props.ghBinary(), "pr", "list", "--repo", slug, "--state", "open",
				"--limit", "200", "--json", "number,title,url,headRefName,headRefOid,baseRefName,createdAt,state");
		if (!r.ok()) {
			log.warn("gh pr list failed for {}: {}", slug, r.shortStderr());
			return List.of();
		}
		List<RawPr> all = readJson(r.stdout(), new TypeReference<>() {
		});
		return all.stream()
			.filter(p -> p.title() != null && p.title().startsWith(titlePrefix))
			.map(p -> new PrSummary(p.number(), p.title(), p.url(), p.headRefName(), p.headRefOid(), p.baseRefName(),
					p.createdAt(), p.state()))
			.toList();
	}

	@Override
	public void comment(String slug, int number, String body, boolean dryRun) {
		if (dryRun) {
			log.info("[dry-run] gh pr comment {}#{}:\n{}", slug, number, body);
			return;
		}
		Retry.withBackoff(3, Duration.ofSeconds(5), () -> {
			runner.runOrThrow(null, timeout(), props.ghBinary(), "pr", "comment", String.valueOf(number), "--repo",
					slug, "--body", body);
			return null;
		}, "gh pr comment on " + slug + "#" + number, log);
	}

	@Override
	public String createPr(String slug, String base, String head, String title, String body, boolean dryRun) {
		if (dryRun) {
			log.info("[dry-run] gh pr create on {} title={}", slug, title);
			return "dry-run://pr/" + slug;
		}
		return Retry.withBackoff(3, Duration.ofSeconds(5), () -> {
			CommandResult r = runner.runOrThrow(null, timeout(), props.ghBinary(), "pr", "create", "--repo", slug,
					"--base", base, "--head", head, "--title", title, "--body", body);
			return r.stdout().trim();
		}, "gh pr create on " + slug, log);
	}

	@Override
	public void closePr(String slug, int number, boolean dryRun) {
		if (dryRun) {
			log.info("[dry-run] gh pr close {}#{}", slug, number);
			return;
		}
		runner.runOrThrow(null, timeout(), props.ghBinary(), "pr", "close", String.valueOf(number), "--repo", slug,
				"--comment", "Superseded by a newer AdvisorBot run.");
	}

	/**
	 * Best effort: the branch may already be gone, which is not worth failing the repo
	 * over.
	 */
	@Override
	public void deleteBranch(String slug, String branch, boolean dryRun) {
		if (dryRun) {
			log.info("[dry-run] delete branch {} on {}", branch, slug);
			return;
		}
		runner.run(null, timeout(), props.ghBinary(), "api", "-X", "DELETE",
				"repos/" + slug + "/git/refs/heads/" + branch);
	}

	/**
	 * Squash-merge: the audit trail is the pull request itself (the diff, the verdict
	 * comment, the CVE table), and a single squash commit keeps the default branch's
	 * history one-commit-per-upgrade.
	 */
	@Override
	public boolean mergePr(String slug, int number, boolean dryRun) {
		if (dryRun) {
			log.info("[dry-run] gh pr merge {}#{} (squash)", slug, number);
			return true;
		}
		CommandResult r = runner.run(null, timeout(), props.ghBinary(), "pr", "merge", String.valueOf(number),
				"--repo", slug, "--squash");
		if (r.ok()) {
			return true;
		}
		log.warn("gh pr merge {}#{} failed: {}", slug, number, r.shortStderr());
		return false;
	}

	/**
	 * The Statuses API rather than the Checks API: a check run has to be created by a
	 * GitHub App, whereas a status can be posted by any token that can write to the
	 * repository, which is what {@code gh auth login} already provides.
	 */
	@Override
	public void setStatus(String slug, String sha, CheckState state, String description, String targetUrl,
			boolean dryRun) {
		if (sha == null || sha.isBlank()) {
			log.warn("no head sha for {}#, skipping status", slug);
			return;
		}
		if (dryRun) {
			log.info("[dry-run] status {} on {}@{}: {}", state, slug, sha, description);
			return;
		}
		List<String> argv = new java.util.ArrayList<>(List.of(props.ghBinary(), "api", "-X", "POST",
				"repos/" + slug + "/statuses/" + sha, "-f", "state=" + githubState(state), "-f",
				"context=" + props.report().statusContext(), "-f", "description=" + clip(description)));
		if (targetUrl != null && !targetUrl.isBlank()) {
			argv.add("-f");
			argv.add("target_url=" + targetUrl);
		}
		CommandResult r = runner.run(null, timeout(), argv);
		if (!r.ok()) {
			// A missing statuses scope must not turn a green verification red.
			log.warn("could not set status on {}@{}: {}", slug, sha, r.shortStderr());
		}
	}

	private static String githubState(CheckState state) {
		return switch (state) {
			case PENDING -> "pending";
			case SUCCESS -> "success";
			case FAILURE -> "failure";
		};
	}

	/** GitHub rejects a status description longer than 140 characters. */
	private static String clip(String s) {
		if (s == null)
			return "";
		return s.length() <= 140 ? s : s.substring(0, 139) + "…";
	}

	private <T> T readJson(String json, TypeReference<T> ref) {
		try {
			return mapper.readValue(json, ref);
		}
		catch (JacksonException e) {
			throw new IllegalStateException("Failed to parse gh JSON: " + e.getMessage(), e);
		}
	}

	private Duration timeout() {
		return props.process().timeoutPerCommand();
	}

	private record RawRepo(String name, String nameWithOwner, DefaultBranchRef defaultBranchRef, boolean isArchived,
			boolean isFork, boolean isPrivate) {
		record DefaultBranchRef(String name) {
		}
	}

	private record RawPr(int number, String title, String url, String headRefName, String headRefOid,
			String baseRefName, java.time.Instant createdAt, String state) {
	}

}

package dev.dashaun.advisor.verifyloop.pipeline;

import dev.dashaun.advisor.verifyloop.cf.CfClient;
import dev.dashaun.advisor.verifyloop.cf.CfProperties;
import dev.dashaun.advisor.verifyloop.config.LoopProperties;
import dev.dashaun.advisor.verifyloop.config.VerifyProperties;
import dev.dashaun.advisor.verifyloop.forge.Forge;
import dev.dashaun.advisor.verifyloop.forge.ForgeClient;
import dev.dashaun.advisor.verifyloop.forge.Target;
import dev.dashaun.advisor.verifyloop.forge.model.RepoSummary;
import dev.dashaun.advisor.verifyloop.lock.LockService;
import dev.dashaun.advisor.verifyloop.mapping.MappingStore;
import dev.dashaun.advisor.verifyloop.scan.CveScanner;
import dev.dashaun.advisor.verifyloop.telemetry.AdvisorTelemetry;
import dev.dashaun.advisor.verifyloop.ui.ActivityReporter;
import dev.dashaun.advisor.verifyloop.ui.Status;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * One pass over every configured namespace, on every forge, then stop.
 *
 * <p>
 * Repositories run in a small thread pool: a single repository's cycle is minutes (mvn,
 * cf staging, smoke), and the fleet is eight of them. The pool is deliberately modest -
 * {@code loop.parallelism} - because the Maven builds are CPU-bound locally and the CF
 * foundation's staging capacity is the hard ceiling; this fleet's foundation has OOM'd
 * and refused staging pods when too many ran at once.
 */
@Service
public class Pipeline {

	private static final Logger log = LoggerFactory.getLogger(Pipeline.class);

	private final NamespaceProcessor namespaceProcessor;

	private final RepoProcessor repoProcessor;

	private final LockService lockService;

	private final MappingStore mappings;

	private final CveScanner cves;

	private final StageCoordinator stages;

	private final CfClient cf;

	private final CfProperties cfProps;

	private final VerifyProperties props;

	private final LoopProperties loop;

	private final ActivityReporter reporter;

	private final AdvisorTelemetry telemetry;

	private final Clock clock;

	private final Map<Forge, ForgeClient> clients = new EnumMap<>(Forge.class);

	public Pipeline(NamespaceProcessor namespaceProcessor, RepoProcessor repoProcessor, LockService lockService,
			MappingStore mappings, CveScanner cves, StageCoordinator stages, CfClient cf, CfProperties cfProps,
			VerifyProperties props, LoopProperties loop, ActivityReporter reporter, AdvisorTelemetry telemetry,
			Clock clock, List<ForgeClient> forgeClients) {
		this.namespaceProcessor = namespaceProcessor;
		this.repoProcessor = repoProcessor;
		this.lockService = lockService;
		this.mappings = mappings;
		this.cves = cves;
		this.stages = stages;
		this.cf = cf;
		this.cfProps = cfProps;
		this.props = props;
		this.loop = loop;
		this.reporter = reporter;
		this.telemetry = telemetry;
		this.clock = clock;
		for (ForgeClient c : forgeClients)
			clients.put(c.forge(), c);
	}

	/**
	 * @param repoFilter when non-empty, restricts the pass to these repositories
	 * @return process exit code: 0 clean, 1 completed with failures, 2 could not start.
	 */
	public int run(List<Target> targets, boolean dryRun, Set<String> repoFilter) {
		List<Target> effective = (targets == null || targets.isEmpty()) ? configuredTargets() : targets;
		if (effective.isEmpty()) {
			System.err.println("Nothing to do. Set verify.orgs or verify.gitlab.groups, "
					+ "or pass --orgs=foo,bar / --groups=x,y");
			return 2;
		}
		// Only demand authentication for the forges this pass actually touches.
		for (Forge forge : forgesOf(effective)) {
			ForgeClient client = clients.get(forge);
			if (client == null) {
				System.err.println("No client available for " + forge);
				return 2;
			}
			if (!client.authStatus()) {
				System.err.println("`" + client.cliBinary() + "` is unavailable or not authenticated for "
						+ client.host() + ". Install it and run `" + client.cliBinary() + " auth login`.");
				return 2;
			}
		}
		// A dry run builds but never deploys, so it does not need a foundation. Demanding
		// one would make the cheap half of this application unusable without the
		// expensive half.
		if (!dryRun && cfProps.enabled()) {
			CfClient.AuthCheck check = cf.checkAuth();
			if (!check.ok()) {
				System.err.println(check.detail());
				return 2;
			}
		}
		if (!lockService.tryAcquire()) {
			System.err.println("Another advisor-verify-loop run holds the lock: " + lockService.currentHolder());
			return 2;
		}
		try {
			mappings.seedBundled();
			cves.warmUp();
			// Gather the work first, so the pool's threads only process.
			record Item(ForgeClient forge, String slug, String defaultBranch) {
			}
			List<Item> items = new ArrayList<>();
			Set<String> scheduled = new HashSet<>();
			for (Target target : effective) {
				ForgeClient client = clients.get(target.forge());
				for (RepoSummary repo : namespaceProcessor.repos(client, target, repoFilter)) {
					String key = client.forge() + "/" + client.host() + "/" + repo.nameWithOwner();
					if (scheduled.add(key)) {
						items.add(new Item(client, repo.nameWithOwner(), repo.defaultBranch()));
					}
				}
			}
			if (items.isEmpty()) {
				return reporter.count(Status.FAIL) > 0 ? 1 : 0;
			}
			// Resolve the base branch once per pass so a run crossing midnight never
			// splits repositories across two dates.
			String configuredBaseBranch = loop.resolveBaseBranch(clock).orElse(null);
			// Every repository enters the pipeline together; StageCoordinator caps local
			// CPU work (Advisor/Maven) and remote CF deploys independently so they overlap.
			ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
			try {
				List<Future<?>> futures = new ArrayList<>();
				for (Item item : items) {
					futures.add(pool.submit(telemetry.propagate(() -> {
						try {
							telemetry.observe("advisor.loop.repository", "forge",
									item.forge().forge().name().toLowerCase(Locale.ROOT), () -> {
										repoProcessor.process(item.forge(), item.slug(), item.defaultBranch(),
												configuredBaseBranch, dryRun);
										return "completed";
									}, outcome -> outcome);
						}
						catch (Exception e) {
							// One broken repository must never end the pass.
							log.warn("unhandled failure on {}", item.slug(), e);
							reporter.fail(item.slug(), "unhandled");
						}
						return null;
					})::get));
				}
				for (Future<?> f : futures) {
					f.get();
				}
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return 2;
			}
			catch (java.util.concurrent.ExecutionException e) {
				log.warn("a worker failed", e);
			}
			finally {
				pool.shutdown();
				stages.awaitBackgroundTasks();
			}
		}
		finally {
			lockService.release();
			reporter.summary();
		}
		return reporter.count(Status.FAIL) > 0 ? 1 : 0;
	}

	public List<Target> configuredTargets() {
		List<Target> targets = new ArrayList<>();
		addAll(targets, Forge.GITHUB, props.orgs());
		addAll(targets, Forge.GITLAB, props.gitlab() == null ? null : props.gitlab().groups());
		return targets;
	}

	private static void addAll(List<Target> targets, Forge forge, List<String> namespaces) {
		if (namespaces == null)
			return;
		for (String n : namespaces) {
			if (n != null && !n.isBlank())
				targets.add(new Target(forge, n));
		}
	}

	private static Set<Forge> forgesOf(List<Target> targets) {
		Set<Forge> forges = new LinkedHashSet<>();
		for (Target t : targets)
			forges.add(t.forge());
		return forges;
	}

}

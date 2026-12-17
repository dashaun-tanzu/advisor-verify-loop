package dev.dashaun.advisor.verifyloop;

import dev.dashaun.advisor.verifyloop.config.ProdProperties;
import dev.dashaun.advisor.verifyloop.config.VerifyProperties;
import dev.dashaun.advisor.verifyloop.forge.Forge;
import dev.dashaun.advisor.verifyloop.forge.Target;
import dev.dashaun.advisor.verifyloop.pipeline.Pipeline;
import dev.dashaun.advisor.verifyloop.telemetry.AdvisorTelemetry;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * One application that does the whole bot cycle: opens {@code [AdvisorBot]} upgrade +
 * patch pull requests with Spring Application Advisor, verifies each one (build,
 * CVE delta, Cloud Foundry deploy, smoke test), reports the verdict on the same pull
 * request, merges the green ones, and deploys them to the production fleet.
 *
 * <p>
 * The upgrade is applied squashed: every step of the plan in one {@code advisor
 * upgrade-plan apply --squash-all}, immediately followed by {@code advisor patch
 * apply}, one branch, one pull request, one verdict, one merge, one deploy.
 *
 * <pre>
 *   java -jar advisor-verify-loop.jar                     # namespaces from application.yml
 *   java -jar advisor-verify-loop.jar --orgs=foo,bar      # GitHub organizations
 *   java -jar advisor-verify-loop.jar --groups=x,y        # GitLab groups
 *   java -jar advisor-verify-loop.jar --repos=one,two     # restrict to named repositories
 *   java -jar advisor-verify-loop.jar --dry-run           # advisor + build, nothing else
 *   java -jar advisor-verify-loop.jar --loop.merge=false  # verify and report, but never merge
 *   java -jar advisor-verify-loop.jar --prod.enabled=true # also deploy merged PRs to prod.org / prod.space
 *   java -jar advisor-verify-loop.jar --staleness=1h      # recreate bot PRs older than 1h
 *   java -jar advisor-verify-loop.jar --base-branch=demo/custom # override target base branch (or 'default')
 * </pre>
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class AdvisorVerifyLoopApplication {

	public static void main(String[] args) {
		applyStalenessAlias(args);
		applyBaseBranchAlias(args);
		SpringApplication app = new SpringApplication(AdvisorVerifyLoopApplication.class);
		app.setBannerMode(Banner.Mode.OFF);
		app.setLogStartupInfo(false);
		ConfigurableApplicationContext ctx = app.run(args);
		System.exit(SpringApplication.exit(ctx, ctx.getBean(ExitCodeHolder.class)));
	}

	/**
	 * Accepts {@code --staleness=1h} as a friendlier alias for {@code
	 * --advisor.staleness=PT1H}. Both the plain and ISO-8601 forms are understood, so
	 * {@code 30m}, {@code 24h} and {@code PT24H} all work. Setting it as a system
	 * property lets the normal configuration binding apply it, which keeps {@code
	 * --advisor.staleness} working unchanged and leaves the 24 hour default in
	 * application.yml as the single source of truth.
	 */
	static void applyStalenessAlias(String[] args) {
		for (String arg : args) {
			if (!arg.startsWith("--staleness=")) {
				continue;
			}
			String value = arg.substring("--staleness=".length()).trim();
			if (value.isEmpty()) {
				continue;
			}
			try {
				Duration parsed = DurationStyle.detectAndParse(value);
				System.setProperty("advisor.staleness", parsed.toString());
			}
			catch (IllegalArgumentException e) {
				System.err.println("Ignoring unparseable --staleness=" + value
						+ " (expected e.g. 24h, 30m or PT24H); using the configured default.");
			}
		}
	}

	/**
	 * Accepts {@code --base-branch=<name>} as a friendlier alias for
	 * {@code --loop.base-branch=<name>}. Pass {@code default} or an empty value to target
	 * each repository's own default branch instead of the configured demo branch.
	 */
	static void applyBaseBranchAlias(String[] args) {
		for (String arg : args) {
			if (!arg.startsWith("--base-branch=")) {
				continue;
			}
			String value = arg.substring("--base-branch=".length()).trim();
			System.setProperty("loop.base-branch", value);
		}
	}

	@Bean
	ApplicationRunner singlePass(Pipeline pipeline, VerifyProperties props, ProdProperties prod,
			ExitCodeHolder exitCode, AdvisorTelemetry telemetry) {
		return args -> {
			// Either flag alone overrides configuration; together they crawl both forges.
			List<Target> targets = new ArrayList<>();
			targets.addAll(parse(args, "orgs", Forge.GITHUB));
			targets.addAll(parse(args, "groups", Forge.GITLAB));
			boolean dryRun = args.containsOption("dry-run") || props.dryRun();
			Set<String> repoFilter = args.containsOption("repos")
					? Arrays.stream(args.getOptionValues("repos").get(0).split(","))
						.map(String::trim)
						.filter(v -> !v.isEmpty())
						.collect(Collectors.toCollection(LinkedHashSet::new))
					: Set.of();
			String prodProblem = prodConfigurationProblem(prod, dryRun);
			if (prodProblem != null) {
				System.err.println(prodProblem);
				exitCode.set(2);
				return;
			}
			try {
				exitCode.set(telemetry.observe("advisor.loop.pass", "mode", dryRun ? "dry_run" : "live",
						() -> pipeline.run(targets, dryRun, repoFilter), code -> switch (code) {
							case 0 -> "success";
							case 1 -> "completed_with_failures";
							default -> "could_not_start";
						}));
			}
			catch (Exception e) {
				// There is no console appender, so an escaping exception would exit
				// silently. Print the stack, not just the message: a null Path three
				// frames deep is unguessable from a one-liner.
				e.printStackTrace();
				System.err.println("advisor-verify-loop failed to complete: " + e);
				exitCode.set(2);
			}
		};
	}

	/**
	 * A production deploy with no target would fail on every merged pull request, after the
	 * merge. Refusing to start is cheaper.
	 *
	 * @return a message for stderr, or {@code null} when the configuration is usable
	 */
	static String prodConfigurationProblem(ProdProperties prod, boolean dryRun) {
		if (dryRun || prod == null || !prod.enabled()) {
			return null;
		}
		if (prod.org() == null || prod.org().isBlank() || prod.space() == null || prod.space().isBlank()) {
			return "prod.enabled=true needs prod.org and prod.space (for example "
					+ "--prod.org=my-org --prod.space=prod), or pass --prod.enabled=false.";
		}
		return null;
	}

	private static List<Target> parse(ApplicationArguments args, String option, Forge forge) {
		if (!args.containsOption(option) || args.getOptionValues(option).isEmpty()) {
			return List.of();
		}
		return Arrays.stream(args.getOptionValues(option).get(0).split(","))
			.map(String::trim)
			.filter(s -> !s.isEmpty())
			.map(n -> new Target(forge, n))
			.toList();
	}

}

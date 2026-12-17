package dev.dashaun.advisor.verifyloop.advisor;

import dev.dashaun.advisor.verifyloop.config.AdvisorProperties;
import dev.dashaun.advisor.verifyloop.process.CommandResult;
import dev.dashaun.advisor.verifyloop.process.CommandRunner;
import dev.dashaun.advisor.verifyloop.telemetry.AdvisorTelemetry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Typed wrapper over the {@code advisor} CLI (1.7.3).
 *
 * <p>
 * The authoritative signal after any invocation is the content of
 * {@code .advisor/errors/}, not the exit code: advisor can exit non-zero with no error
 * files, and can write error files while exiting zero. Upgrade and patch commands also
 * write JSON reports that describe their outcomes.
 */
@Component
public class AdvisorClient {

	private static final Logger log = LoggerFactory.getLogger(AdvisorClient.class);

	// Console fallback for runs without a report. Advisor also prints
	// "Existing build-configuration is already up-to-date" before valid plans.
	private static final String NO_UPGRADE_MARKER = "no upgrade plans available";

	private static final String NO_UPGRADE_MARKER_SINGULAR = "no upgrade plan available";

	private static final List<String> BUILD_CONFIG_GENERATED_MARKERS = List.of(
			"the build-configuration has been generated", "build configuration file does not exist! generating it",
			"re-generating build configuration file");

	private static final String BUILD_CONFIG_REUSED_MARKER = "existing build-configuration is already up-to-date";

	private static final int MISSING_MAPPINGS_EXIT = 10;

	private static final int BLOCKED_UPGRADES_EXIT = 50;

	private static final int EXCLUDED_ARTIFACTS_EXIT = 60;

	private static final List<String> REPORT_DIRECTORIES = List.of("target/.advisor", "build/.advisor");

	private static final Pattern MAPPING_COORDINATE = Pattern.compile("[A-Za-z0-9._-]+:[A-Za-z0-9._-]+");

	private static final Pattern STEP_LINE = Pattern.compile("-\\s*Step\\s+(\\d+):");

	private final JsonMapper mapper = new JsonMapper();

	private final CommandRunner runner;

	private final AdvisorProperties props;

	private final AdvisorEnv env;

	private final AdvisorTelemetry telemetry;

	private String version;

	public AdvisorClient(CommandRunner runner, AdvisorProperties props, AdvisorEnv env, AdvisorTelemetry telemetry) {
		this.runner = runner;
		this.props = props;
		this.env = env;
		this.telemetry = telemetry;
	}

	public AdvisorRunResult buildConfigGet(Path repoDir) {
		return exec(repoDir, ResultType.DEFAULT, "build-config", "get");
	}

	public synchronized String version() {
		if (version == null) {
			try {
				CommandResult result = runner.run(null, timeout(), List.of(props.advisorBinary(), "--version"));
				version = result.ok() ? result.stdout().trim() : "";
			}
			catch (RuntimeException e) {
				log.debug("Advisor version unavailable for the no-op cache", e);
				version = "";
			}
		}
		return version;
	}

	public AdvisorRunResult upgradePlanGet(Path repoDir) {
		return exec(repoDir, ResultType.PLAN_GET, "upgrade-plan", "get");
	}

	/**
	 * Applies the first step of the upgrade plan. Advisor 1.7.3 applies step one by
	 * default; the {@code --step} flag of earlier releases no longer exists.
	 */
	public AdvisorRunResult upgradePlanApply(Path repoDir) {
		return exec(repoDir, ResultType.PLAN_APPLY, "upgrade-plan", "apply");
	}

	/**
	 * Applies the whole plan in one pass: {@code upgrade-plan apply --squash-all}.
	 */
	public AdvisorRunResult upgradePlanApplySquashAll(Path repoDir) {
		return exec(repoDir, ResultType.PLAN_APPLY, "upgrade-plan", "apply", "--squash-all");
	}

	/**
	 * How many steps a plan has: prefers the structured count from
	 * {@code upgrade-plan.json}, falling back to the {@code - Step N:} console output.
	 */
	public static int stepCount(AdvisorRunResult plan) {
		if (plan == null) {
			return 0;
		}
		if (plan.reportedSteps() > 0) {
			return plan.reportedSteps();
		}
		return plan.command() == null ? 0 : stepCount(plan.command().stdout());
	}

	/**
	 * How many steps a plan has, read from the {@code - Step N:} lines {@code
	 * upgrade-plan get} prints. The maximum, not the count of lines: a plan that wraps
	 * could otherwise be undercounted, and over-applying is harmless - advisor clamps to
	 * what exists.
	 */
	public static int stepCount(String planOutput) {
		if (planOutput == null) {
			return 0;
		}
		int max = 0;
		Matcher m = STEP_LINE.matcher(planOutput);
		while (m.find()) {
			try {
				max = Math.max(max, Integer.parseInt(m.group(1)));
			}
			catch (NumberFormatException ignored) {
			}
		}
		return max;
	}

	/** Applies the latest patch-level upgrades to all dependencies in a single pass. */
	public AdvisorRunResult patchApply(Path repoDir) {
		return exec(repoDir, ResultType.PATCH_APPLY, "patch", "apply");
	}

	/**
	 * Generates a mapping for {@code coordinate}. Advisor writes the result into
	 * {@code <workDir>/.advisor/mappings/}; the caller is responsible for moving it into
	 * the store.
	 */
	public CommandResult mappingCreate(Path workDir, String coordinate) {
		return telemetry.observe("advisor.loop.command", "command", "mapping_create",
				() -> runner.run(workDir, timeout(), env.mappingEnv(),
						List.of(props.advisorBinary(), "mapping", "create", "-c", coordinate)),
				result -> result.ok() ? "ok" : "errored");
	}

	private AdvisorRunResult exec(Path repoDir, ResultType type, String... args) {
		String command = commandName(args);
		return telemetry.observe("advisor.loop.command", "command", command, () -> runAndClassify(repoDir, type, args),
				result -> result.outcome().name().toLowerCase(Locale.ROOT));
	}

	private static String commandName(String... args) {
		List<String> parts = new ArrayList<>();
		for (String arg : args) {
			if (!arg.startsWith("-")) {
				parts.add(arg.replace('-', '_'));
			}
		}
		return String.join("_", parts);
	}

	private AdvisorRunResult runAndClassify(Path repoDir, ResultType type, String... args) {
		clearErrorsDir(repoDir);
		// Each response must belong to this invocation, including mapping retries and
		// apply, which writes to the same file as get.
		try {
			for (Path report : reportPaths(repoDir, type)) {
				Files.deleteIfExists(report);
			}
		}
		catch (IOException e) {
			log.warn("Could not clear previous Advisor report in {}", repoDir, e);
			return new AdvisorRunResult(AdvisorOutcome.ERRORED, null,
					List.of("Could not clear previous Advisor report: " + e.getMessage()));
		}
		List<String> argv = new ArrayList<>();
		argv.add(props.advisorBinary());
		argv.addAll(List.of(args));
		Optional<String> beforeBuildConfig = BuildConfigArtifacts.fingerprint(repoDir);
		CommandResult r = runner.run(repoDir, timeout(), env.mappingEnv(), argv);
		Optional<String> afterBuildConfig = BuildConfigArtifacts.fingerprint(repoDir);
		return classify(repoDir, r, type)
			.withBuildConfigStatus(detectBuildConfigStatus(r, beforeBuildConfig, afterBuildConfig));
	}

	AdvisorRunResult classify(Path repoDir, CommandResult r, ResultType type) {
		return classifyOutcome(repoDir, r, type)
			.withBuildConfigStatus(detectBuildConfigStatus(r, Optional.empty(), Optional.empty()));
	}

	private AdvisorRunResult classifyOutcome(Path repoDir, CommandResult r, ResultType type) {
		List<String> errors = readErrorContents(repoDir);
		if (!errors.isEmpty()) {
			return new AdvisorRunResult(AdvisorOutcome.ERRORED, r, errors);
		}
		for (Path report : reportPaths(repoDir, type)) {
			if (Files.exists(report)) {
				return classifyReport(report, r, type);
			}
		}
		if (!r.ok() && !completedWithWarnings(r, type)) {
			if ((type == ResultType.PLAN_GET || type == ResultType.PLAN_APPLY)
					&& (r.exitCode() == BLOCKED_UPGRADES_EXIT || r.exitCode() == EXCLUDED_ARTIFACTS_EXIT)) {
				return new AdvisorRunResult(AdvisorOutcome.BLOCKED, r, List.of());
			}
			// Nothing in .advisor/errors but the command failed: synthesize from the
			// output.
			String text = r.stderr() == null || r.stderr().isBlank() ? r.stdout() : r.stderr();
			return new AdvisorRunResult(AdvisorOutcome.ERRORED, r, List.of(text == null ? "" : text));
		}
		if ((type == ResultType.PLAN_GET || type == ResultType.PLAN_APPLY) && noUpgradeDetected(r)) {
			return new AdvisorRunResult(AdvisorOutcome.NO_UPGRADE_AVAILABLE, r, List.of());
		}
		return new AdvisorRunResult(AdvisorOutcome.OK, r, List.of());
	}

	private AdvisorRunResult classifyReport(Path report, CommandResult command, ResultType type) {
		try {
			JsonNode json = mapper.readTree(Files.readString(report));
			if (json == null || !json.isObject()) {
				return reportError(report, command, "expected a JSON object");
			}
			JsonNode metadata = json.path("executionMetadata");
			JsonNode changes = json.path(type == ResultType.PATCH_APPLY ? "patchUpgrades" : "steps");
			JsonNode excluded = json.path("excludedProjects");
			if ((!changes.isMissingNode() && !changes.isArray()) || !metadata.path("exitCode").isIntegralNumber()
					|| !metadata.path("status").isString()) {
				return reportError(report, command, "missing changes or execution metadata");
			}
			boolean planCommand = type == ResultType.PLAN_GET || type == ResultType.PLAN_APPLY;
			if (planCommand && !excluded.isMissingNode() && !excluded.isArray()) {
				return reportError(report, command, "expected excludedProjects to be an array");
			}
			Optional<List<String>> missingMappings = planCommand ? Optional.of(missingMappings(excluded))
					: Optional.empty();
			int steps = planCommand && changes.isArray() ? changes.size() : 0;
			int exit = command.exitCode();
			String status = metadata.path("status").asString();
			if (metadata.path("exitCode").asInt() != exit) {
				return reportError(report, command, "reported exit code does not match process exit " + exit);
			}
			boolean succeeded = exit == 0 && status.equals("SUCCEEDED");
			if (status.equals("BLOCKED")) {
				switch (exit) {
					case BLOCKED_UPGRADES_EXIT, EXCLUDED_ARTIFACTS_EXIT -> {
						log.info("Advisor blocked {} (exit {}): {}", report, exit, json.path("blockedUpgrades"));
						return new AdvisorRunResult(AdvisorOutcome.BLOCKED, command, List.of(), missingMappings, steps);
					}
					case MISSING_MAPPINGS_EXIT -> {
						log.info("Advisor reported missing mappings in {}: {}", report, json.path("excludedProjects"));
						AdvisorOutcome outcome = changes.isEmpty() ? AdvisorOutcome.BLOCKED : AdvisorOutcome.OK;
						return new AdvisorRunResult(outcome, command, List.of(), missingMappings, steps);
					}
				}
			}
			if (!succeeded) {
				return reportError(report, command, status + " (exit " + exit + ")");
			}
			AdvisorOutcome outcome = (planCommand || type == ResultType.PATCH_APPLY) && changes.isEmpty()
					? AdvisorOutcome.NO_UPGRADE_AVAILABLE : AdvisorOutcome.OK;
			return new AdvisorRunResult(outcome, command, List.of(), missingMappings, steps);
		}
		catch (IOException | JacksonException e) {
			return reportError(report, command, "could not read JSON: " + e.getMessage());
		}
	}

	private static List<String> missingMappings(JsonNode excludedProjects) {
		Set<String> coordinates = new LinkedHashSet<>();
		for (JsonNode excluded : excludedProjects) {
			JsonNode project = excluded.path("project");
			if (project.isString() && MAPPING_COORDINATE.matcher(project.asString()).matches()) {
				coordinates.add(project.asString());
			}
		}
		return List.copyOf(coordinates);
	}

	private static AdvisorRunResult reportError(Path report, CommandResult command, String detail) {
		log.warn("Advisor report {}: {}", report, detail);
		return new AdvisorRunResult(AdvisorOutcome.ERRORED, command, List.of(report + ": " + detail));
	}

	private static List<Path> reportPaths(Path repoDir, ResultType type) {
		if (type.reportName == null) {
			return List.of();
		}
		return REPORT_DIRECTORIES.stream().map(dir -> repoDir.resolve(dir).resolve(type.reportName)).toList();
	}

	private static boolean completedWithWarnings(CommandResult result, ResultType type) {
		// Advisor 1.7.3 can complete either upgrade command with exit 10 and warnings.
		String stdout = result.stdout();
		if (result.exitCode() != MISSING_MAPPINGS_EXIT || stdout == null) {
			return false;
		}
		return switch (type) {
			case PLAN_GET -> stdout.contains("Upgrade Plan for your Dependencies:") && stdout.contains("- Step 1:")
					&& stdout.contains("There are no upgrade mappings configured for these transitive dependencies:");
			case PLAN_APPLY -> stdout.contains("Successfully applied upgrade.") && stdout.contains("Warnings:");
			case DEFAULT, PATCH_APPLY -> false;
		};
	}

	enum ResultType {

		DEFAULT(null), PLAN_GET("upgrade-plan.json"), PLAN_APPLY("upgrade-plan.json"),
		PATCH_APPLY("patch-upgrade.json");

		private final String reportName;

		ResultType(String reportName) {
			this.reportName = reportName;
		}

	}

	private static boolean noUpgradeDetected(CommandResult r) {
		String output = r.combined().toLowerCase(Locale.ROOT);
		return output.contains(NO_UPGRADE_MARKER) || output.contains(NO_UPGRADE_MARKER_SINGULAR);
	}

	private static BuildConfigStatus detectBuildConfigStatus(CommandResult r, Optional<String> beforeBuildConfig,
			Optional<String> afterBuildConfig) {
		if (afterBuildConfig.isPresent() && !afterBuildConfig.equals(beforeBuildConfig)) {
			return BuildConfigStatus.GENERATED;
		}
		if (r != null) {
			String output = r.combined().toLowerCase(Locale.ROOT);
			for (String marker : BUILD_CONFIG_GENERATED_MARKERS) {
				if (output.contains(marker)) {
					return BuildConfigStatus.GENERATED;
				}
			}
			if (output.contains(BUILD_CONFIG_REUSED_MARKER)) {
				return BuildConfigStatus.REUSED;
			}
		}
		return BuildConfigStatus.NONE;
	}

	private static void clearErrorsDir(Path repoDir) {
		Path errorsDir = repoDir.resolve(".advisor/errors");
		if (!Files.isDirectory(errorsDir))
			return;
		try (var s = Files.list(errorsDir)) {
			s.forEach(p -> {
				try {
					Files.deleteIfExists(p);
				}
				catch (IOException ignored) {
					/* best effort */ }
			});
		}
		catch (IOException e) {
			log.warn("Could not clear {}: {}", errorsDir, e.getMessage());
		}
	}

	private static List<String> readErrorContents(Path repoDir) {
		Path errorsDir = repoDir.resolve(".advisor/errors");
		if (!Files.isDirectory(errorsDir))
			return List.of();
		List<String> out = new ArrayList<>();
		try (var s = Files.list(errorsDir)) {
			for (Path p : s.filter(Files::isRegularFile).sorted().toList()) {
				try {
					out.add(Files.readString(p));
				}
				catch (IOException e) {
					out.add("(unreadable " + p.getFileName() + ": " + e.getMessage() + ")");
				}
			}
		}
		catch (IOException e) {
			log.warn("Could not list {}: {}", errorsDir, e.getMessage());
		}
		return out;
	}

	private Duration timeout() {
		return props.process().timeoutPerCommand();
	}

}

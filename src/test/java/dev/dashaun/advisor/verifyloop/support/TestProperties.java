package dev.dashaun.advisor.verifyloop.support;

import dev.dashaun.advisor.verifyloop.cf.CfProperties;
import dev.dashaun.advisor.verifyloop.config.AdvisorProperties;
import dev.dashaun.advisor.verifyloop.config.LoopProperties;
import dev.dashaun.advisor.verifyloop.config.ProdProperties;
import dev.dashaun.advisor.verifyloop.config.VerifyProperties;
import dev.dashaun.advisor.verifyloop.scan.ScanProperties;
import dev.dashaun.advisor.verifyloop.smoke.SmokeProperties;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/** Property records built by hand, so unit tests need no Spring context. */
public final class TestProperties {

	public static final List<AdvisorProperties.ErrorRule> RULES = List.of(rule(
			"no\\s+mapping\\s+(?:file\\s+)?(?:was\\s+)?(?:found|available|defined)\\s+for\\s+.{0,40}?([\\w.\\-]+:[\\w.\\-]+)",
			"MISSING_MAPPING", 1),
			rule("mapping\\s+(?:is\\s+)?not\\s+found.{0,40}?([\\w.\\-]+:[\\w.\\-]+)", "MISSING_MAPPING", 1),
			rule("missing\\s+mapping.{0,40}?([\\w.\\-]+:[\\w.\\-]+)", "MISSING_MAPPING", 1),
			rule("could\\s+not\\s+find\\s+(?:a\\s+)?mapping.{0,40}?([\\w.\\-]+:[\\w.\\-]+)", "MISSING_MAPPING", 1),
			rule("unsupported\\s+(?:library|dependency).{0,40}?([\\w.\\-]+:[\\w.\\-]+)", "MISSING_MAPPING", 1),
			rule("(?:duplicate|conflicting|overlapping|ambiguous)\\s+\\w*\\s*mapping", "BAD_MAPPING", 0),
			rule("mapping[^\\n]{0,60}(?:duplicate|conflict|overlap|ambiguous|invalid|malformed)", "BAD_MAPPING", 0),
			rule("(?:failed|unable)\\s+to\\s+(?:parse|read|load|deserialize)[^\\n]{0,60}mapping", "BAD_MAPPING", 0),
			rule("SPRING_ADVISOR_MAPPING_CUSTOM", "BAD_MAPPING", 0));

	private TestProperties() {
	}

	private static AdvisorProperties.ErrorRule rule(String pattern, String kind, int group) {
		return new AdvisorProperties.ErrorRule(pattern, kind, group);
	}

	/** Mirrors application.yml's {@code advisor:} block. */
	public static AdvisorProperties at(Path workspace) {
		return at(workspace, 1, true);
	}

	public static AdvisorProperties at(Path workspace, int maxPlanPasses, boolean patchAfterUpgrade) {
		return new AdvisorProperties(List.of("acme"), Duration.ofHours(24), workspace, "[AdvisorBot]", "advisor", "git",
				"gh", "github.com", new AdvisorProperties.GitLab(List.of(), "gitlab.com", "glab", true), "main",
				"configure the projects of the following dependencies", true, true, false, maxPlanPasses,
				patchAfterUpgrade, new AdvisorProperties.Mappings("mappings", ".mapping-work", "override"),
				new AdvisorProperties.Branches("advisorbot/upgrade-", "advisorbot/patch-"),
				new AdvisorProperties.ProcessTimeouts(Duration.ofMinutes(15)),
				new AdvisorProperties.GitIdentity("AdvisorBot", "advisorbot@dashaun.dev"), RULES);
	}

	public static VerifyProperties verify(Path workspace) {
		return verify(workspace, true);
	}

	public static VerifyProperties verify(Path workspace, boolean skipPrivate) {
		return new VerifyProperties(List.of("dashaun-demo"), workspace, "[AdvisorBot]", "git", "gh", "github.com",
				new VerifyProperties.GitLab(List.of(), "gitlab.com", "glab", true), "main",
				List.of("advisorbot/upgrade-", "advisorbot/patch-"), true, false, skipPrivate, false,
				new VerifyProperties.Report(true, true, "advisor-verify"),
				new VerifyProperties.Build("mvn", List.of("clean", "verify"), Duration.ofMinutes(20)),
				new VerifyProperties.ProcessTimeouts(Duration.ofMinutes(10)));
	}

	public static CfProperties cf(Path configSource) {
		return cf(configSource, 0, "");
	}

	public static CfProperties cf(Path configSource, int minJreVersion) {
		return cf(configSource, minJreVersion, "");
	}

	public static CfProperties cf(Path configSource, int minJreVersion, String expectedTarget) {
		return new CfProperties(true, "cf", configSource, expectedTarget, "1G", true, false, true,
				Duration.ofMinutes(15), Duration.ofMinutes(10), 180,
				new CfProperties.Jre(true, "JBP_CONFIG_OPEN_JDK_JRE", "BP_JVM_VERSION", minJreVersion));
	}

	public static SmokeProperties smoke() {
		return new SmokeProperties(true, "smoke", "application.url", "/actuator/health", Duration.ofSeconds(30),
				Duration.ofSeconds(1), true);
	}

	public static ScanProperties scan() {
		return new ScanProperties(true, "trivy", List.of("CRITICAL", "HIGH", "MEDIUM", "LOW"), false,
				Duration.ofMinutes(10),
				new ScanProperties.Baseline(true, List.of("clean", "package", "-DskipTests"), 2));
	}

	public static LoopProperties loop() {
		return loop(LoopProperties.DEFAULT_BRANCH_SENTINEL);
	}

	public static LoopProperties loop(String baseBranch) {
		return new LoopProperties(true, 4, 0, 0, baseBranch);
	}

	public static ProdProperties prod() {
		return new ProdProperties(true, "dashaun-group", "prod", Duration.ofMinutes(10));
	}

}

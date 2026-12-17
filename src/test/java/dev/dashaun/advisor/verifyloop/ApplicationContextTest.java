package dev.dashaun.advisor.verifyloop;

import dev.dashaun.advisor.verifyloop.cf.CfProperties;
import dev.dashaun.advisor.verifyloop.config.AdvisorProperties;
import dev.dashaun.advisor.verifyloop.config.LoopProperties;
import dev.dashaun.advisor.verifyloop.config.ProdProperties;
import dev.dashaun.advisor.verifyloop.config.VerifyProperties;
import dev.dashaun.advisor.verifyloop.scan.ScanProperties;
import dev.dashaun.advisor.verifyloop.smoke.SmokeProperties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Catches silent application.yml breakage.
 *
 * <p>
 * {@code @SpringBootTest} runs the {@code ApplicationRunner}, so a context test with the
 * real {@code verify.orgs} would start a genuine pass and comment on real pull requests.
 * Keep the empty orgs list and {@code dry-run} on any new context test.
 */
@SpringBootTest(properties = { "verify.orgs=", "verify.dry-run=true", "verify.workspace=${java.io.tmpdir}/av-test" })
class ApplicationContextTest {

	@Autowired
	VerifyProperties verify;

	@Autowired
	AdvisorProperties advisor;

	@Autowired
	LoopProperties loop;

	@Autowired
	CfProperties cf;

	@Autowired
	SmokeProperties smoke;

	@Autowired
	ScanProperties scan;

	@Autowired
	ProdProperties prod;

	/**
	 * These must match advisor-loop's {@code advisor.bot-prefix} and
	 * {@code advisor.branches.*-prefix}. If they drift, this application finds no pull
	 * requests and reports a clean empty pass, which reads as success.
	 */
	@Test
	void the_bot_identity_matches_advisor_loop() {
		assertThat(verify.botPrefix()).isEqualTo("[AdvisorBot]");
		assertThat(verify.branchPrefixes()).containsExactly("advisorbot/upgrade-", "advisorbot/patch-");
	}

	/** verify already runs package; asking for both would repeat the work. */
	@Test
	void the_build_is_one_invocation() {
		assertThat(verify.build().goals()).containsExactly("clean", "verify");
	}

	/**
	 * Both JRE variables are set on purpose: the classic java-buildpack reads the JBP
	 * form and only that one, and a Boot 4.1 jar staged without it crashes with
	 * UnsupportedClassVersionError.
	 */
	@Test
	void both_buildpack_lifecycles_are_covered() {
		assertThat(cf.jre().configure()).isTrue();
		assertThat(cf.jre().jbpVariable()).isEqualTo("JBP_CONFIG_OPEN_JDK_JRE");
		assertThat(cf.jre().bpVariable()).isEqualTo("BP_JVM_VERSION");
		assertThat(cf.jre().minVersion()).isZero();
	}

	/**
	 * Only the jar is wanted from the baseline commit, and its tests are not this pull
	 * request's problem. Dropping {@code -DskipTests} would double the cost of every
	 * cache miss and fail the comparison whenever an old commit's tests have rotted.
	 */
	@Test
	void the_baseline_build_skips_the_tests() {
		assertThat(scan.baseline().arguments()).containsExactly("clean", "package", "-DskipTests");
		assertThat(scan.baseline().enabled()).isTrue();
	}

	/**
	 * An unfixed vulnerability never moves, so it lands in "still present" and tells a
	 * reviewer something true about what is being shipped.
	 */
	@Test
	void unfixed_vulnerabilities_are_still_reported() {
		assertThat(scan.ignoreUnfixed()).isFalse();
		assertThat(scan.severities()).contains("CRITICAL", "HIGH");
	}

	@Test
	void the_health_endpoint_is_the_default_smoke_test() {
		assertThat(smoke.healthPath()).isEqualTo("/actuator/health");
		assertThat(smoke.profile()).isEqualTo("smoke");
	}

	@Test
	void cf_config_source_defaults_to_cf_home_or_user_home() {
		String expectedHome = System.getenv("CF_HOME") != null ? System.getenv("CF_HOME")
				: System.getProperty("user.home");
		assertThat(cf.configSource()).isEqualTo(Path.of(expectedHome, ".cf", "config.json"));
		assertThat(cf.expectedTarget()).isEmpty();
	}

	@Test
	void speed_defaults_are_wired() {
		assertThat(loop.parallelism()).isEqualTo(4);
		assertThat(loop.effectiveLocalParallelism()).isEqualTo(4);
		assertThat(loop.effectiveCfParallelism()).isEqualTo(4);
		assertThat(advisor.maxPlanPasses()).isEqualTo(1);
	}

	@Test
	void patch_after_upgrade_is_enabled_by_default() {
		assertThat(advisor.patchAfterUpgrade()).isTrue();
	}

	@Test
	void base_branch_and_private_repo_defaults_are_wired() {
		assertThat(loop.baseBranch()).isEqualTo("default");
		assertThat(verify.skipPrivate()).isTrue();
	}

	/**
	 * A first run by someone new to the tool reports on pull requests and nothing more: it
	 * does not merge, does not deploy to production, and does not pretend smoke tests ran.
	 */
	@Test
	void public_defaults_are_safe() {
		assertThat(loop.merge()).isFalse();
		assertThat(prod.enabled()).isFalse();
		assertThat(prod.org()).isEmpty();
		assertThat(smoke.enabled()).isTrue();
		assertThat(smoke.skipSslValidation()).isFalse();
		assertThat(verify.orgs()).isEmpty();
	}

}

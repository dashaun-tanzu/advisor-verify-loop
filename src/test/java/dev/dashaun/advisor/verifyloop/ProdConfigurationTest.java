package dev.dashaun.advisor.verifyloop;

import dev.dashaun.advisor.verifyloop.config.ProdProperties;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class ProdConfigurationTest {

	private static ProdProperties prod(boolean enabled, String org, String space) {
		return new ProdProperties(enabled, org, space, Duration.ofMinutes(10));
	}

	@Test
	void disabled_prod_needs_no_target() {
		assertThat(AdvisorVerifyLoopApplication.prodConfigurationProblem(prod(false, "", ""), false)).isNull();
	}

	@Test
	void enabled_prod_without_a_target_refuses_to_start() {
		assertThat(AdvisorVerifyLoopApplication.prodConfigurationProblem(prod(true, "", "prod"), false))
			.contains("prod.org");
		assertThat(AdvisorVerifyLoopApplication.prodConfigurationProblem(prod(true, "org", " "), false))
			.contains("prod.space");
	}

	@Test
	void a_dry_run_never_deploys_so_it_never_complains() {
		assertThat(AdvisorVerifyLoopApplication.prodConfigurationProblem(prod(true, "", ""), true)).isNull();
	}

	@Test
	void a_complete_target_is_accepted() {
		assertThat(AdvisorVerifyLoopApplication.prodConfigurationProblem(prod(true, "org", "prod"), false)).isNull();
	}

}

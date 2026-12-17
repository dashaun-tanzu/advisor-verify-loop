package dev.dashaun.advisor.verifyloop;

import dev.dashaun.advisor.verifyloop.cf.CfProperties;
import dev.dashaun.advisor.verifyloop.config.LoopProperties;
import dev.dashaun.advisor.verifyloop.config.ProdProperties;
import dev.dashaun.advisor.verifyloop.smoke.SmokeProperties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The demo profile restores the settings the demo fleet runs with. Like every context
 * test, it clears the orgs and forces a dry run so the runner never touches a real
 * pull request.
 */
@SpringBootTest(properties = { "verify.orgs=", "verify.dry-run=true", "verify.workspace=${java.io.tmpdir}/av-test" })
@ActiveProfiles("demo")
class DemoProfileTest {

	@Autowired
	LoopProperties loop;

	@Autowired
	ProdProperties prod;

	@Autowired
	SmokeProperties smoke;

	@Autowired
	CfProperties cf;

	@Test
	void demo_profile_merges_and_promotes_to_prod() {
		assertThat(loop.merge()).isTrue();
		assertThat(loop.baseBranch()).isEqualTo("demo/{date}");
		assertThat(prod.enabled()).isTrue();
		assertThat(prod.org()).isEqualTo("dashaun-group");
		assertThat(prod.space()).isEqualTo("prod");
		assertThat(cf.jre().minVersion()).isEqualTo(25);
		assertThat(smoke.enabled()).isFalse();
	}

}

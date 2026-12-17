package dev.dashaun.advisor.verifyloop;

import dev.dashaun.advisor.verifyloop.config.LoopProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;

class BaseBranchConfigTest {

	@AfterEach
	void clear() {
		System.clearProperty("loop.base-branch");
	}

	@Test
	void expands_date_placeholder_using_clock_zone_in_iso_format() {
		// 2026-12-15T01:30:00Z is still 2026-12-14 in America/Chicago (-06:00).
		Clock chicago = Clock.fixed(Instant.parse("2026-12-15T01:30:00Z"), ZoneId.of("America/Chicago"));
		LoopProperties props = new LoopProperties(true, 4, 0, 0, "demo/{date}");

		assertThat(props.resolveBaseBranch(chicago)).contains("demo/2026-12-14");
	}

	@Test
	void literal_branch_name_passes_through_unchanged() {
		Clock utc = Clock.fixed(Instant.parse("2026-12-14T12:00:00Z"), ZoneId.of("UTC"));
		LoopProperties props = new LoopProperties(true, 4, 0, 0, "demo/custom-run-2");

		assertThat(props.resolveBaseBranch(utc)).contains("demo/custom-run-2");
	}

	@Test
	void default_sentinel_and_blank_values_resolve_to_empty() {
		Clock utc = Clock.fixed(Instant.parse("2026-12-14T12:00:00Z"), ZoneId.of("UTC"));

		assertThat(new LoopProperties(true, 4, 0, 0, "default").resolveBaseBranch(utc)).isEmpty();
		assertThat(new LoopProperties(true, 4, 0, 0, "DEFAULT").resolveBaseBranch(utc)).isEmpty();
		assertThat(new LoopProperties(true, 4, 0, 0, "   ").resolveBaseBranch(utc)).isEmpty();
		assertThat(new LoopProperties(true, 4, 0, 0, null).resolveBaseBranch(utc)).isEmpty();
	}

	@Test
	void cli_alias_sets_loop_base_branch_property() {
		AdvisorVerifyLoopApplication.applyBaseBranchAlias(new String[] { "--base-branch=demo/2026-12-20" });
		assertThat(System.getProperty("loop.base-branch")).isEqualTo("demo/2026-12-20");
	}

	@Test
	void cli_alias_supports_default_and_empty_opt_outs() {
		AdvisorVerifyLoopApplication.applyBaseBranchAlias(new String[] { "--base-branch=default" });
		assertThat(System.getProperty("loop.base-branch")).isEqualTo("default");

		AdvisorVerifyLoopApplication.applyBaseBranchAlias(new String[] { "--base-branch=" });
		assertThat(System.getProperty("loop.base-branch")).isEmpty();
	}

}

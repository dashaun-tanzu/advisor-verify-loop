package dev.dashaun.advisor.verifyloop.cf;

import dev.dashaun.advisor.verifyloop.process.CommandResult;
import dev.dashaun.advisor.verifyloop.process.CommandRunner;
import dev.dashaun.advisor.verifyloop.support.TestProperties;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class SpaceReaperTest {

	private static final String SPACES = """
			Getting spaces in org dashaun-demo as admin...

			name
			spring-petclinic-upgrade-20260827-201203
			spring-petclinic-patch-20260101-000000
			spring-petclinic-1-upgrade-20260827-201203
			production
			""";

	private final List<List<String>> calls = new ArrayList<>();

	private final CommandRunner runner = (dir, timeout, env, argv) -> {
		calls.add(argv);
		String stdout = argv.contains("spaces") ? SPACES : "";
		return new CommandResult(0, stdout, "", Duration.ZERO);
	};

	private SpaceReaper reaper(Path tmp) {
		var props = TestProperties.verify(tmp);
		var cfProps = TestProperties.cf(tmp.resolve("config.json"));
		return new SpaceReaper(new CfClient(runner, cfProps, props), cfProps, props);
	}

	@Test
	void a_space_whose_pull_request_is_still_open_is_left_alone(@org.junit.jupiter.api.io.TempDir Path tmp) {
		List<String> deleted = reaper(tmp).reap(Map.of(), "dashaun-demo", "dashaun-demo/spring-petclinic",
				Set.of("spring-petclinic-upgrade-20260827-201203"), false);
		assertThat(deleted).containsExactly("spring-petclinic-patch-20260101-000000");
	}

	/**
	 * The whole reason the branch keyword is in the prefix. A plain "spring-petclinic-"
	 * prefix would also match spring-petclinic-1's spaces and delete another repository's
	 * live verification.
	 */
	@Test
	void a_similarly_named_repository_is_not_reaped(@org.junit.jupiter.api.io.TempDir Path tmp) {
		List<String> deleted = reaper(tmp).reap(Map.of(), "dashaun-demo", "dashaun-demo/spring-petclinic", Set.of(),
				false);
		assertThat(deleted).doesNotContain("spring-petclinic-1-upgrade-20260827-201203");
	}

	@Test
	void a_space_nobody_here_created_is_never_touched(@org.junit.jupiter.api.io.TempDir Path tmp) {
		List<String> deleted = reaper(tmp).reap(Map.of(), "dashaun-demo", "dashaun-demo/spring-petclinic", Set.of(),
				false);
		assertThat(deleted).doesNotContain("production");
	}

	@Test
	void a_dry_run_deletes_nothing(@org.junit.jupiter.api.io.TempDir Path tmp) {
		List<String> deleted = reaper(tmp).reap(Map.of(), "dashaun-demo", "dashaun-demo/spring-petclinic", Set.of(),
				true);
		assertThat(deleted).isEmpty();
		assertThat(calls).noneMatch(argv -> argv.contains("delete-space"));
	}

	@Test
	void the_prefixes_carry_the_branch_keyword(@org.junit.jupiter.api.io.TempDir Path tmp) {
		assertThat(reaper(tmp).spacePrefixes("dashaun-demo/spring-petclinic"))
			.containsExactly("spring-petclinic-upgrade-", "spring-petclinic-patch-");
	}

}

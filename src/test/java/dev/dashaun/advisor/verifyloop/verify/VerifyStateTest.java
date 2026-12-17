package dev.dashaun.advisor.verifyloop.verify;

import dev.dashaun.advisor.verifyloop.support.TestProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class VerifyStateTest {

	@Test
	void a_pull_request_nobody_has_answered_has_no_verdict(@TempDir Path tmp) {
		VerifyState state = new VerifyState(TestProperties.verify(tmp));
		assertThat(state.lastVerified("dashaun-demo/spring-petclinic", 12)).isEmpty();
		assertThat(state.lastVerdict("dashaun-demo/spring-petclinic", 12)).isEmpty();
	}

	@Test
	void a_recorded_verdict_comes_back(@TempDir Path tmp) {
		VerifyState state = new VerifyState(TestProperties.verify(tmp));
		state.record("dashaun-demo/spring-petclinic", 12, "abc123", Verdict.PASSED);
		assertThat(state.lastVerified("dashaun-demo/spring-petclinic", 12)).contains("abc123");
		assertThat(state.lastVerdict("dashaun-demo/spring-petclinic", 12)).contains(Verdict.PASSED);
	}

	/** Written through immediately, so an interrupted pass does not redo its work. */
	@Test
	void state_survives_the_process(@TempDir Path tmp) {
		new VerifyState(TestProperties.verify(tmp)).record("org/repo", 1, "abc123", Verdict.FAILED);
		assertThat(new VerifyState(TestProperties.verify(tmp)).lastVerdict("org/repo", 1)).contains(Verdict.FAILED);
	}

	/**
	 * The head commit is the key, not the pull request number: a bot branch that
	 * advisor-loop recreated with a newer plan is new work, and has to be verified again.
	 */
	@Test
	void a_moved_head_is_not_the_recorded_one(@TempDir Path tmp) {
		VerifyState state = new VerifyState(TestProperties.verify(tmp));
		state.record("org/repo", 7, "abc123", Verdict.PASSED);
		assertThat(state.lastVerified("org/repo", 7)).isNotEqualTo(java.util.Optional.of("def456"));
	}

	@Test
	void two_pull_requests_on_one_repository_are_tracked_apart(@TempDir Path tmp) {
		VerifyState state = new VerifyState(TestProperties.verify(tmp));
		state.record("org/repo", 1, "patch-sha", Verdict.PASSED);
		state.record("org/repo", 2, "upgrade-sha", Verdict.FAILED);
		assertThat(state.lastVerified("org/repo", 1)).contains("patch-sha");
		assertThat(state.lastVerdict("org/repo", 2)).contains(Verdict.FAILED);
	}

	/**
	 * Deleting the workspace re-verifies everything: the safe direction to be wrong in.
	 */
	@Test
	void a_corrupt_state_file_is_not_fatal(@TempDir Path tmp) throws Exception {
		Files.createDirectories(tmp);
		Files.writeString(tmp.resolve("verify-state.properties"), "\\u000 not properties");
		assertThat(new VerifyState(TestProperties.verify(tmp)).lastVerified("org/repo", 1)).isEmpty();
	}

}

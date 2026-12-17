package dev.dashaun.advisor.verifyloop.github;

import dev.dashaun.advisor.verifyloop.process.CommandResult;
import dev.dashaun.advisor.verifyloop.process.CommandRunner;
import dev.dashaun.advisor.verifyloop.support.TestProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class GhClientTest {

	@TempDir
	Path workspace;

	@Test
	void setDefaultBranch_edits_repository_default_branch() {
		CommandRunner runner = mock(CommandRunner.class);
		GhClient gh = new GhClient(runner, TestProperties.verify(workspace));
		when(runner.runOrThrow(isNull(), any(Duration.class), eq("gh"), eq("repo"), eq("edit"),
				eq("dashaun-group/quote-service"), eq("--default-branch"), eq("demo/2026-12-14")))
			.thenReturn(new CommandResult(0, "", "", Duration.ZERO));

		gh.setDefaultBranch("dashaun-group/quote-service", "demo/2026-12-14", false);

		verify(runner).runOrThrow(isNull(), any(Duration.class), eq("gh"), eq("repo"), eq("edit"),
				eq("dashaun-group/quote-service"), eq("--default-branch"), eq("demo/2026-12-14"));
	}

	@Test
	void setDefaultBranch_is_a_no_op_in_dry_run() {
		CommandRunner runner = mock(CommandRunner.class);
		GhClient gh = new GhClient(runner, TestProperties.verify(workspace));

		gh.setDefaultBranch("dashaun-group/quote-service", "demo/2026-12-14", true);

		verifyNoInteractions(runner);
	}

}

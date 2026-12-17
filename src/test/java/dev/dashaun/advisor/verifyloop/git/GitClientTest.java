package dev.dashaun.advisor.verifyloop.git;

import dev.dashaun.advisor.verifyloop.forge.Forge;
import dev.dashaun.advisor.verifyloop.forge.ForgeClient;
import dev.dashaun.advisor.verifyloop.process.ProcessBuilderCommandRunner;
import dev.dashaun.advisor.verifyloop.support.TestProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GitClientTest {

	@TempDir
	Path temp;

	private final ProcessBuilderCommandRunner runner = new ProcessBuilderCommandRunner();

	@Test
	void creates_pushes_and_reuses_demo_branch_without_touching_main() throws Exception {
		Path bare = initBareWithMain();
		Path workspace = temp.resolve("workspace");
		GitClient git = new GitClient(runner, TestProperties.verify(workspace), TestProperties.at(workspace));
		ForgeClient forge = localForge(bare);

		Path clone = workspace.resolve("dashaun-group/quote-service");
		git.sync(forge, "dashaun-group/quote-service", clone);

		assertThat(git.hasRemoteBranch(clone, "main")).isTrue();
		assertThat(git.hasRemoteBranch(clone, "demo/2026-12-14")).isFalse();

		// Dry run creates the branch locally without pushing it to origin.
		git.createBranchFrom(clone, "demo/2026-12-14", "main", true);
		assertThat(currentBranch(clone)).isEqualTo("demo/2026-12-14");
		assertThat(git.hasRemoteBranch(clone, "demo/2026-12-14")).isFalse();

		// Resetting to the local-only branch during dry run still works.
		Files.writeString(clone.resolve("scratch.txt"), "dirty");
		git.resetTo(clone, "demo/2026-12-14");
		assertThat(clone.resolve("scratch.txt")).doesNotExist();

		// Live creation pushes the demo branch to origin and records origin/demo/2026-12-14.
		git.createBranchFrom(clone, "demo/2026-12-14", "main", false);
		assertThat(git.hasRemoteBranch(clone, "demo/2026-12-14")).isTrue();

		// A fresh second clone discovers the existing remote demo branch and resets to it.
		Path secondClone = workspace.resolve("second/quote-service");
		git.sync(forge, "dashaun-group/quote-service", secondClone);
		assertThat(git.hasRemoteBranch(secondClone, "demo/2026-12-14")).isTrue();
		git.resetTo(secondClone, "demo/2026-12-14");
		assertThat(currentBranch(secondClone)).isEqualTo("demo/2026-12-14");
		assertThat(git.headSha(secondClone)).isEqualTo(git.headSha(clone));

		git.setIdentity(secondClone);
		Files.writeString(secondClone.resolve("pom.xml"), "<project><version>2</version></project>");
		git.addAll(secondClone);
		git.commit(secondClone, "[AdvisorBot] automated commit");
		assertThat(git.hasChanges(secondClone)).isFalse();
	}

	private Path initBareWithMain() throws Exception {
		Path bare = temp.resolve("origin.git");
		Files.createDirectories(bare);
		run(bare, "git", "init", "--bare", "-b", "main");

		Path seed = temp.resolve("seed");
		Files.createDirectories(seed);
		run(seed, "git", "init", "-b", "main");
		run(seed, "git", "config", "user.name", "Test");
		run(seed, "git", "config", "user.email", "test@example.com");
		run(seed, "git", "config", "commit.gpgsign", "false");
		Files.writeString(seed.resolve("pom.xml"), "<project/>");
		run(seed, "git", "add", "pom.xml");
		run(seed, "git", "commit", "--no-gpg-sign", "-m", "baseline");
		run(seed, "git", "remote", "add", "origin", bare.toUri().toString());
		run(seed, "git", "push", "-u", "origin", "main");
		return bare;
	}

	private ForgeClient localForge(Path bare) {
		ForgeClient forge = mock(ForgeClient.class);
		when(forge.forge()).thenReturn(Forge.GITHUB);
		when(forge.host()).thenReturn("github.com");
		when(forge.cliBinary()).thenReturn("gh");
		when(forge.cloneUrl("dashaun-group/quote-service")).thenReturn(bare.toUri().toString());
		return forge;
	}

	private String currentBranch(Path repoDir) {
		return runner.runOrThrow(repoDir, Duration.ofSeconds(10), List.of("git", "rev-parse", "--abbrev-ref", "HEAD"))
			.stdout()
			.trim();
	}

	private void run(Path dir, String... cmd) {
		runner.runOrThrow(dir, Duration.ofSeconds(10), List.of(cmd));
	}

}

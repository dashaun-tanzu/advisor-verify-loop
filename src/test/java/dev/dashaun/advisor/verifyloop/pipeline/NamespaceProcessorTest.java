package dev.dashaun.advisor.verifyloop.pipeline;

import dev.dashaun.advisor.verifyloop.forge.Forge;
import dev.dashaun.advisor.verifyloop.forge.ForgeClient;
import dev.dashaun.advisor.verifyloop.forge.Target;
import dev.dashaun.advisor.verifyloop.forge.model.RepoSummary;
import dev.dashaun.advisor.verifyloop.support.TestProperties;
import dev.dashaun.advisor.verifyloop.ui.ActivityReporter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class NamespaceProcessorTest {

	@TempDir
	Path workspace;

	@Test
	void no_filter_lets_everything_through() {
		assertThat(NamespaceProcessor.matches(Set.of(), "dashaun-demo/spring-petclinic")).isTrue();
		assertThat(NamespaceProcessor.matches(null, "dashaun-demo/spring-petclinic")).isTrue();
	}

	@Test
	void either_the_full_slug_or_the_bare_name_matches() {
		assertThat(NamespaceProcessor.matches(Set.of("dashaun-demo/spring-petclinic"), "dashaun-demo/spring-petclinic"))
			.isTrue();
		assertThat(NamespaceProcessor.matches(Set.of("spring-petclinic"), "dashaun-demo/spring-petclinic")).isTrue();
	}

	/** A near-miss must not quietly widen the pass. */
	@Test
	void a_different_repository_does_not_match() {
		assertThat(NamespaceProcessor.matches(Set.of("spring-petclinic"), "dashaun-demo/spring-petclinic-1")).isFalse();
	}

	@Test
	void skips_private_repositories_by_default() {
		ForgeClient forge = mock(ForgeClient.class);
		RepoSummary pub = new RepoSummary("quote-service", "dashaun-group/quote-service", "main", false, false, false);
		RepoSummary priv = new RepoSummary("demo-ops", "dashaun-group/demo-ops", "main", false, false, true);
		when(forge.listRepos("dashaun-group")).thenReturn(List.of(pub, priv));
		ActivityReporter reporter = new ActivityReporter(new PrintStream(new ByteArrayOutputStream()),
				new SimpleMeterRegistry());

		NamespaceProcessor skipPrivate = new NamespaceProcessor(TestProperties.verify(workspace, true), reporter);
		assertThat(skipPrivate.repos(forge, new Target(Forge.GITHUB, "dashaun-group"), Set.of()))
			.extracting(RepoSummary::nameWithOwner)
			.containsExactly("dashaun-group/quote-service");

		NamespaceProcessor includePrivate = new NamespaceProcessor(TestProperties.verify(workspace, false), reporter);
		assertThat(includePrivate.repos(forge, new Target(Forge.GITHUB, "dashaun-group"), Set.of()))
			.extracting(RepoSummary::nameWithOwner)
			.containsExactly("dashaun-group/quote-service", "dashaun-group/demo-ops");
	}

}

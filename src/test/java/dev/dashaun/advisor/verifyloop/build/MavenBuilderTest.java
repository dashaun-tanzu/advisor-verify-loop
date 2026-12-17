package dev.dashaun.advisor.verifyloop.build;

import dev.dashaun.advisor.verifyloop.process.CommandResult;
import dev.dashaun.advisor.verifyloop.process.CommandRunner;
import dev.dashaun.advisor.verifyloop.support.TestProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.assertj.core.api.Assertions.assertThat;

class MavenBuilderTest {

	private final List<List<String>> calls = new ArrayList<>();

	private final CommandRunner runner = (dir, timeout, env, argv) -> {
		calls.add(argv);
		return new CommandResult(0, "BUILD SUCCESS", "", Duration.ZERO);
	};

	private MavenBuilder builder(Path tmp) {
		return new MavenBuilder(runner, new JarInspector(), TestProperties.verify(tmp));
	}

	@Test
	void clean_and_verify_are_one_invocation(@TempDir Path tmp) throws IOException {
		Files.writeString(tmp.resolve("pom.xml"), "<project/>");
		bootJar(tmp.resolve("target"), "app-1.0.jar", 1000);
		builder(tmp).build(tmp);
		assertThat(calls).singleElement(org.assertj.core.api.InstanceOfAssertFactories.list(String.class))
			.containsSubsequence("clean", "verify");
	}

	/** A repository that pins its Maven pinned it for a reason. */
	@Test
	void the_repositorys_own_wrapper_wins(@TempDir Path tmp) throws IOException {
		Path wrapper = tmp.resolve("mvnw");
		Files.writeString(wrapper, "#!/bin/sh\n");
		wrapper.toFile().setExecutable(true);
		assertThat(builder(tmp).mavenCommand(tmp)).isEqualTo(wrapper.toAbsolutePath().toString());
	}

	@Test
	void without_a_wrapper_the_configured_binary_is_used(@TempDir Path tmp) {
		assertThat(builder(tmp).mavenCommand(tmp)).isEqualTo("mvn");
	}

	/**
	 * In a multi-module build most modules produce a library jar and exactly one produces
	 * the application. The fat jar carries its whole dependency set, so it is the larger.
	 */
	@Test
	void the_largest_executable_jar_wins(@TempDir Path tmp) throws IOException {
		bootJar(tmp.resolve("core/target"), "core-1.0.jar", 500);
		Path app = bootJar(tmp.resolve("web/target"), "web-1.0.jar", 50_000);
		assertThat(builder(tmp).findBootJar(tmp)).contains(app);
	}

	/**
	 * A jar committed under src/ - a fixture, a vendored dependency - is not what this
	 * build produced.
	 */
	@Test
	void a_jar_outside_target_is_not_build_output(@TempDir Path tmp) throws IOException {
		bootJar(tmp.resolve("src/test/resources"), "fixture.jar", 90_000);
		assertThat(builder(tmp).findBootJar(tmp)).isEmpty();
	}

	@Test
	void sources_and_javadoc_jars_are_not_the_application(@TempDir Path tmp) throws IOException {
		bootJar(tmp.resolve("target"), "app-1.0-sources.jar", 90_000);
		bootJar(tmp.resolve("target"), "app-1.0-javadoc.jar", 90_000);
		assertThat(builder(tmp).findBootJar(tmp)).isEmpty();
	}

	/**
	 * A green build that produced nothing deployable cannot go on to a smoke test, so it
	 * is a failure here rather than a success with nothing after it.
	 */
	@Test
	void a_build_that_produces_no_jar_fails(@TempDir Path tmp) throws IOException {
		Files.writeString(tmp.resolve("pom.xml"), "<project/>");
		BuildOutcome outcome = builder(tmp).build(tmp);
		assertThat(outcome.succeeded()).isFalse();
		assertThat(outcome.output()).contains("no executable Spring Boot jar");
	}

	@Test
	void the_smoke_profile_is_opt_in(@TempDir Path tmp) throws IOException {
		Files.writeString(tmp.resolve("pom.xml"),
				"<project><profiles><profile><id>smoke</id></profile></profiles></project>");
		assertThat(builder(tmp).hasSmokeProfile(tmp, "smoke")).isTrue();
	}

	@Test
	void a_repository_with_no_such_profile_falls_back(@TempDir Path tmp) throws IOException {
		Files.writeString(tmp.resolve("pom.xml"),
				"<project><profiles><profile><id>native</id></profile></profiles></project>");
		assertThat(builder(tmp).hasSmokeProfile(tmp, "smoke")).isFalse();
	}

	private static Path bootJar(Path dir, String name, int padding) throws IOException {
		Files.createDirectories(dir);
		Path jar = dir.resolve(name);
		Manifest mf = new Manifest();
		Attributes a = mf.getMainAttributes();
		a.put(Attributes.Name.MANIFEST_VERSION, "1.0");
		a.putValue("Main-Class", "org.springframework.boot.loader.launch.JarLauncher");
		a.putValue("Spring-Boot-Version", "4.1.0");
		try (OutputStream os = Files.newOutputStream(jar); JarOutputStream out = new JarOutputStream(os, mf)) {
			out.putNextEntry(new JarEntry("BOOT-INF/classes/com/example/App.class"));
			out.write(new byte[] { (byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE, 0, 0, 0, 69 });
			out.putNextEntry(new JarEntry("BOOT-INF/classes/pad.bin"));
			out.write(new byte[padding]);
		}
		return jar;
	}

}

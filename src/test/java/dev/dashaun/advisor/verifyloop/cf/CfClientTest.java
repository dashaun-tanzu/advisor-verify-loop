package dev.dashaun.advisor.verifyloop.cf;

import dev.dashaun.advisor.verifyloop.process.CommandResult;
import dev.dashaun.advisor.verifyloop.process.CommandRunner;
import dev.dashaun.advisor.verifyloop.support.TestProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The cf CLI has no JSON output for these, so the parsers are pinned against output
 * captured from cf 8.18.4.
 */
class CfClientTest {

	private static final String CF_APP = """
			Showing health and status for app spike in org dashaun-demo / space upgrade-1 as admin...

			name:              spike
			requested state:   started
			routes:            spike-balanced-gnu-pl.apps.127-0-0-1.nip.io
			last uploaded:     Fri 28 Aug 14:41:18 CDT 2026
			stack:             cflinuxfs4
			""";

	@Test
	void the_route_is_read_off_the_routes_line() {
		assertThat(CfClient.parseRoute(CF_APP)).contains("spike-balanced-gnu-pl.apps.127-0-0-1.nip.io");
	}

	@Test
	void several_routes_resolve_to_the_first() {
		assertThat(CfClient.parseRoute("routes:   a.example.com, b.example.com")).contains("a.example.com");
	}

	@Test
	void a_crashed_app_with_no_route_yields_nothing() {
		assertThat(CfClient.parseRoute("name: spike\nroutes:\nstack: cflinuxfs4")).isEmpty();
	}

	@Test
	void nothing_at_all_yields_nothing() {
		assertThat(CfClient.parseRoute("")).isEmpty();
		assertThat(CfClient.parseRoute(null)).isEmpty();
	}

	/**
	 * The preamble names the org, so a parser that took every non-blank line would report
	 * a space called "dashaun-demo" and the reaper would try to delete it.
	 */
	@Test
	void the_org_named_in_the_preamble_is_not_mistaken_for_a_space() {
		String out = """
				Getting spaces in org dashaun-demo as admin...

				name
				spring-petclinic-upgrade-20260827-201203
				spring-petclinic-patch-20260826-101010
				""";
		assertThat(CfClient.parseSpaces(out)).containsExactly("spring-petclinic-upgrade-20260827-201203",
				"spring-petclinic-patch-20260826-101010");
	}

	@Test
	void an_org_with_no_spaces_lists_none() {
		assertThat(CfClient.parseSpaces("Getting spaces in org dashaun-demo as admin...\n\nNo spaces found.\n"))
			.isEmpty();
	}

	@Test
	void authStatus_returns_false_when_config_source_is_missing(@TempDir Path tmp) {
		List<List<String>> calls = new ArrayList<>();
		CommandRunner runner = (dir, timeout, env, argv) -> {
			calls.add(argv);
			return new CommandResult(0, "", "", Duration.ZERO);
		};
		CfClient client = new CfClient(runner, TestProperties.cf(tmp.resolve("missing.json")),
				TestProperties.verify(tmp));

		assertThat(client.authStatus()).isFalse();
		assertThat(calls).isEmpty();
	}

	@Test
	void authStatus_checks_live_session_using_configured_config_source(@TempDir Path tmp) throws IOException {
		Path configSource = tmp.resolve("cf-config.json");
		Files.writeString(configSource, "{\"Target\":\"https://api.sys.example.com\"}");
		AtomicReference<Path> seenCfHome = new AtomicReference<>();
		AtomicReference<String> seenConfigContent = new AtomicReference<>();
		AtomicReference<List<String>> seenArgv = new AtomicReference<>();
		CommandRunner runner = (dir, timeout, env, argv) -> {
			seenArgv.set(argv);
			Path cfHome = Path.of(env.get("CF_HOME"));
			seenCfHome.set(cfHome);
			try {
				seenConfigContent.set(Files.readString(cfHome.resolve(".cf").resolve("config.json")));
			}
			catch (IOException e) {
				throw new RuntimeException(e);
			}
			return new CommandResult(0, "name\ndashaun-demo\n", "", Duration.ZERO);
		};
		CfClient client = new CfClient(runner, TestProperties.cf(configSource), TestProperties.verify(tmp));

		assertThat(client.authStatus()).isTrue();
		assertThat(seenArgv.get()).containsExactly("cf", "orgs");
		assertThat(seenConfigContent.get()).isEqualTo("{\"Target\":\"https://api.sys.example.com\"}");
		assertThat(seenCfHome.get()).doesNotExist();
	}

	@Test
	void authStatus_fails_fast_when_token_is_expired(@TempDir Path tmp) throws IOException {
		Path configSource = tmp.resolve("cf-config.json");
		Files.writeString(configSource, "{\"Target\":\"https://expired.example\"}");
		AtomicReference<Path> seenCfHome = new AtomicReference<>();
		CommandRunner runner = (dir, timeout, env, argv) -> {
			seenCfHome.set(Path.of(env.get("CF_HOME")));
			return new CommandResult(1, "",
					"The token expired, was revoked, or the token ID is incorrect. Please log back in to re-authenticate.",
					Duration.ZERO);
		};
		CfClient client = new CfClient(runner, TestProperties.cf(configSource), TestProperties.verify(tmp));

		assertThat(client.authStatus()).isFalse();
		assertThat(seenCfHome.get()).doesNotExist();
	}

	@Test
	void checkAuth_rejects_wrong_target_before_running_cf(@TempDir Path tmp) throws IOException {
		Path configSource = tmp.resolve("cf-config.json");
		Files.writeString(configSource, "{\"Target\":\"https://api.other.example.com\"}");
		List<List<String>> calls = new ArrayList<>();
		CommandRunner runner = (dir, timeout, env, argv) -> {
			calls.add(argv);
			return new CommandResult(0, "name\ndashaun-group\n", "", Duration.ZERO);
		};
		CfClient client = new CfClient(runner, TestProperties.cf(configSource, 25, "https://api.sys.example.com"),
				TestProperties.verify(tmp));

		CfClient.AuthCheck check = client.checkAuth();

		assertThat(check.ok()).isFalse();
		assertThat(check.target()).isEqualTo("https://api.other.example.com");
		assertThat(check.detail()).contains("https://api.other.example.com").contains("https://api.sys.example.com");
		assertThat(calls).isEmpty();
	}

	@Test
	void checkAuth_accepts_matching_target_and_validates_live_session(@TempDir Path tmp) throws IOException {
		Path configSource = tmp.resolve("cf-config.json");
		Files.writeString(configSource, "{\"Target\":\"HTTPS://API.SYS.EXAMPLE.COM/\"}");
		List<List<String>> calls = new ArrayList<>();
		CommandRunner runner = (dir, timeout, env, argv) -> {
			calls.add(argv);
			return new CommandResult(0, "name\ndashaun-group\n", "", Duration.ZERO);
		};
		CfClient client = new CfClient(runner, TestProperties.cf(configSource, 25, "https://api.sys.example.com"),
				TestProperties.verify(tmp));

		CfClient.AuthCheck check = client.checkAuth();

		assertThat(check.ok()).isTrue();
		assertThat(check.target()).isEqualTo("HTTPS://API.SYS.EXAMPLE.COM/");
		assertThat(calls).containsExactly(List.of("cf", "orgs"));
	}

	@Test
	void checkAuth_surfaces_error_when_target_matches_but_session_is_expired(@TempDir Path tmp) throws IOException {
		Path configSource = tmp.resolve("cf-config.json");
		Files.writeString(configSource, "{\"Target\":\"https://api.sys.example.com\"}");
		CommandRunner runner = (dir, timeout, env, argv) -> new CommandResult(1, "",
				"The token expired, was revoked, or the token ID is incorrect.", Duration.ZERO);
		CfClient client = new CfClient(runner, TestProperties.cf(configSource, 25, "https://api.sys.example.com"),
				TestProperties.verify(tmp));

		CfClient.AuthCheck check = client.checkAuth();

		assertThat(check.ok()).isFalse();
		assertThat(check.target()).isEqualTo("https://api.sys.example.com");
		assertThat(check.detail()).contains("https://api.sys.example.com").contains("token expired");
	}

	@Test
	void listSpaces_targets_org_before_listing_spaces(@TempDir Path tmp) {
		List<List<String>> calls = new ArrayList<>();
		CommandRunner runner = (dir, timeout, env, argv) -> {
			calls.add(argv);
			String out = argv.contains("spaces") ? "Getting spaces in org dashaun-demo...\n\nname\nspace-a\n" : "";
			return new CommandResult(0, out, "", Duration.ZERO);
		};
		CfClient client = new CfClient(runner, TestProperties.cf(tmp.resolve("config.json")),
				TestProperties.verify(tmp));

		assertThat(client.listSpaces(Map.of("CF_HOME", tmp.toString()), "dashaun-demo")).containsExactly("space-a");
		assertThat(calls).containsExactly(List.of("cf", "target", "-o", "dashaun-demo"), List.of("cf", "spaces"));
	}

	@Test
	void listSpaces_returns_empty_when_org_cannot_be_targeted(@TempDir Path tmp) {
		List<List<String>> calls = new ArrayList<>();
		CommandRunner runner = (dir, timeout, env, argv) -> {
			calls.add(argv);
			return new CommandResult(1, "", "Organization 'dashaun-demo' not found.", Duration.ZERO);
		};
		CfClient client = new CfClient(runner, TestProperties.cf(tmp.resolve("config.json")),
				TestProperties.verify(tmp));

		assertThat(client.listSpaces(Map.of("CF_HOME", tmp.toString()), "dashaun-demo")).isEmpty();
		assertThat(calls).containsExactly(List.of("cf", "target", "-o", "dashaun-demo"));
	}

	@Test
	void effectiveJreVersion_enforces_configured_min_version(@TempDir Path tmp) {
		CommandRunner runner = (dir, timeout, env, argv) -> new CommandResult(0, "", "", Duration.ZERO);
		CfClient withFloor = new CfClient(runner, TestProperties.cf(tmp.resolve("config.json"), 25),
				TestProperties.verify(tmp));
		CfClient noFloor = new CfClient(runner, TestProperties.cf(tmp.resolve("config.json"), 0),
				TestProperties.verify(tmp));

		assertThat(withFloor.effectiveJreVersion(Optional.of(17))).contains(25);
		assertThat(withFloor.effectiveJreVersion(Optional.of(25))).contains(25);
		assertThat(withFloor.effectiveJreVersion(Optional.of(27))).contains(27);
		assertThat(withFloor.effectiveJreVersion(Optional.empty())).contains(25);

		assertThat(noFloor.effectiveJreVersion(Optional.of(17))).contains(17);
		assertThat(noFloor.effectiveJreVersion(Optional.empty())).isEmpty();
	}

	@Test
	void push_uses_min_jre_version_floor_for_java_17_jars(@TempDir Path tmp) {
		List<List<String>> calls = new ArrayList<>();
		CommandRunner runner = (dir, timeout, env, argv) -> {
			calls.add(argv);
			if (argv.equals(List.of("cf", "app", "demo"))) {
				return new CommandResult(0, "routes: demo.apps.dashaun.dev\n", "", Duration.ZERO);
			}
			if (argv.equals(List.of("cf", "app", "demo", "--guid"))) {
				return new CommandResult(0, "app-guid-1\n", "", Duration.ZERO);
			}
			if (argv.equals(List.of("cf", "curl", "-f", "/v3/apps/app-guid-1/droplets/current"))) {
				return new CommandResult(0, "{\"guid\":\"droplet-guid-1\",\"state\":\"STAGED\"}", "", Duration.ZERO);
			}
			return new CommandResult(0, "", "", Duration.ZERO);
		};
		CfClient client = new CfClient(runner, TestProperties.cf(tmp.resolve("config.json"), 25),
				TestProperties.verify(tmp));

		Deployment dep = client.push(Map.of("CF_HOME", tmp.toString()), "dashaun-demo", "sp", "demo",
				tmp.resolve("app.jar"), Optional.of(17), true);

		assertThat(dep.started()).isTrue();
		assertThat(dep.dropletGuid()).contains("droplet-guid-1");
		assertThat(calls).contains(
				List.of("cf", "set-env", "demo", "JBP_CONFIG_OPEN_JDK_JRE", "{ jre: { version: 25.+ } }"),
				List.of("cf", "set-env", "demo", "BP_JVM_VERSION", "25"));
	}

	@Test
	void prodDeploy_promotes_verified_droplet_without_re_pushing(@TempDir Path tmp) {
		List<List<String>> calls = new ArrayList<>();
		CommandRunner runner = (dir, timeout, env, argv) -> {
			calls.add(argv);
			if (argv.equals(List.of("cf", "app", "payment-service", "--guid"))) {
				return new CommandResult(0, "prod-app-guid\n", "", Duration.ZERO);
			}
			if (argv.contains("/v3/droplets?source_guid=verify-droplet-1")) {
				return new CommandResult(0, "{\"guid\":\"prod-droplet-2\",\"state\":\"COPYING\"}", "", Duration.ZERO);
			}
			if (argv.equals(List.of("cf", "curl", "-f", "/v3/droplets/prod-droplet-2"))) {
				return new CommandResult(0, "{\"guid\":\"prod-droplet-2\",\"state\":\"STAGED\"}", "", Duration.ZERO);
			}
			if (argv.equals(List.of("cf", "app", "payment-service"))) {
				return new CommandResult(0, "routes: payment-service.apps.internal\n", "", Duration.ZERO);
			}
			return new CommandResult(0, "", "", Duration.ZERO);
		};
		CfClient client = new CfClient(runner, TestProperties.cf(tmp.resolve("config.json"), 25),
				TestProperties.verify(tmp));

		Deployment dep = client.prodDeploy(Map.of("CF_HOME", tmp.toString()), "dashaun-group", "prod",
				"payment-service", tmp, Optional.of(17), Optional.of("verify-droplet-1"));

		assertThat(dep.started()).isTrue();
		assertThat(dep.route()).contains("payment-service.apps.internal");
		assertThat(dep.dropletGuid()).contains("prod-droplet-2");
		assertThat(calls).noneMatch(argv -> argv.contains("push"));
		assertThat(calls).contains(
				List.of("cf", "curl", "-f", "-X", "PATCH", "/v3/apps/prod-app-guid/relationships/current_droplet", "-d",
						"{\"data\":{\"guid\":\"prod-droplet-2\"}}"),
				List.of("cf", "restart", "payment-service"));
	}

	@Test
	void prodDeploy_falls_back_to_full_push_when_droplet_copy_fails(@TempDir Path tmp) {
		List<List<String>> calls = new ArrayList<>();
		CommandRunner runner = (dir, timeout, env, argv) -> {
			calls.add(argv);
			if (argv.equals(List.of("cf", "app", "payment-service", "--guid"))) {
				return new CommandResult(1, "", "App 'payment-service' not found.", Duration.ZERO);
			}
			if (argv.equals(List.of("cf", "app", "payment-service"))) {
				return new CommandResult(0, "routes: payment-service.apps.internal\n", "", Duration.ZERO);
			}
			return new CommandResult(0, "", "", Duration.ZERO);
		};
		CfClient client = new CfClient(runner, TestProperties.cf(tmp.resolve("config.json"), 25),
				TestProperties.verify(tmp));

		Deployment dep = client.prodDeploy(Map.of("CF_HOME", tmp.toString()), "dashaun-group", "prod",
				"payment-service", tmp, Optional.of(17), Optional.of("verify-droplet-1"));

		assertThat(dep.started()).isTrue();
		assertThat(calls).contains(List.of("cf", "push", "-f", "manifest.yml", "--no-start"),
				List.of("cf", "start", "payment-service"));
	}

	@Test
	void config_source_property_honors_CF_HOME() {
		new ApplicationContextRunner().withInitializer(new ConfigDataApplicationContextInitializer())
			.withUserConfiguration(CfPropertiesOnlyConfig.class)
			.withPropertyValues("CF_HOME=/tmp/cfctx-demo")
			.run(ctx -> assertThat(ctx.getBean(CfProperties.class).configSource())
				.isEqualTo(Path.of("/tmp/cfctx-demo/.cf/config.json")));
	}

	@Configuration(proxyBeanMethods = false)
	@EnableConfigurationProperties(CfProperties.class)
	static class CfPropertiesOnlyConfig {

	}

}

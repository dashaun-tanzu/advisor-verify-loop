package dev.dashaun.advisor.verifyloop.mapping;

import dev.dashaun.advisor.verifyloop.advisor.AdvisorClient;
import dev.dashaun.advisor.verifyloop.advisor.AdvisorEnv;
import dev.dashaun.advisor.verifyloop.config.AdvisorProperties;
import dev.dashaun.advisor.verifyloop.process.CommandResult;
import dev.dashaun.advisor.verifyloop.support.TestProperties;
import dev.dashaun.advisor.verifyloop.telemetry.AdvisorTelemetry;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MappingStoreTest {

	@TempDir
	Path workspace;

	private AdvisorProperties props;

	private AdvisorClient advisor;

	private AdvisorEnv env;

	private MappingStore store;

	@BeforeEach
	void setUp() {
		props = TestProperties.at(workspace);
		advisor = mock(AdvisorClient.class);
		env = new AdvisorEnv(props);
		store = new MappingStore(props, advisor, new AdvisorTelemetry(ObservationRegistry.NOOP), env);
	}

	/**
	 * Makes the mocked CLI behave like the real one: write JSON into
	 * {@code <workdir>/.advisor/mappings}. Uses doAnswer so that re-stubbing between
	 * calls does not invoke the previous answer with null arguments.
	 */
	private void advisorWrites(String fileName, String content) {
		org.mockito.Mockito.doAnswer(inv -> {
			Path work = inv.getArgument(0);
			Path out = work.resolve(".advisor/mappings");
			Files.createDirectories(out);
			Files.writeString(out.resolve(fileName), content);
			return new CommandResult(0, "created", "", Duration.ZERO);
		}).when(advisor).mappingCreate(any(), anyString());
	}

	@Test
	void a_generated_mapping_lands_in_the_store() {
		advisorWrites("widget.json", "{\"slug\":\"widget\"}");

		Optional<MappingAddition> added = store.create("io.acme:widget");

		assertThat(added).isPresent();
		assertThat(props.mappingsDir().resolve("widget.json")).exists();
		assertThat(added.get().backups()).isEmpty();
	}

	@Test
	void rollback_deletes_a_mapping_that_was_newly_created() {
		advisorWrites("widget.json", "{\"slug\":\"widget\"}");
		MappingAddition added = store.create("io.acme:widget").orElseThrow();

		store.rollback(added);

		assertThat(props.mappingsDir().resolve("widget.json")).doesNotExist();
	}

	@Test
	void the_stored_mapping_keeps_coordinates_and_drops_the_rewrite_graph() throws IOException {
		advisorWrites("spring-boot.json", """
				{"slug":"spring-boot","coordinates":["b:spring-boot","b:starter"],
				 "rewrite":{"3.4.x":{"recipes":[]},"3.5.x":{"recipes":[]}}}""");

		store.create("b:starter").orElseThrow();

		JsonNode stored = new JsonMapper()
			.readTree(Files.readString(props.mappingsDir().resolve("spring-boot.json")));
		assertThat(stored.path("slug").asString()).isEqualTo("spring-boot");
		assertThat(stored.path("coordinates").toString()).contains("b:starter");
		assertThat(stored.path("rewrite").isObject()).as("must be present or validation fails").isTrue();
		assertThat(stored.path("rewrite")).as("but empty, so built-in recipes survive").isEmpty();
	}

	@Test
	void a_second_mapping_for_the_same_slug_unions_coordinates_into_one_file() throws IOException {
		advisorWrites("spring-boot.json", """
				{"slug":"spring-boot","coordinates":["b:spring-boot","b:starter"],"rewrite":{"3.4.x":{}}}""");
		store.create("b:starter").orElseThrow();

		advisorWrites("spring-boot.json", """
				{"slug":"spring-boot","coordinates":["b:spring-boot","b:grpc"],"rewrite":{"4.1.x":{}}}""");
		MappingAddition second = store.create("b:grpc").orElseThrow();

		Path only = props.mappingsDir().resolve("spring-boot.json");
		assertThat(props.mappingsDir().resolve("spring-boot-1.json"))
			.as("renaming the slug fragments the project into a phantom")
			.doesNotExist();
		assertThat(second.added()).containsExactly(only);

		JsonNode merged = new JsonMapper().readTree(Files.readString(only));
		assertThat(merged.path("slug").asString()).isEqualTo("spring-boot");
		assertThat(merged.path("coordinates").toString()).contains("b:starter")
			.contains("b:grpc")
			.contains("b:spring-boot");
		assertThat(merged.path("rewrite")).isEmpty();
	}

	@Test
	void merging_never_drops_a_coordinate_across_many_generations() throws IOException {
		for (int i = 0; i < 5; i++) {
			advisorWrites("spring-boot.json", "{\"slug\":\"spring-boot\",\"coordinates\":[\"b:shared\",\"b:art" + i
					+ "\"],\"rewrite\":{\"4.1.x\":{}}}");
			store.create("b:art" + i).orElseThrow();
		}

		JsonNode merged = new JsonMapper()
			.readTree(Files.readString(props.mappingsDir().resolve("spring-boot.json")));
		assertThat(merged.path("coordinates").size()).isEqualTo(6); // shared + art0..art4
		assertThat(Files.list(props.mappingsDir()).count()).isEqualTo(1);
	}

	@Test
	void a_distinct_slug_gets_its_own_file() {
		advisorWrites("spring-ai.json", "{\"slug\":\"spring-ai\",\"coordinates\":[\"x:y\"]}");

		MappingAddition added = store.create("org.springframework.ai:spring-ai-model").orElseThrow();

		assertThat(added.added()).containsExactly(props.mappingsDir().resolve("spring-ai.json"));
	}

	@Test
	void rollback_after_a_merge_restores_the_previous_mapping_exactly() throws IOException {
		advisorWrites("spring-boot.json", "{\"slug\":\"spring-boot\",\"coordinates\":[\"a:one\"]}");
		store.create("a:one").orElseThrow();
		advisorWrites("spring-boot.json", "{\"slug\":\"spring-boot\",\"coordinates\":[\"a:two\"]}");
		MappingAddition second = store.create("a:two").orElseThrow();

		store.rollback(second);

		// The merge overwrote the file, so rollback must restore the exact prior bytes.
		assertThat(Files.readString(props.mappingsDir().resolve("spring-boot.json"))).contains("a:one")
			.doesNotContain("a:two");
	}

	@Test
	void a_failed_mapping_create_installs_nothing() {
		when(advisor.mappingCreate(any(), anyString())).thenReturn(new CommandResult(1, "", "boom", Duration.ZERO));

		assertThat(store.create("io.acme:widget")).isEmpty();
		assertThat(props.mappingsDir()).isEmptyDirectory();
	}

	@Test
	void a_mapping_create_that_produces_no_json_is_treated_as_failure() {
		when(advisor.mappingCreate(any(), anyString()))
			.thenReturn(new CommandResult(0, "nothing to do", "", Duration.ZERO));

		assertThat(store.create("io.acme:widget")).isEmpty();
	}

	@Test
	void batch_generation_isolates_work_directories_and_preserves_order() throws IOException {
		Set<Path> seenWorkDirs = ConcurrentHashMap.newKeySet();
		org.mockito.Mockito.doAnswer(inv -> {
			Path work = inv.getArgument(0);
			String coordinate = inv.getArgument(1);
			seenWorkDirs.add(work);
			Path out = work.resolve(".advisor/mappings");
			Files.createDirectories(out);
			String artifact = coordinate.substring(coordinate.indexOf(':') + 1);
			Files.writeString(out.resolve(artifact + ".json"),
					"{\"slug\":\"" + artifact + "\",\"coordinates\":[\"" + coordinate + "\"]}");
			return new CommandResult(0, "created", "", Duration.ZERO);
		}).when(advisor).mappingCreate(any(), anyString());

		List<Map<String, byte[]>> batch = store.generateBatch(List.of("io.acme:first", "io.acme:second"));

		assertThat(batch).hasSize(2);
		assertThat(batch.get(0)).containsKey("first.json");
		assertThat(batch.get(1)).containsKey("second.json");
		assertThat(seenWorkDirs).hasSize(2);
		assertThat(props.mappingWorkDir()).isEmptyDirectory();
	}

	@Test
	void install_targets_the_active_snapshot_directory() throws IOException {
		Path snapshot = Files.createDirectories(workspace.resolve("snapshot"));
		byte[] json = "{\"slug\":\"widget\",\"coordinates\":[\"io.acme:widget\"]}".getBytes();

		Optional<MappingAddition> added = env.withMappings(snapshot,
				() -> store.install("io.acme:widget", Map.of("widget.json", json)));

		assertThat(added).isPresent();
		assertThat(snapshot.resolve("widget.json")).exists();
		assertThat(props.mappingsDir().resolve("widget.json")).doesNotExist();
	}

	@Test
	void seedBundled_installs_spring_cloud_mappings_without_overwriting_existing_files() throws IOException {
		Files.createDirectories(props.mappingsDir());
		Path custom = props.mappingsDir().resolve("spring-cloud-release.json");
		Files.writeString(custom, "{\"slug\":\"spring-cloud-release\",\"custom\":true}");

		store.seedBundled();

		assertThat(Files.readString(custom)).contains("\"custom\":true");
		assertThat(props.mappingsDir().resolve("spring-cloud-commons.json")).exists();
		assertThat(props.mappingsDir().resolve("spring-cloud-netflix.json")).exists();
		assertThat(props.mappingsDir().resolve("spring-cloud-gateway.json")).exists();
		assertThat(props.mappingsDir().resolve("java.json")).exists();
		JsonNode commons = new JsonMapper()
			.readTree(Files.readString(props.mappingsDir().resolve("spring-cloud-commons.json")));
		assertThat(commons.path("rewrite").path("5.0.x").path("nextRewrite").path("version").asString())
			.isEqualTo("5.1.x");
		assertThat(commons.path("rewrite").path("5.1.x").path("requirements").path("supportedGenerations")
			.path("spring-boot").asString()).isEqualTo("4.2.x");

		JsonNode gateway = new JsonMapper()
			.readTree(Files.readString(props.mappingsDir().resolve("spring-cloud-gateway.json")));
		assertThat(gateway.path("rewrite").path("4.2.x").path("nextRewrite").path("version").asString())
			.isEqualTo("4.3.x");
		assertThat(gateway.path("rewrite").path("4.3.x").path("nextRewrite").path("version").asString())
			.isEqualTo("5.0.x");
		assertThat(gateway.path("rewrite").path("5.0.x").path("nextRewrite").path("version").asString())
			.isEqualTo("5.1.x");
		assertThat(gateway.path("rewrite").path("5.1.x").path("requirements").path("supportedGenerations")
			.path("spring-boot").asString()).isEqualTo("4.2.x");
		assertThat(gateway.path("rewrite").path("5.0.x").path("requirements").path("excludedArtifacts").toString())
			.doesNotContain("spring-cloud-starter-gateway");
	}

	@Test
	void bundled_gateway_property_regex_rewrites_routes_idempotently() throws IOException {
		store.seedBundled();
		JsonNode gateway = new JsonMapper()
			.readTree(Files.readString(props.mappingsDir().resolve("spring-cloud-gateway.json")));
		String input = """
				spring.cloud.gateway.routes[0].id=customer-service
				spring.cloud.gateway.routes[0].uri=lb://customer-service
				spring.cloud.gateway.server.webflux.routes[1].id=already-migrated
				spring.cloud.gateway.mvc.routes[0].id=mvc-route
				""";

		String once = applyFindAndReplace(gateway.path("rewrite").path("4.2.x").path("recipes"),
				"**/application*.properties", input);
		String twice = applyFindAndReplace(gateway.path("rewrite").path("4.3.x").path("recipes"),
				"**/application*.properties", once);

		assertThat(once).contains("spring.cloud.gateway.server.webflux.routes[0].id=customer-service")
			.contains("spring.cloud.gateway.server.webflux.routes[0].uri=lb://customer-service")
			.contains("spring.cloud.gateway.server.webflux.routes[1].id=already-migrated")
			.contains("spring.cloud.gateway.mvc.routes[0].id=mvc-route")
			.doesNotContain("server.webflux.server.webflux");
		assertThat(twice).isEqualTo(once);
	}

	@Test
	void bundled_java_manifest_recipes_upgrade_buildpack_and_jre25_idempotently() throws IOException {
		store.seedBundled();
		JsonNode java = new JsonMapper().readTree(Files.readString(props.mappingsDir().resolve("java.json")));
		JsonNode recipes = java.path("rewrite").path("11").path("recipes");

		String withEnv = """
				applications:
				- name: api-gateway
				  memory: 1G
				  buildpack: java_buildpack
				  timeout: 120
				  env:
				    EUREKA_URL: http://eureka-server.apps.internal:8080/eureka
				    JBP_CONFIG_OPEN_JDK_JRE: '{ jre: { version: 8.0.+ } }'
				""";
		String upgradedWithEnv = applyFindAndReplace(recipes, "**/manifest.yml", withEnv);
		assertThat(upgradedWithEnv).isEqualTo("""
				applications:
				- name: api-gateway
				  memory: 1G
				  buildpacks:
				  - java_buildpack
				  timeout: 120
				  env:
				    EUREKA_URL: http://eureka-server.apps.internal:8080/eureka
				    JBP_CONFIG_OPEN_JDK_JRE: '{ jre: { version: 25.+ } }'
				    BP_JVM_VERSION: '25'
				""");
		assertThat(applyFindAndReplace(recipes, "**/manifest.yml", upgradedWithEnv)).isEqualTo(upgradedWithEnv);

		String withoutEnv = """
				applications:
				- name: eureka-server
				  memory: 1G
				  buildpack: java_buildpack
				  timeout: 120
				""";
		String upgradedWithoutEnv = applyFindAndReplace(recipes, "**/manifest.yml", withoutEnv);
		assertThat(upgradedWithoutEnv).isEqualTo("""
				applications:
				- name: eureka-server
				  memory: 1G
				  buildpacks:
				  - java_buildpack
				  timeout: 120
				  env:
				    JBP_CONFIG_OPEN_JDK_JRE: '{ jre: { version: 25.+ } }'
				    BP_JVM_VERSION: '25'
				""");
		assertThat(applyFindAndReplace(recipes, "**/manifest.yml", upgradedWithoutEnv)).isEqualTo(upgradedWithoutEnv);

		String envWithoutJre = """
				applications:
				- name: custom-service
				  buildpack: java_buildpack
				  env:
				    EUREKA_URL: http://eureka-server.apps.internal:8080/eureka
				""";
		String upgradedEnvWithoutJre = applyFindAndReplace(recipes, "**/manifest.yml", envWithoutJre);
		assertThat(upgradedEnvWithoutJre).isEqualTo("""
				applications:
				- name: custom-service
				  buildpacks:
				  - java_buildpack
				  env:
				    JBP_CONFIG_OPEN_JDK_JRE: '{ jre: { version: 25.+ } }'
				    BP_JVM_VERSION: '25'
				    EUREKA_URL: http://eureka-server.apps.internal:8080/eureka
				""");
		assertThat(applyFindAndReplace(recipes, "**/manifest.yml", upgradedEnvWithoutJre))
			.isEqualTo(upgradedEnvWithoutJre);
	}

	private static String applyFindAndReplace(JsonNode recipes, String filePattern, String content) {
		String current = content;
		for (JsonNode recipe : recipes) {
			if (!"org.openrewrite.text.FindAndReplace".equals(recipe.path("name").asString())) {
				continue;
			}
			JsonNode params = recipe.path("params");
			if (!filePattern.equals(params.path("filePattern").asString())) {
				continue;
			}
			int flags = "true".equals(params.path("multiline").asString()) ? Pattern.MULTILINE : 0;
			current = Pattern.compile(params.path("find").asString(), flags)
				.matcher(current)
				.replaceAll(params.path("replace").asString());
		}
		return current;
	}

}

package dev.dashaun.advisor.verifyloop.mapping;

import dev.dashaun.advisor.verifyloop.advisor.AdvisorClient;
import dev.dashaun.advisor.verifyloop.advisor.AdvisorEnv;
import dev.dashaun.advisor.verifyloop.config.AdvisorProperties;
import dev.dashaun.advisor.verifyloop.files.DirectoryDeletion;
import dev.dashaun.advisor.verifyloop.process.CommandResult;
import dev.dashaun.advisor.verifyloop.telemetry.AdvisorTelemetry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;

/**
 * The local, git-free mapping store at {@code <workspace>/mappings}.
 *
 * <p>
 * Mappings are installed per coordinate. Every addition records the previous content of
 * any file it overwrote so the pipeline can restore the store after a rejected batch.
 */
@Component
public class MappingStore {

	private static final Logger log = LoggerFactory.getLogger(MappingStore.class);

	private final ObjectMapper mapper = new JsonMapper();

	private final AdvisorProperties props;

	private final AdvisorClient advisor;

	private final AdvisorTelemetry telemetry;

	private final AdvisorEnv env;

	public MappingStore(AdvisorProperties props, AdvisorClient advisor, AdvisorTelemetry telemetry, AdvisorEnv env) {
		this.props = props;
		this.advisor = advisor;
		this.telemetry = telemetry;
		this.env = env;
	}

	public Path dir() {
		return props.mappingsDir();
	}

	public void init() {
		try {
			Files.createDirectories(props.mappingsDir());
		}
		catch (IOException e) {
			throw new UncheckedIOException("Cannot create mapping store " + props.mappingsDir(), e);
		}
	}

	/**
	 * Copies bundled custom mapping overrides (from
	 * {@code classpath:advisor-mappings/*.json}) into the workspace mapping store when
	 * not already present, so custom upgrade paths survive a workspace reset.
	 */
	public void seedBundled() {
		init();
		try {
			Resource[] resources = new PathMatchingResourcePatternResolver()
				.getResources("classpath*:advisor-mappings/*.json");
			for (Resource resource : resources) {
				String filename = resource.getFilename();
				if (filename == null || filename.isBlank()) {
					continue;
				}
				Path target = props.mappingsDir().resolve(filename);
				if (Files.exists(target)) {
					continue;
				}
				try (InputStream in = resource.getInputStream()) {
					Files.write(target, in.readAllBytes());
					log.info("seeded bundled Advisor mapping {}", filename);
				}
			}
		}
		catch (IOException e) {
			throw new UncheckedIOException("Cannot seed bundled mappings into " + props.mappingsDir(), e);
		}
	}

	/** Generates and installs one coordinate for standalone callers. */
	public Optional<MappingAddition> create(String coordinate) {
		init();
		return install(coordinate, generate(coordinate));
	}

	/** Generates in isolated directories and returns results in coordinate order. */
	public List<Map<String, byte[]>> generateBatch(List<String> coordinates) {
		if (coordinates.isEmpty()) {
			return List.of();
		}
		Path snapshot = env.directory();
		try (var workers = Executors.newFixedThreadPool(Math.min(2, coordinates.size()))) {
			var results = coordinates.stream()
				.map(coordinate -> CompletableFuture.supplyAsync(
						telemetry.propagate(() -> env.withMappings(snapshot, () -> generate(coordinate))), workers))
				.toList();
			return results.stream().map(CompletableFuture::join).toList();
		}
	}

	private Map<String, byte[]> generate(String coordinate) {
		Path work = null;
		try {
			Files.createDirectories(props.mappingWorkDir());
			work = Files.createTempDirectory(props.mappingWorkDir(), "coordinate-");
			CommandResult result = advisor.mappingCreate(work, coordinate);
			if (!result.ok()) {
				log.warn("advisor mapping create failed for {}: {}", coordinate, result.shortStderr());
				return Map.of();
			}
			Map<String, byte[]> generated = new LinkedHashMap<>();
			for (Path file : listJson(work.resolve(".advisor/mappings"))) {
				generated.put(file.getFileName().toString(), Files.readAllBytes(file));
			}
			if (generated.isEmpty()) {
				log.warn("advisor mapping create produced no JSON for {}", coordinate);
			}
			return generated;
		}
		catch (IOException | RuntimeException e) {
			log.warn("Could not generate mapping for {}", coordinate, e);
			return Map.of();
		}
		finally {
			if (work != null) {
				try {
					DirectoryDeletion.deleteRecursively(work);
				}
				catch (IOException e) {
					log.warn("Could not remove mapping work dir {}", work, e);
				}
			}
		}
	}

	/**
	 * Installs staged files. The pipeline installs into a private snapshot.
	 */
	public Optional<MappingAddition> install(String coordinate, Map<String, byte[]> generated) {
		if (generated.isEmpty()) {
			return Optional.empty();
		}
		init();
		List<Path> added = new ArrayList<>();
		Map<Path, byte[]> backups = new LinkedHashMap<>();
		try {
			for (var file : generated.entrySet()) {
				Path target = env.directory().resolve(file.getKey());
				byte[] existing = null;
				if (Files.exists(target)) {
					existing = Files.readAllBytes(target);
					backups.put(target, existing);
				}
				byte[] merged = asDelta(existing, file.getValue());
				added.add(target);
				Files.write(target, merged);
			}
		}
		catch (IOException | JacksonException e) {
			log.warn("Could not install mapping for {}: {}", coordinate, e.getMessage());
			// Undo the partial install so the store is never left half-written.
			rollback(new MappingAddition(coordinate, added, backups));
			return Optional.empty();
		}
		return Optional.of(new MappingAddition(coordinate, added, backups));
	}

	/** Reverts an addition: restores overwritten files, deletes newly created ones. */
	public void rollback(MappingAddition addition) {
		for (Path p : addition.added()) {
			try {
				byte[] previous = addition.backups().get(p);
				if (previous != null) {
					Files.write(p, previous);
				}
				else {
					Files.deleteIfExists(p);
				}
			}
			catch (IOException e) {
				log.warn("Could not roll back {}: {}", p, e.getMessage());
			}
		}
	}

	/**
	 * Reduces a generated mapping to the only part of it that is worth storing: the
	 * coordinates.
	 * @param existing prior content for this slug, or {@code null} when the file is new
	 */
	byte[] asDelta(byte[] existing, byte[] incoming) throws IOException {
		JsonNode fresh = mapper.readTree(incoming);
		if (!(fresh instanceof ObjectNode source)) {
			return incoming;
		}

		Set<String> coordinates = new TreeSet<>();
		collectCoordinates(source, coordinates);

		ObjectNode result = source.deepCopy();
		if (existing != null && mapper.readTree(existing) instanceof ObjectNode kept) {
			collectCoordinates(kept, coordinates);
			result = kept.deepCopy();
		}

		ArrayNode array = result.putArray("coordinates");
		coordinates.forEach(array::add);
		result.putObject("rewrite");
		return mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(result);
	}

	private static void collectCoordinates(ObjectNode node, Set<String> into) {
		for (JsonNode c : node.path("coordinates")) {
			String value = c.asString(null);
			if (value != null && !value.isBlank()) {
				into.add(value);
			}
		}
	}

	private static List<Path> listJson(Path dir) {
		if (!Files.isDirectory(dir))
			return List.of();
		try (var s = Files.list(dir)) {
			return s.filter(Files::isRegularFile)
				.filter(p -> p.getFileName().toString().endsWith(".json"))
				.sorted()
				.toList();
		}
		catch (IOException e) {
			log.warn("Could not list generated mappings in {}: {}", dir, e.getMessage());
			return List.of();
		}
	}

}

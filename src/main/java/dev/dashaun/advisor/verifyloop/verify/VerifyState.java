package dev.dashaun.advisor.verifyloop.verify;

import dev.dashaun.advisor.verifyloop.config.VerifyProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.Properties;

/**
 * Remembers which commit of which pull request has already been answered.
 *
 * <p>
 * This is what makes repeated passes cheap, and it is the direct analogue of
 * advisor-loop's SBOM state. Verifying a pull request means a full Maven build, a push, a
 * staging cycle and a smoke test - minutes - and re-running it against a commit that has
 * not moved produces the same verdict, at the same cost, on top of a comment that is
 * already on the pull request.
 *
 * <p>
 * The head commit is the key rather than the pull request number, so a pull request
 * advisor-loop force-pushed - a stale bot branch recreated with a newer plan - is
 * correctly seen as new work, while one nobody has touched is free.
 *
 * <p>
 * State lives in the workspace, so deleting the workspace re-verifies everything: the
 * safe direction to be wrong in.
 */
@Component
public class VerifyState {

	private static final Logger log = LoggerFactory.getLogger(VerifyState.class);

	private static final String FILE_NAME = "verify-state.properties";

	private final VerifyProperties props;

	private final Properties state = new Properties();

	private boolean loaded;

	public VerifyState(VerifyProperties props) {
		this.props = props;
	}

	/** The commit last verified for this pull request, if any. */
	public synchronized Optional<String> lastVerified(String slug, int number) {
		load();
		return Optional.ofNullable(state.getProperty(key(slug, number) + ".head"));
	}

	public synchronized Optional<Verdict> lastVerdict(String slug, int number) {
		load();
		String raw = state.getProperty(key(slug, number) + ".verdict");
		if (raw == null)
			return Optional.empty();
		try {
			return Optional.of(Verdict.valueOf(raw));
		}
		catch (IllegalArgumentException e) {
			return Optional.empty();
		}
	}

	/**
	 * Records an answered pull request. Written through immediately, so an interrupted
	 * pass does not re-verify everything it had already done.
	 */
	public synchronized void record(String slug, int number, String head, Verdict verdict) {
		load();
		if (head == null)
			return;
		state.setProperty(key(slug, number) + ".head", head);
		state.setProperty(key(slug, number) + ".verdict", verdict.name());
		store();
	}

	private void load() {
		if (loaded)
			return;
		loaded = true;
		Path file = path();
		if (!Files.isRegularFile(file))
			return;
		try (Reader r = Files.newBufferedReader(file)) {
			state.load(r);
		}
		catch (IOException | IllegalArgumentException e) {
			// IllegalArgumentException is not a slip: Properties.load throws it, not an
			// IOException, for a malformed \\uXXXX escape. Uncaught it would end the
			// whole
			// pass over a file this application can simply rebuild.
			log.warn("Could not read {}; every pull request will be re-verified: {}", file, e.getMessage());
			state.clear();
		}
	}

	private void store() {
		Path file = path();
		try {
			Files.createDirectories(file.getParent());
			try (Writer w = Files.newBufferedWriter(file)) {
				state.store(w, "advisor-verify: last commit verified per pull request");
			}
		}
		catch (IOException e) {
			log.warn("Could not write {}: {}", file, e.getMessage());
		}
	}

	private Path path() {
		return props.workspace().resolve(FILE_NAME);
	}

	private static String key(String slug, int number) {
		return slug + "#" + number;
	}

}

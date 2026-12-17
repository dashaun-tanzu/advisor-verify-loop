package dev.dashaun.advisor.verifyloop.build;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;

/**
 * What {@code mvn clean verify} produced.
 *
 * @param jar the executable Spring Boot jar, absent when the build failed or produced
 * none
 * @param javaVersion the Java release the jar's bytecode requires
 * @param output the tail of the build log, for the pull request comment when it failed
 */
public record BuildOutcome(boolean succeeded, Optional<Path> jar, Optional<Integer> javaVersion, String output,
		Duration elapsed) {

	public static BuildOutcome failed(String output, Duration elapsed) {
		return new BuildOutcome(false, Optional.empty(), Optional.empty(), output, elapsed);
	}

}

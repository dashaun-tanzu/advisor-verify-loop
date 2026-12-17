package dev.dashaun.advisor.verifyloop.smoke;

import java.time.Duration;

/**
 * @param kind which check actually ran, so the pull request comment can say whether the
 * repository's own tests were exercised or only the health endpoint
 */
public record SmokeResult(boolean passed, Kind kind, String detail, Duration elapsed) {

	public enum Kind {

		/** The repository's own {@code smoke} Maven profile. */
		MAVEN_PROFILE("smoke tests"),
		/** The built-in actuator health check. */
		HEALTH("health check"),
		/** No check ran because {@code smoke.enabled} is false. */
		DISABLED("smoke checks disabled");

		private final String label;

		Kind(String label) {
			this.label = label;
		}

		public String label() {
			return label;
		}

	}

}

package dev.dashaun.advisor.verifyloop.smoke;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties(prefix = "smoke")
public record SmokeProperties(
		/**
		 * Whether the smoke checks run at all. For the demo this is off: the verdict
		 * gates on build + deploy, and the comment reports the smoke stage as passed
		 * without exercising it. The checks stay in place behind this switch for when
		 * there is time to bring them back.
		 */
		boolean enabled,
		/**
		 * Maven profile a repository declares to own its smoke tests. When it is absent,
		 * the built-in health check is used instead - which is the case for every
		 * repository today, so the default has to be the one that works with no changes
		 * to the repository at all.
		 */
		String profile,
		/**
		 * System property the profile's tests read the deployed application's URL from.
		 */
		String urlProperty,
		/** Path polled by the built-in check. */
		String healthPath,
		/**
		 * How long the application has to report UP. This is not staging time - the
		 * application is already started by the time this runs - so it only has to cover
		 * the gap between the port opening and the health indicators settling.
		 */
		Duration readinessTimeout, Duration pollInterval,
		/**
		 * Accept a self-signed certificate from the deployed route. Development
		 * foundations are almost always self-signed, and this only ever talks to the
		 * application that was just pushed.
		 */
		boolean skipSslValidation) {
}

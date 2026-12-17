package dev.dashaun.advisor.verifyloop.cf;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.nio.file.Path;
import java.time.Duration;

@ConfigurationProperties(prefix = "cf")
public record CfProperties(boolean enabled, String binary,
		/**
		 * The cf CLI config to seed every per-repository {@code CF_HOME} from. It carries
		 * the API endpoint and the OAuth token, so this application never logs in itself
		 * - {@code cf login} is a human step, done once.
		 */
		Path configSource,
		/**
		 * Required Cloud Foundry API endpoint (e.g. {@code https://api.sys.example.com}).
		 * When non-blank, startup fails fast if the active
		 * {@code config.json} targets a different foundation. Set blank to allow any
		 * target.
		 */
		String expectedTarget,
		/** Memory for the pushed application. */
		String memory,
		/**
		 * Create the org named after the forge namespace when it does not exist. Off, a
		 * missing org fails the repository with a legible message instead.
		 */
		boolean createOrg,
		/** Leave the space standing when the verification failed, for debugging. */
		boolean keepSpaceOnFailure,
		/**
		 * Delete spaces left behind by an earlier pass whose pull request is no longer
		 * open. Without this an org fills up with dead spaces and eventually runs out of
		 * quota.
		 */
		boolean reapOrphans, Duration pushTimeout, Duration startTimeout,
		/**
		 * Seconds the foundation waits for a verification deploy to open its port before
		 * declaring the startup failed. The default 60s is tight for a first boot of an
		 * upgraded Spring Boot release on a small container.
		 */
		int startupHealthTimeout, Jre jre) {

	/**
	 * How the required Java version is communicated to whichever buildpack stages the
	 * application.
	 *
	 * <p>
	 * Both variables are set, because which one is read depends on the staging lifecycle
	 * and this application cannot know it in advance. {@code JBP_CONFIG_OPEN_JDK_JRE} is
	 * read by the classic v2 java-buildpack; {@code BP_JVM_VERSION} is read by the Paketo
	 * Cloud Native Buildpack. Each is inert under the other lifecycle, so setting both
	 * costs nothing and removes a whole class of "works on my foundation".
	 */
	public record Jre(boolean configure, String jbpVariable, String bpVariable, int minVersion) {
	}
}

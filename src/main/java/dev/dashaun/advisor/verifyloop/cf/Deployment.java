package dev.dashaun.advisor.verifyloop.cf;

import java.util.Optional;

/**
 * A running application on Cloud Foundry, or the reason it is not running.
 *
 * @param route the hostname the application answers on, without a scheme
 * @param diagnostics recent application log output, populated only on failure
 * @param dropletGuid the staged droplet GUID when available, used to promote directly to
 * production without re-staging
 */
public record Deployment(boolean started, String org, String space, String app, Optional<String> route,
		String diagnostics, Optional<String> dropletGuid) {

	public Deployment(boolean started, String org, String space, String app, Optional<String> route,
			String diagnostics) {
		this(started, org, space, app, route, diagnostics, Optional.empty());
	}

	public static Deployment failed(String org, String space, String app, String diagnostics) {
		return new Deployment(false, org, space, app, Optional.empty(), diagnostics, Optional.empty());
	}

	public String url() {
		return route.map(r -> "https://" + r).orElse("");
	}

}

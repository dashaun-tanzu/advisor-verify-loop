package dev.dashaun.advisor.verifyloop.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Where a merged pull request goes.
 *
 * <p>
 * The test spaces are disposable and named after the branch; production is the one
 * fixed place the fleet lives. The app name is the repository name, so the repository's
 * own {@code manifest.yml} keeps supplying the route, health check and memory - the
 * deploy replaces the jar and the JRE, nothing else.
 *
 * @param enabled      whether the loop deploys to production at all
 * @param org          the production org
 * @param space        the production space
 * @param startTimeout how long to wait for the pushed app to come healthy
 */
@ConfigurationProperties(prefix = "prod")
public record ProdProperties(boolean enabled, String org, String space, Duration startTimeout) {
}

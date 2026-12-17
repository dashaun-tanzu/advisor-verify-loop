package dev.dashaun.advisor.verifyloop.forge;

/**
 * One namespace to crawl: a GitHub organization or a GitLab group. Its name is also the
 * Cloud Foundry org that its repositories deploy into.
 */
public record Target(Forge forge, String namespace) {

	public Target {
		namespace = namespace == null ? "" : namespace.trim();
	}

	@Override
	public String toString() {
		return forge.name().toLowerCase() + ":" + namespace;
	}
}

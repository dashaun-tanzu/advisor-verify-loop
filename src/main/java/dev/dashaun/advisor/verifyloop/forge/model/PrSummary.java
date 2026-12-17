package dev.dashaun.advisor.verifyloop.forge.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.Instant;

/**
 * An open bot pull request, plus the commit at its head.
 *
 * <p>
 * {@code headSha} is what makes a re-run cheap and a verdict honest: it is the key
 * {@link dev.dashaun.advisor.verifyloop.verify.VerifyState} remembers, and the commit any
 * status check is attached to. A pull request whose head has not moved has already been
 * answered.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record PrSummary(int number, String title, String url, String headRefName, String headSha, String baseRefName,
		Instant createdAt, String state) {
}

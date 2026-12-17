package dev.dashaun.advisor.verifyloop.process;

import org.slf4j.Logger;

import java.time.Duration;
import java.util.function.Supplier;

/**
 * Retry with exponential backoff for the calls that fail transiently: a forge pushing
 * back "Internal Server Error" seconds after its repositories were recreated, a CLI
 * timing out against a busy API. Deliberately small - the caller decides what counts as
 * worth retrying by choosing what to wrap, and the last failure is rethrown so the
 * surrounding error handling sees the real reason.
 */
public final class Retry {

	private Retry() {
	}

	/**
	 * Runs {@code work} up to {@code attempts} times.
	 * @param initial the first backoff; it doubles each attempt
	 */
	public static <T> T withBackoff(int attempts, Duration initial, Supplier<T> work, String what, Logger log) {
		Duration backoff = initial;
		RuntimeException last = null;
		for (int attempt = 1; attempt <= attempts; attempt++) {
			try {
				return work.get();
			}
			catch (RuntimeException e) {
				last = e;
				log.warn("{} failed (attempt {}/{}): {}", what, attempt, attempts, e.getMessage());
				if (attempt < attempts) {
					try {
						Thread.sleep(backoff.toMillis());
					}
					catch (InterruptedException ie) {
						Thread.currentThread().interrupt();
						throw e;
					}
					backoff = backoff.multipliedBy(2);
				}
			}
		}
		throw last;
	}

}

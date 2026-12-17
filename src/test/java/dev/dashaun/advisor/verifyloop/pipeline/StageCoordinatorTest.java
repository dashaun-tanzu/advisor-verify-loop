package dev.dashaun.advisor.verifyloop.pipeline;

import dev.dashaun.advisor.verifyloop.config.LoopProperties;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class StageCoordinatorTest {

	@Test
	void local_and_cf_slots_are_independent_so_stages_overlap() throws Exception {
		StageCoordinator stages = new StageCoordinator(new LoopProperties(true, 1, 1, 1, "default"));
		try {
			CountDownLatch bothActive = new CountDownLatch(2);
			CountDownLatch release = new CountDownLatch(1);
			var cfTask = stages.submitAsync(() -> stages.withCfSlot(() -> {
				bothActive.countDown();
				await(release);
				return "cf";
			}));
			var localTask = stages.submitAsync(() -> stages.withLocalSlot(() -> {
				bothActive.countDown();
				await(release);
				return "local";
			}));

			assertThat(bothActive.await(5, TimeUnit.SECONDS))
				.as("local slot should run concurrently while CF slot is occupied")
				.isTrue();
			release.countDown();
			assertThat(cfTask.join()).isEqualTo("cf");
			assertThat(localTask.join()).isEqualTo("local");
		}
		finally {
			stages.close();
		}
	}

	@Test
	void background_tasks_run_asynchronously_and_await_waits_for_completion() throws Exception {
		StageCoordinator stages = new StageCoordinator(new LoopProperties(true, 2, 0, 0, "default"));
		try {
			CountDownLatch started = new CountDownLatch(1);
			CountDownLatch gate = new CountDownLatch(1);
			AtomicBoolean finished = new AtomicBoolean(false);
			AtomicInteger count = new AtomicInteger();

			stages.submitBackground(() -> {
				started.countDown();
				await(gate);
				count.incrementAndGet();
				finished.set(true);
			});

			assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
			assertThat(finished).isFalse();
			gate.countDown();
			stages.awaitBackgroundTasks();
			assertThat(finished).isTrue();
			assertThat(count.get()).isEqualTo(1);
		}
		finally {
			stages.close();
		}
	}

	private static void await(CountDownLatch latch) {
		try {
			if (!latch.await(5, TimeUnit.SECONDS)) {
				throw new AssertionError("timed out waiting for latch");
			}
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new AssertionError(e);
		}
	}

}

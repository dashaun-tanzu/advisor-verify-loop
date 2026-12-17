package dev.dashaun.advisor.verifyloop.pipeline;

import dev.dashaun.advisor.verifyloop.config.LoopProperties;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;

/**
 * Decouples local CPU-bound work (Advisor and Maven builds) from remote Cloud Foundry
 * operations so repositories waiting on CF staging do not block other repositories from
 * running Advisor or building locally. Also coordinates asynchronous tasks (parallel CVE
 * scans and non-blocking space teardown).
 *
 * <p>
 * Deadlock discipline: callers never hold both a local permit and a CF permit at the same
 * time, and never hold a CF permit while waiting for an asynchronous task that may need a
 * local permit.
 */
@Component
public class StageCoordinator {

	private static final Logger log = LoggerFactory.getLogger(StageCoordinator.class);

	private final Semaphore localGate;

	private final Semaphore cfGate;

	private final ExecutorService executor;

	private final boolean async;

	private final Queue<CompletableFuture<Void>> backgroundTasks = new ConcurrentLinkedQueue<>();

	@Autowired
	public StageCoordinator(LoopProperties loop) {
		this(loop.effectiveLocalParallelism(), loop.effectiveCfParallelism(), true);
	}

	StageCoordinator(int localPermits, int cfPermits, boolean async) {
		this.localGate = new Semaphore(Math.max(1, localPermits));
		this.cfGate = new Semaphore(Math.max(1, cfPermits));
		this.async = async;
		this.executor = async ? Executors.newVirtualThreadPerTaskExecutor() : null;
	}

	/** Synchronous coordinator for unit tests that expect inline completion. */
	public static StageCoordinator direct() {
		return new StageCoordinator(Integer.MAX_VALUE, Integer.MAX_VALUE, false);
	}

	public <T> T withLocalSlot(Supplier<T> work) {
		return withPermit(localGate, work);
	}

	public void withLocalSlot(Runnable work) {
		withPermit(localGate, () -> {
			work.run();
			return null;
		});
	}

	public <T> T withCfSlot(Supplier<T> work) {
		return withPermit(cfGate, work);
	}

	public void withCfSlot(Runnable work) {
		withPermit(cfGate, () -> {
			work.run();
			return null;
		});
	}

	public <T> CompletableFuture<T> submitAsync(Supplier<T> work) {
		if (!async) {
			try {
				return CompletableFuture.completedFuture(work.get());
			}
			catch (Throwable t) {
				return CompletableFuture.failedFuture(t);
			}
		}
		return CompletableFuture.supplyAsync(work, executor);
	}

	/**
	 * Runs fire-and-forget cleanup (such as deleting a throwaway CF space) without
	 * holding up the repository worker. {@link #awaitBackgroundTasks()} waits for all
	 * submitted tasks before the pass ends.
	 */
	public CompletableFuture<Void> submitBackground(Runnable work) {
		if (!async) {
			work.run();
			return CompletableFuture.completedFuture(null);
		}
		CompletableFuture<Void> future = CompletableFuture.runAsync(() -> {
			try {
				work.run();
			}
			catch (RuntimeException e) {
				log.warn("background task failed", e);
			}
		}, executor);
		backgroundTasks.add(future);
		return future;
	}

	/** Waits until every background task submitted so far has finished. */
	public void awaitBackgroundTasks() {
		CompletableFuture<Void> next;
		while ((next = backgroundTasks.poll()) != null) {
			try {
				next.join();
			}
			catch (RuntimeException e) {
				log.warn("background task completed exceptionally", e);
			}
		}
	}

	private static <T> T withPermit(Semaphore gate, Supplier<T> work) {
		try {
			gate.acquire();
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("Interrupted waiting for pipeline stage slot", e);
		}
		try {
			return work.get();
		}
		finally {
			gate.release();
		}
	}

	@PreDestroy
	public void close() {
		if (executor != null) {
			executor.shutdown();
		}
	}

}

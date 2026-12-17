package dev.dashaun.advisor.verifyloop.ui;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.PrintStream;
import java.util.EnumMap;
import java.util.Map;

/**
 * The entire user-facing UI: one line per activity, {@code Org/Repo - activity - status}.
 * Nothing else is printed, so a long crawl stays readable.
 */
@Component
public class ActivityReporter {

	private static final int REPO_W = 52;

	private static final int ACTIVITY_W = 20;

	private final PrintStream out;

	private final MeterRegistry meters;

	private final Map<Status, Integer> counts = new EnumMap<>(Status.class);

	private boolean headerPrinted;

	public ActivityReporter() {
		this(System.out, new SimpleMeterRegistry());
	}

	public ActivityReporter(PrintStream out) {
		this(out, new SimpleMeterRegistry());
	}

	@Autowired
	public ActivityReporter(MeterRegistry meters) {
		this(System.out, meters);
	}

	public ActivityReporter(PrintStream out, MeterRegistry meters) {
		this.out = out;
		this.meters = meters;
	}

	public synchronized void report(String repo, String activity, Status status) {
		counts.merge(status, 1, Integer::sum);
		meters.counter("advisor.loop.activities", "activity", activity, "outcome", status.label()).increment();
		printRow(repo, activity, status.label());
	}

	private void printRow(String repo, String activity, String last) {
		if (!headerPrinted) {
			out.printf("%-" + REPO_W + "s %-" + ACTIVITY_W + "s %s%n", "ORG/REPO", "ACTIVITY", "STATUS");
			out.printf("%-" + REPO_W + "s %-" + ACTIVITY_W + "s %s%n", "-".repeat(REPO_W), "-".repeat(ACTIVITY_W),
					"------");
			headerPrinted = true;
		}
		out.printf("%-" + REPO_W + "s %-" + ACTIVITY_W + "s %s%n", clip(repo, REPO_W), clip(activity, ACTIVITY_W),
				last);
		out.flush();
	}

	public void success(String repo, String activity) {
		report(repo, activity, Status.SUCCESS);
	}

	public void fail(String repo, String activity) {
		report(repo, activity, Status.FAIL);
	}

	public void skip(String repo, String activity) {
		report(repo, activity, Status.SKIP);
	}

	/**
	 * Prints a row whose last column carries a measurement instead of a status.
	 *
	 * <p>
	 * The table's shape is unchanged - it is still {@code Org/Repo - activity - <last
	 * column>} - but a measurement row is neither a success nor a failure, so it is
	 * deliberately left out of the success/fail/skip tallies.
	 */
	public synchronized void detail(String repo, String activity, String text) {
		printRow(repo, activity, text);
	}

	/**
	 * A line printed once, after the summary.
	 */
	public synchronized void footer(String line) {
		out.println(line);
		out.flush();
	}

	public synchronized int count(Status s) {
		return counts.getOrDefault(s, 0);
	}

	public synchronized void summary() {
		if (!headerPrinted) {
			out.println("No activity: no open [AdvisorBot] pull requests were found.");
			out.flush();
			return;
		}
		out.printf("%n%d success, %d fail, %d skip%n", count(Status.SUCCESS), count(Status.FAIL), count(Status.SKIP));
		out.flush();
	}

	private static String clip(String s, int width) {
		if (s == null)
			return "";
		return s.length() <= width ? s : s.substring(0, width - 1) + "…";
	}

}

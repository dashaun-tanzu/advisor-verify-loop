package dev.dashaun.advisor.verifyloop.advisor;

import dev.dashaun.advisor.verifyloop.process.CommandResult;

import java.util.List;
import java.util.Optional;

public record AdvisorRunResult(AdvisorOutcome outcome, CommandResult command, List<String> errorContents,
		Optional<List<String>> reportedMissingMappings, BuildConfigStatus buildConfigStatus, int reportedSteps) {

	public AdvisorRunResult(AdvisorOutcome outcome, CommandResult command, List<String> errorContents) {
		this(outcome, command, errorContents, Optional.empty(), BuildConfigStatus.NONE, 0);
	}

	public AdvisorRunResult(AdvisorOutcome outcome, CommandResult command, List<String> errorContents,
			Optional<List<String>> reportedMissingMappings) {
		this(outcome, command, errorContents, reportedMissingMappings, BuildConfigStatus.NONE, 0);
	}

	public AdvisorRunResult(AdvisorOutcome outcome, CommandResult command, List<String> errorContents,
			Optional<List<String>> reportedMissingMappings, int reportedSteps) {
		this(outcome, command, errorContents, reportedMissingMappings, BuildConfigStatus.NONE, reportedSteps);
	}

	public AdvisorRunResult withBuildConfigStatus(BuildConfigStatus status) {
		return new AdvisorRunResult(outcome, command, errorContents, reportedMissingMappings, status, reportedSteps);
	}

	public boolean ok() {
		return outcome == AdvisorOutcome.OK;
	}

	public boolean errored() {
		return outcome == AdvisorOutcome.ERRORED;
	}

	public boolean noUpgrade() {
		return outcome == AdvisorOutcome.NO_UPGRADE_AVAILABLE;
	}

	public boolean blocked() {
		return outcome == AdvisorOutcome.BLOCKED;
	}

	/** Error file contents plus the raw command output, for classification. */
	public String diagnosticText() {
		StringBuilder sb = new StringBuilder();
		for (String c : errorContents) {
			if (c != null)
				sb.append(c).append('\n');
		}
		if (command != null)
			sb.append(command.combined());
		return sb.toString();
	}
}

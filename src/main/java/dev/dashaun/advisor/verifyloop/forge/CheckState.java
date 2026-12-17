package dev.dashaun.advisor.verifyloop.forge;

/**
 * The verdict as a commit status. Each forge spells these differently, so the mapping
 * lives with the client that posts it.
 */
public enum CheckState {

	PENDING, SUCCESS, FAILURE

}

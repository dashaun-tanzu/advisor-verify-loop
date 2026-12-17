package dev.dashaun.advisor.verifyloop.cf;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SpaceNamerTest {

	@Test
	void the_branch_suffix_and_the_repository_name_together_make_the_space() {
		assertThat(SpaceNamer.forBranch("dashaun-demo/spring-petclinic", "advisorbot/upgrade-20260827-201203"))
			.isEqualTo("ring-petclinic-upgrade-20260827-201203");
	}

	@Test
	void the_cf_org_is_the_forge_namespace_verbatim() {
		assertThat(SpaceNamer.orgFor("dashaun-demo/spring-petclinic")).isEqualTo("dashaun-demo");
	}

	@Test
	void a_slug_without_a_namespace_has_no_org() {
		assertThatThrownBy(() -> SpaceNamer.orgFor("spring-petclinic")).isInstanceOf(IllegalArgumentException.class);
	}

	/**
	 * The reason the repository name is in the space name at all: advisor-loop stamps its
	 * branches to the second, so two repositories can share a branch name exactly.
	 */
	@Test
	void two_repositories_branched_in_the_same_second_do_not_collide() {
		String one = SpaceNamer.forBranch("dashaun-demo/spring-petclinic", "advisorbot/patch-20260827-201203");
		String two = SpaceNamer.forBranch("dashaun-demo/spring-cloud-vault-demo", "advisorbot/patch-20260827-201203");
		assertThat(one).isNotEqualTo(two);
	}

	@Test
	void dots_and_underscores_become_dashes() {
		assertThat(SpaceNamer.forBranch("dashaun-live/xyz.gofastforever.account", "advisorbot/patch-1"))
			.isEqualTo("xyz-gofastforever-account-patch-1");
	}

	@Test
	void runs_of_illegal_characters_collapse_into_one_dash() {
		assertThat(SpaceNamer.forBranch("org/a...b", "advisorbot/patch-1")).isEqualTo("a-b-patch-1");
	}

	@Test
	void an_over_long_name_is_trimmed_from_the_front_so_the_timestamp_survives() {
		String name = SpaceNamer.forBranch("org/" + "a".repeat(60), "advisorbot/upgrade-20260827-201203");
		assertThat(name).hasSizeLessThanOrEqualTo(SpaceNamer.MAX_LENGTH)
			.endsWith("upgrade-20260827-201203")
			.doesNotStartWith("-");
	}

	@Test
	void a_branch_with_no_prefix_still_names_a_space() {
		assertThat(SpaceNamer.forBranch("org/repo", "main")).isEqualTo("repo-main");
	}

}

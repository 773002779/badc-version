package com.sf.release.infra.repo;

import com.sf.release.infra.repo.AppUserRepository.UserBrief;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The active-user directory behind the matrix picker: 工号前缀 or 姓名模糊, LIKE metacharacters
 * matched literally, inactive users never returned, blank keyword = empty answer.
 */
@SpringBootTest
@ActiveProfiles("test")
class AppUserRepositoryTest {

    @Autowired AppUserRepository users;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void cleanFixtures() {
        jdbc.update("DELETE FROM app_user");
    }

    @Test
    void keyword_matches_the_id_prefix_or_the_name_substring_in_id_order() {
        givenUser("01388007", "张三", "ACTIVE");
        givenUser("01388008", "李四", "ACTIVE");
        givenUser("01234567", "张伟", "ACTIVE");

        assertThat(users.search("0138800"))
            .as("a numeric fragment is a 工号 prefix")
            .extracting(UserBrief::id)
            .containsExactly("01388007", "01388008");
        assertThat(users.search("张"))
            .as("a Chinese fragment is a 姓名 substring, ordered by id")
            .extracting(UserBrief::id)
            .containsExactly("01234567", "01388007");
        assertThat(users.search("  张  "))
            .as("the keyword is trimmed")
            .extracting(UserBrief::id)
            .containsExactly("01234567", "01388007");
    }

    @Test
    void like_metacharacters_in_the_keyword_match_literally() {
        givenUser("u-1", "张_三", "ACTIVE");
        givenUser("u-2", "张X三", "ACTIVE");
        givenUser("u-3", "100%保证", "ACTIVE");
        givenUser("u-4", "100X保证", "ACTIVE");

        assertThat(users.search("张_"))
            .as("_ is escaped, so it does not match an arbitrary character")
            .extracting(UserBrief::id)
            .containsExactly("u-1");
        assertThat(users.search("100%"))
            .as("% is escaped, so it is not a wildcard")
            .extracting(UserBrief::id)
            .containsExactly("u-3");
    }

    @Test
    void inactive_users_are_never_returned() {
        givenUser("09999999", "张停用", "INACTIVE");
        givenUser("01388007", "张三", "ACTIVE");

        assertThat(users.search("张")).extracting(UserBrief::id).containsExactly("01388007");
        assertThat(users.search("0999")).isEmpty();
    }

    @Test
    void a_blank_keyword_returns_an_empty_list_instead_of_the_directory() {
        givenUser("01388007", "张三", "ACTIVE");

        assertThat(users.search(null)).isEmpty();
        assertThat(users.search("")).isEmpty();
        assertThat(users.search("   ")).isEmpty();
    }

    @Test
    void the_answer_is_capped_at_twenty_rows() {
        for (int i = 0; i < 25; i++) {
            givenUser(String.format("u-%02d", i), "成员" + i, "ACTIVE");
        }

        List<UserBrief> answer = users.search("u-");

        assertThat(answer).hasSize(AppUserRepository.SEARCH_LIMIT);
        assertThat(answer.get(0).id()).isEqualTo("u-00");
        assertThat(answer.get(19).id()).isEqualTo("u-19");
    }

    @Test
    void names_by_ids_returns_the_display_names_and_omits_missing_ids() {
        givenUser("01388007", "张三", "ACTIVE");
        givenUser("01388008", "李四", "INACTIVE");

        Map<String, String> names = users.namesByIds(List.of("01388007", "01388008", "missing"));

        assertThat(names)
            .as("the matrix decorates a row even when the directory entry is inactive")
            .containsEntry("01388007", "张三")
            .containsEntry("01388008", "李四")
            .doesNotContainKey("missing");
        assertThat(users.namesByIds(List.of())).isEmpty();
    }

    private void givenUser(String id, String name, String status) {
        jdbc.update("INSERT INTO app_user (id, name, status, created_at) VALUES (?, ?, ?, NOW(3))",
            id, name, status);
    }
}

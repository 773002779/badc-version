package com.sf.release.matrix;

import com.sf.release.application.SubsystemMatrixService;
import com.sf.release.application.SubsystemMatrixService.MatrixRow;
import com.sf.release.application.SubsystemMatrixService.Row;
import com.sf.release.application.SubsystemMatrixService.UserBriefView;
import com.sf.release.application.SubsystemMatrixService.UserMatrixRow;
import com.sf.release.common.BizError;
import com.sf.release.common.BizException;
import com.sf.release.domain.matrix.SubsystemRole;
import com.sf.release.infra.security.TestUserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The duty-matrix use cases (slice ③): the nine-role view, whole-set replacement, the
 * single-PRIMARY_OPS rule, member/role validation, the audit row, the data scope and the "which
 * systems does this person serve on" query.
 *
 * <p>Every test seeds its own rows against the real test schema; the current caller is installed
 * through {@link TestUserContext} because the service (not the HTTP interceptor) owns the scope
 * guard. The default caller is unrestricted; the scope test narrows it explicitly.
 */
@SpringBootTest
@ActiveProfiles("test")
class SubsystemMatrixServiceTest {

    private static final String CALLER = "mx-admin";

    @Autowired SubsystemMatrixService matrix;
    @Autowired JdbcTemplate jdbc;

    private long alpha;

    @BeforeEach
    void cleanFixtures() {
        jdbc.update("DELETE FROM audit_log");
        jdbc.update("DELETE FROM subsystem_role");
        jdbc.update("DELETE FROM deploy_unit");
        jdbc.update("DELETE FROM subsystem");
        jdbc.update("DELETE FROM app_user");
        TestUserContext.as(CALLER, Set.of("ADMIN"), Set.of());
        alpha = givenSubsystem("MX-ALPHA");
    }

    @AfterEach
    void clearUser() {
        TestUserContext.clear();
    }

    // ------------------------------------------------------------------ view

    @Test
    void view_lists_the_nine_role_order_with_member_names_and_labels() {
        givenUser("u-pm", "项管甲", "ACTIVE");
        givenUser("u-dev", "研发乙", "ACTIVE");
        givenUser("u-primary", "主运维丙", "ACTIVE");
        givenRow(alpha, "u-primary", SubsystemRole.PRIMARY_OPS);
        givenRow(alpha, "u-dev", SubsystemRole.DEV);
        givenRow(alpha, "u-pm", SubsystemRole.PM);
        givenRow(alpha, "u-dev", SubsystemRole.TEST);

        List<MatrixRow> rows = matrix.view(alpha);

        assertThat(rows).extracting(MatrixRow::role)
            .as("the mapper orders by the nine-role spec")
            .containsExactly("PM", "DEV", "TEST", "PRIMARY_OPS");
        assertThat(rows).extracting(MatrixRow::roleLabel)
            .containsExactly("项管", "研发", "测试", "主运维");
        assertThat(rows).extracting(MatrixRow::userName)
            .containsExactly("项管甲", "研发乙", "研发乙", "主运维丙");
        assertThat(rows).extracting(MatrixRow::userId)
            .containsExactly("u-pm", "u-dev", "u-dev", "u-primary");
    }

    @Test
    void view_of_an_unknown_subsystem_is_a_40000() {
        assertThatThrownBy(() -> matrix.view(424242L))
            .isInstanceOfSatisfying(BizException.class,
                ex -> assertThat(ex.getError()).isEqualTo(BizError.PARAM_INVALID));
    }

    @Test
    void view_skips_an_unparseable_role_row_instead_of_failing_the_page() {
        givenUser("u-dev", "研发乙", "ACTIVE");
        givenUser("u-dirty", "脏数据", "ACTIVE");
        givenRow(alpha, "u-dev", SubsystemRole.DEV);
        givenRawRow(alpha, "u-dirty", "NOT_A_ROLE");

        assertThat(matrix.view(alpha)).extracting(MatrixRow::role).containsExactly("DEV");
    }

    @Test
    void view_of_an_all_dirty_matrix_reads_as_empty() {
        givenUser("u-dirty", "脏数据", "ACTIVE");
        givenRawRow(alpha, "u-dirty", "NOT_A_ROLE");

        assertThat(matrix.view(alpha)).isEmpty();
    }

    // ------------------------------------------------------------------ save

    @Test
    void save_replaces_the_whole_matrix() {
        givenUser("u-old", "旧项管", "ACTIVE");
        givenUser("u-dev", "研发乙", "ACTIVE");
        givenUser("u-test", "测试丁", "ACTIVE");
        givenRow(alpha, "u-old", SubsystemRole.PM);
        long beta = givenSubsystem("MX-BETA");
        givenRow(beta, "u-old", SubsystemRole.PM);

        List<MatrixRow> saved = matrix.save(alpha,
            List.of(new Row("DEV", "u-dev"), new Row(" test ", "u-test")));

        assertThat(saved).extracting(MatrixRow::role).containsExactly("DEV", "TEST");
        assertThat(saved).extracting(MatrixRow::userName).containsExactly("研发乙", "测试丁");
        assertThat(matrix.view(alpha)).extracting(MatrixRow::userId)
            .as("the previous PM row is gone")
            .containsExactly("u-dev", "u-test");
        assertThat(matrix.view(beta)).extracting(MatrixRow::userId)
            .as("another subsystem's matrix is untouched")
            .containsExactly("u-old");
    }

    @Test
    void save_with_an_empty_set_clears_the_matrix() {
        givenUser("u-old", "旧项管", "ACTIVE");
        givenRow(alpha, "u-old", SubsystemRole.PM);

        assertThat(matrix.save(alpha, List.of())).isEmpty();
        assertThat(matrix.view(alpha)).isEmpty();
    }

    @Test
    void two_primary_ops_holders_are_rejected_and_the_previous_matrix_stands() {
        givenUser("u-old", "旧项管", "ACTIVE");
        givenUser("u-p1", "主运维一", "ACTIVE");
        givenUser("u-p2", "主运维二", "ACTIVE");
        givenRow(alpha, "u-old", SubsystemRole.PM);

        assertThatThrownBy(() -> matrix.save(alpha, List.of(
                new Row("PRIMARY_OPS", "u-p1"), new Row("PRIMARY_OPS", "u-p2"))))
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.CONFLICT);
                assertThat(ex.getMessage()).contains("主运维").contains("至多");
                assertThat(payload(ex)).containsEntry("count", 2);
            });
        assertThat(matrix.view(alpha)).extracting(MatrixRow::userId).containsExactly("u-old");
    }

    @Test
    void an_unknown_role_is_rejected_and_the_previous_matrix_stands() {
        givenUser("u-old", "旧项管", "ACTIVE");
        givenRow(alpha, "u-old", SubsystemRole.PM);

        assertThatThrownBy(() -> matrix.save(alpha, List.of(new Row("BOSS", "u-old"))))
            .isInstanceOfSatisfying(BizException.class,
                ex -> assertThat(ex.getError()).isEqualTo(BizError.PARAM_INVALID));
        assertThat(matrix.view(alpha)).extracting(MatrixRow::userId).containsExactly("u-old");
    }

    @Test
    void an_inactive_or_unknown_member_is_rejected_and_the_previous_matrix_stands() {
        givenUser("u-old", "旧项管", "ACTIVE");
        givenUser("u-off", "离职者", "INACTIVE");
        givenRow(alpha, "u-old", SubsystemRole.PM);

        assertThatThrownBy(() -> matrix.save(alpha, List.of(new Row("DEV", "u-off"))))
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.PARAM_INVALID);
                assertThat(ex.getMessage()).contains("不存在或已停用");
            });
        assertThatThrownBy(() -> matrix.save(alpha, List.of(new Row("DEV", "u-ghost"))))
            .isInstanceOf(BizException.class);
        assertThat(matrix.view(alpha)).extracting(MatrixRow::userId).containsExactly("u-old");
    }

    @Test
    void a_duplicated_role_user_pair_is_rejected() {
        givenUser("u-dev", "研发乙", "ACTIVE");

        assertThatThrownBy(() -> matrix.save(alpha, List.of(
                new Row("DEV", "u-dev"), new Row("DEV", "u-dev"))))
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.PARAM_INVALID);
                assertThat(ex.getMessage()).contains("重复");
            });
    }

    @Test
    void the_same_work_id_in_another_case_is_a_duplicate_40000() {
        givenUser("u-dev", "研发乙", "ACTIVE");

        assertThatThrownBy(() -> matrix.save(alpha, List.of(
                new Row("DEV", "u-dev"), new Row("DEV", "U-DEV"))))
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.PARAM_INVALID);
                assertThat(ex.getMessage()).contains("重复");
            });
        assertThat(matrix.view(alpha)).as("a rejected save writes nothing").isEmpty();
    }

    @Test
    void a_null_row_set_is_a_40000_and_does_not_clear_the_matrix() {
        givenUser("u-old", "旧项管", "ACTIVE");
        givenRow(alpha, "u-old", SubsystemRole.PM);

        assertThatThrownBy(() -> matrix.save(alpha, null))
            .isInstanceOfSatisfying(BizException.class,
                ex -> assertThat(ex.getError()).isEqualTo(BizError.PARAM_INVALID));
        assertThat(matrix.view(alpha)).extracting(MatrixRow::userId).containsExactly("u-old");
    }

    @Test
    void view_and_save_of_a_subsystem_outside_the_data_scope_are_40009() {
        long unit = givenUnit(alpha, "mx-alpha-unit");
        long other = givenSubsystem("MX-OTHER");
        long otherUnit = givenUnit(other, "mx-other-unit");
        givenUser("u-dev", "研发乙", "ACTIVE");
        TestUserContext.scoped("mx-scoped", otherUnit);
        assertThat(unit).isPositive();

        assertThatThrownBy(() -> matrix.view(alpha))
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.FORBIDDEN);
                // The matrix names its own object; it must not borrow the window wording.
                assertThat(ex.getMessage()).contains("职责矩阵").doesNotContain("发布窗口");
            });
        assertThatThrownBy(() -> matrix.save(alpha, List.of(new Row("DEV", "u-dev"))))
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.FORBIDDEN);
                assertThat(ex.getMessage()).contains("职责矩阵").doesNotContain("发布窗口");
            });
    }

    @Test
    void a_scoped_caller_inside_the_subsystem_may_save() {
        long unit = givenUnit(alpha, "mx-alpha-unit");
        givenUser("u-dev", "研发乙", "ACTIVE");
        TestUserContext.scoped("mx-scoped", unit);

        assertThat(matrix.save(alpha, List.of(new Row("DEV", "u-dev"))))
            .extracting(MatrixRow::userId)
            .containsExactly("u-dev");
    }

    @Test
    void the_same_person_cannot_hold_a_development_and_an_operations_role() {
        givenUser("u-old", "旧项管", "ACTIVE");
        givenUser("u-both", "张全栈", "ACTIVE");
        givenRow(alpha, "u-old", SubsystemRole.PM);

        assertThatThrownBy(() -> matrix.save(alpha, List.of(
                new Row("DEV", "u-both"), new Row("PRIMARY_OPS", "u-both"))))
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.PARAM_INVALID);
                assertThat(ex.getMessage())
                    .contains("按 C20")
                    .contains("同一人在同一系统不能同时担任研发与运维角色");
                assertThat(payload(ex)).containsEntry("userId", "u-both");
                assertThat(rolesOf(ex)).containsExactly("DEV", "PRIMARY_OPS");
            });
        assertThat(matrix.view(alpha))
            .as("a rejected C20 save leaves the previous matrix untouched")
            .extracting(MatrixRow::userId).containsExactly("u-old");
    }

    @Test
    void the_reverse_operations_then_development_combination_is_also_rejected() {
        givenUser("u-both", "张全栈", "ACTIVE");

        assertThatThrownBy(() -> matrix.save(alpha, List.of(
                new Row("OPS_MASTER", "u-both"), new Row("DEV_LEAD", "u-both"))))
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.PARAM_INVALID);
                assertThat(ex.getMessage()).contains("研发与运维角色");
                assertThat(payload(ex)).containsEntry("userId", "u-both");
                assertThat(rolesOf(ex)).containsExactly("DEV_LEAD", "OPS_MASTER");
            });
        assertThat(matrix.view(alpha)).isEmpty();
    }

    @Test
    void different_people_may_hold_the_development_and_operations_roles() {
        givenUser("u-dev", "研发乙", "ACTIVE");
        givenUser("u-ops", "运维丙", "ACTIVE");

        List<MatrixRow> saved = matrix.save(alpha, List.of(
            new Row("DEV_LEAD", "u-dev"), new Row("OPS_LEAD", "u-ops")));

        assertThat(saved).extracting(MatrixRow::role).containsExactly("DEV_LEAD", "OPS_LEAD");
        assertThat(saved).extracting(MatrixRow::userId).containsExactly("u-dev", "u-ops");
    }

    @Test
    void a_development_and_a_non_operations_role_of_the_same_person_stay_allowed() {
        givenUser("u-dev", "研发乙", "ACTIVE");

        List<MatrixRow> saved = matrix.save(alpha,
            List.of(new Row("DEV", "u-dev"), new Row("TEST", "u-dev")));

        assertThat(saved).extracting(MatrixRow::role).containsExactly("DEV", "TEST");
    }

    @Test
    void save_writes_one_resource_update_audit_row_per_changed_role() {
        givenUser("u-old", "旧项管", "ACTIVE");
        givenUser("u-dev", "研发乙", "ACTIVE");
        givenUser("u-test", "测试丁", "ACTIVE");
        givenRow(alpha, "u-old", SubsystemRole.PM);

        matrix.save(alpha, List.of(new Row("DEV", "u-dev"), new Row("TEST", "u-test")));

        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT actor, action, object_type, object_id, object_label, before_json, after_json,"
                + " scope_subsystem_id FROM audit_log WHERE action = 'RESOURCE_UPDATE' ORDER BY id");
        assertThat(rows).as("PM removed, DEV added, TEST added: one row per changed role")
            .hasSize(3);
        assertThat(rows).allSatisfy(row -> {
            assertThat(row.get("actor")).isEqualTo(CALLER);
            assertThat(row.get("object_type")).isEqualTo("SUBSYSTEM");
            assertThat(row.get("object_id")).as("bare id, like subsystem updates")
                .isEqualTo(String.valueOf(alpha));
            assertThat(row.get("object_label")).isEqualTo("MX-ALPHA");
            assertThat(((Number) row.get("scope_subsystem_id")).longValue()).isEqualTo(alpha);
        });

        List<String> changes = rows.stream()
            .map(row -> row.get("before_json") + " -> " + row.get("after_json"))
            .toList();
        assertThat(changes).anySatisfy(change -> assertThat(change)
            .as("the removed PM row records only PM")
            .contains("\"PM\"").contains("u-old")
            .doesNotContain("DEV").doesNotContain("TEST"));
        assertThat(changes).anySatisfy(change -> assertThat(change)
            .as("the added DEV row records only DEV")
            .contains("\"DEV\"").contains("u-dev")
            .doesNotContain("\"PM\"").doesNotContain("TEST"));
        assertThat(changes).anySatisfy(change -> assertThat(change)
            .as("the added TEST row records only TEST")
            .contains("\"TEST\"").contains("u-test")
            .doesNotContain("\"PM\"").doesNotContain("DEV"));
    }

    // ------------------------------------------------------------------ by-user

    @Test
    void by_user_matches_a_work_id_prefix_a_name_substring_and_an_optional_role() {
        long beta = givenSubsystem("MX-BETA");
        givenUser("01388007", "张三", "ACTIVE");
        givenUser("01388008", "李四", "ACTIVE");
        givenUser("01234567", "张伟", "ACTIVE");
        givenRow(alpha, "01388007", SubsystemRole.DEV);
        givenRow(alpha, "01388008", SubsystemRole.TEST);
        givenRow(beta, "01388007", SubsystemRole.PM);
        givenRow(beta, "01234567", SubsystemRole.TEST);

        List<UserMatrixRow> byWorkId = matrix.byUser("0138800", null);
        assertThat(byWorkId).extracting(UserMatrixRow::subsystemId)
            .as("both holders of the 工号 prefix, ordered by subsystem")
            .containsExactly(alpha, alpha, beta);
        assertThat(byWorkId).extracting(UserMatrixRow::userId)
            .containsExactly("01388007", "01388008", "01388007");

        List<UserMatrixRow> byName = matrix.byUser("张", null);
        assertThat(byName)
            .extracting(UserMatrixRow::subsystemId, UserMatrixRow::role, UserMatrixRow::userId)
            .containsExactly(
                org.assertj.core.groups.Tuple.tuple(alpha, "DEV", "01388007"),
                org.assertj.core.groups.Tuple.tuple(beta, "PM", "01388007"),
                org.assertj.core.groups.Tuple.tuple(beta, "TEST", "01234567"));
        assertThat(byName).extracting(UserMatrixRow::userName).doesNotContainNull();

        List<UserMatrixRow> pmOnly = matrix.byUser("0138800", "PM");
        assertThat(pmOnly).singleElement().satisfies(row -> {
            assertThat(row.subsystemId()).isEqualTo(beta);
            assertThat(row.subsystemName()).isEqualTo("MX-BETA");
            assertThat(row.roleLabel()).isEqualTo("项管");
            assertThat(row.userName()).isEqualTo("张三");
        });

        assertThatThrownBy(() -> matrix.byUser("0138800", "BOSS"))
            .as("an unknown role filter is a 40000")
            .isInstanceOfSatisfying(BizException.class,
                ex -> assertThat(ex.getError()).isEqualTo(BizError.PARAM_INVALID));
    }

    @Test
    void an_unknown_role_filter_is_a_40000_even_when_the_keyword_is_blank() {
        assertThatThrownBy(() -> matrix.byUser("", "BOSS"))
            .isInstanceOfSatisfying(BizException.class,
                ex -> assertThat(ex.getError()).isEqualTo(BizError.PARAM_INVALID));
    }

    @Test
    void a_blank_keyword_answers_no_systems() {
        givenUser("01388007", "张三", "ACTIVE");
        givenRow(alpha, "01388007", SubsystemRole.DEV);

        assertThat(matrix.byUser(null, null)).isEmpty();
        assertThat(matrix.byUser("   ", "DEV")).isEmpty();
    }

    @Test
    void by_user_finds_every_match_beyond_the_twenty_row_type_ahead() {
        for (int i = 1; i <= 21; i++) {
            String id = String.format("batch-%02d", i);
            givenUser(id, "批量同名", "ACTIVE");
            givenRow(alpha, id, SubsystemRole.DEV);
        }

        List<UserMatrixRow> rows = matrix.byUser("批量同名", null);

        assertThat(rows).as("the matrix is the candidate set, not the 20-row picker")
            .hasSize(21);
        assertThat(rows).extracting(UserMatrixRow::userId)
            .as("the 21st match is no longer silently dropped")
            .contains("batch-21");
    }

    @Test
    void by_user_is_capped_at_two_hundred_rows() {
        // The directory read is a protective, bounded lookup: a deliberately broad keyword must
        // not turn into an unbounded export of the whole matrix.
        for (int i = 1; i <= 205; i++) {
            String id = String.format("cap-%03d", i);
            givenUser(id, "上限同名", "ACTIVE");
            givenRow(alpha, id, SubsystemRole.DEV);
        }

        List<UserMatrixRow> rows = matrix.byUser("上限同名", null);

        assertThat(rows).as("at most 200 assignments per query").hasSize(200);
    }

    @Test
    void by_user_still_finds_a_deactivated_historical_member() {
        givenUser("u-off", "离职者", "INACTIVE");
        givenRow(alpha, "u-off", SubsystemRole.DEV);

        assertThat(matrix.byUser("离职", null)).singleElement().satisfies(row -> {
            assertThat(row.subsystemId()).isEqualTo(alpha);
            assertThat(row.userId()).isEqualTo("u-off");
            assertThat(row.userName()).isEqualTo("离职者");
        });
    }

    @Test
    void by_user_treats_like_metacharacters_literally() {
        givenUser("u-pct", "研发%甲", "ACTIVE");
        givenUser("u-plain", "研发乙", "ACTIVE");
        givenRow(alpha, "u-pct", SubsystemRole.DEV);
        givenRow(alpha, "u-plain", SubsystemRole.DEV);

        assertThat(matrix.byUser("%", null))
            .extracting(UserMatrixRow::userId)
            .as("a literal % must not match every name")
            .containsExactly("u-pct");
    }

    @Test
    void user_search_returns_the_active_matches_for_the_picker() {
        givenUser("01388007", "张三", "ACTIVE");
        givenUser("01234567", "张伟", "ACTIVE");
        givenUser("09999999", "张停用", "INACTIVE");

        assertThat(matrix.users("张")).extracting(UserBriefView::id)
            .containsExactly("01234567", "01388007");
        assertThat(matrix.users("0999")).isEmpty();
    }

    // ------------------------------------------------------------------ fixtures

    private long givenSubsystem(String name) {
        jdbc.update("INSERT INTO subsystem (name, owner_id, status, created_at, updated_at)"
            + " VALUES (?, 'mx-owner', 'ACTIVE', NOW(3), NOW(3))", name);
        Long id = jdbc.queryForObject("SELECT id FROM subsystem WHERE name = ?", Long.class, name);
        return id == null ? 0L : id;
    }

    private long givenUnit(long subsystemId, String name) {
        jdbc.update("INSERT INTO deploy_unit (subsystem_id, name, type, owner_id, status,"
                + " created_at, updated_at) VALUES (?, ?, 'UNIT', 'mx-owner', 'ACTIVE',"
                + " NOW(3), NOW(3))", subsystemId, name);
        Long id = jdbc.queryForObject("SELECT id FROM deploy_unit WHERE name = ?", Long.class, name);
        return id == null ? 0L : id;
    }

    private void givenUser(String id, String name, String status) {
        jdbc.update("INSERT INTO app_user (id, name, status, created_at) VALUES (?, ?, ?, NOW(3))",
            id, name, status);
    }

    private void givenRow(long subsystemId, String userId, SubsystemRole role) {
        jdbc.update("INSERT INTO subsystem_role (subsystem_id, user_id, role) VALUES (?, ?, ?)",
            subsystemId, userId, role.name());
    }

    /** A deliberately corrupt persisted role, to prove the read side tolerates broken data. */
    private void givenRawRow(long subsystemId, String userId, String role) {
        jdbc.update("INSERT INTO subsystem_role (subsystem_id, user_id, role) VALUES (?, ?, ?)",
            subsystemId, userId, role);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> payload(BizException ex) {
        assertThat(ex.getPayload()).isInstanceOf(Map.class);
        return (Map<String, Object>) ex.getPayload();
    }

    @SuppressWarnings("unchecked")
    private static List<String> rolesOf(BizException ex) {
        return (List<String>) payload(ex).get("roles");
    }
}

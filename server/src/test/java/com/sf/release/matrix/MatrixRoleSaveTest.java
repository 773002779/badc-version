package com.sf.release.matrix;

import com.sf.release.application.SubsystemMatrixService;
import com.sf.release.application.SubsystemMatrixService.MatrixRow;
import com.sf.release.application.SubsystemMatrixService.Row;
import com.sf.release.common.BizError;
import com.sf.release.common.BizException;
import com.sf.release.common.security.Roles;
import com.sf.release.domain.matrix.SubsystemRole;
import com.sf.release.infra.security.TestUserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Per-role duty-matrix save (system workspace, task 3): the layered manager map saving one role at
 * a time, self handover, full-matrix validation of the resulting matrix, the no-op rule, the
 * per-role audit row and the {@code MATRIX_CHANGED} notification audience.
 *
 * <p>Every test seeds its own rows in the real test schema. The service tests install the caller
 * through {@link TestUserContext}; the one HTTP test goes through the real interceptor and the
 * {@code /api/v1/matrix/{subsystemId}/roles/{role}} endpoint.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class MatrixRoleSaveTest {

    private static final String USER_HEADER = "X-User-Id";

    @Autowired SubsystemMatrixService matrix;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;

    private long alpha;

    @BeforeEach
    void cleanFixtures() {
        jdbc.update("DELETE FROM notification");
        jdbc.update("DELETE FROM audit_log");
        jdbc.update("DELETE FROM subsystem_role");
        jdbc.update("DELETE FROM deploy_unit");
        jdbc.update("DELETE FROM subsystem");
        jdbc.update("DELETE FROM user_role");
        jdbc.update("DELETE FROM app_user");
        TestUserContext.clear();
        alpha = givenSubsystem("MRS-ALPHA");
    }

    @AfterEach
    void clearUser() {
        TestUserContext.clear();
    }

    // ------------------------------------------------------------------ managers

    @Test
    void each_manager_role_can_replace_its_target_role_and_other_rows_stay() {
        record Pair(SubsystemRole manager, SubsystemRole target) {
        }
        List<Pair> pairs = List.of(
            new Pair(SubsystemRole.PRIMARY_OPS, SubsystemRole.PM),
            new Pair(SubsystemRole.PRIMARY_OPS, SubsystemRole.DEV_LEAD),
            new Pair(SubsystemRole.PRIMARY_OPS, SubsystemRole.OPS_LEAD),
            new Pair(SubsystemRole.OPS_LEAD, SubsystemRole.OPS_MASTER),
            new Pair(SubsystemRole.OPS_MASTER, SubsystemRole.PRIMARY_OPS),
            new Pair(SubsystemRole.OPS_MASTER, SubsystemRole.BACKUP_OPS),
            new Pair(SubsystemRole.DEV_LEAD, SubsystemRole.PRODUCT),
            new Pair(SubsystemRole.DEV_LEAD, SubsystemRole.DEV),
            new Pair(SubsystemRole.DEV_LEAD, SubsystemRole.TEST));

        int i = 0;
        for (Pair pair : pairs) {
            long subsystem = givenSubsystem("MRS-MGR-" + (++i));
            String manager = "mgr-" + i;
            String newcomer = "new-" + i;
            String sentinel = "sent-" + i;
            SubsystemRole sentinelRole = pair.target() == SubsystemRole.PRODUCT
                ? SubsystemRole.PM : SubsystemRole.PRODUCT;
            givenUser(manager, "上级" + i);
            givenUser(newcomer, "新人" + i);
            givenUser(sentinel, "哨兵" + i);
            givenRow(subsystem, manager, pair.manager());
            givenRow(subsystem, sentinel, sentinelRole);
            login(manager);

            List<MatrixRow> saved = matrix.saveRole(subsystem, pair.target(), List.of(newcomer));

            assertThat(saved).extracting(MatrixRow::role)
                .as("the response is the complete matrix, not only the changed role")
                .contains(pair.manager().name(), sentinelRole.name(), pair.target().name());
            assertThat(roleUserIds(subsystem, pair.target()))
                .as("%s replaces %s", pair.manager(), pair.target())
                .containsExactly(newcomer);
            assertThat(roleUserIds(subsystem, pair.manager()))
                .as("the manager's own row is not part of the replacement")
                .containsExactly(manager);
            assertThat(roleUserIds(subsystem, sentinelRole))
                .as("an unrelated role is untouched")
                .containsExactly(sentinel);
        }
    }

    @Test
    void admin_can_replace_every_role() {
        int i = 0;
        for (SubsystemRole role : SubsystemRole.values()) {
            long subsystem = givenSubsystem("MRS-ADMIN-" + (++i));
            String newcomer = "admin-new-" + i;
            givenUser(newcomer, "管理员新人" + i);
            loginAdmin("mrs-admin-" + i);

            matrix.saveRole(subsystem, role, List.of(newcomer));

            assertThat(roleUserIds(subsystem, role)).containsExactly(newcomer);
        }
    }

    @Test
    void an_unrelated_caller_may_not_save_a_role() {
        givenUser("mrs-outsider", "路人");
        givenUser("mrs-someone", "某人");
        givenRow(alpha, "mrs-someone", SubsystemRole.PM);
        login("mrs-outsider");

        assertThatThrownBy(() -> matrix.saveRole(alpha, SubsystemRole.PM,
                List.of("mrs-outsider")))
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.FORBIDDEN);
                assertThat(ex.getMessage()).contains("职责角色");
            });
        assertThat(roleUserIds(alpha, SubsystemRole.PM)).containsExactly("mrs-someone");
    }

    // ------------------------------------------------------------------ self-appointment

    @Test
    void a_manager_cannot_add_themselves_to_a_role_they_do_not_hold() {
        givenUser("mrs-primary", "主运维");
        givenRow(alpha, "mrs-primary", SubsystemRole.PRIMARY_OPS);
        login("mrs-primary");

        assertThatThrownBy(() -> matrix.saveRole(alpha, SubsystemRole.OPS_LEAD,
                List.of("mrs-primary")))
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.PARAM_INVALID);
                assertThat(ex.getMessage()).contains("不能把自己新增");
            });
        assertThat(roleUserIds(alpha, SubsystemRole.OPS_LEAD))
            .as("the rejected self-appointment writes nothing")
            .isEmpty();
        assertThat(auditCount()).as("a rejected save writes no audit").isZero();
        assertThat(notificationCount()).as("a rejected save writes no notification").isZero();
    }

    @Test
    void admin_cannot_add_themselves_to_a_role_they_do_not_hold() {
        loginAdmin("mrs-admin-self");

        assertThatThrownBy(() -> matrix.saveRole(alpha, SubsystemRole.PM,
                List.of("mrs-admin-self")))
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.PARAM_INVALID);
                assertThat(ex.getMessage()).contains("不能把自己新增");
            });
        assertThat(roleUserIds(alpha, SubsystemRole.PM)).isEmpty();
    }

    @Test
    void a_manager_may_still_add_another_user_to_a_role() {
        givenUser("mrs-primary", "主运维");
        givenUser("mrs-new-lead", "新运维经理");
        givenRow(alpha, "mrs-primary", SubsystemRole.PRIMARY_OPS);
        login("mrs-primary");

        matrix.saveRole(alpha, SubsystemRole.OPS_LEAD, List.of("mrs-new-lead"));

        assertThat(roleUserIds(alpha, SubsystemRole.OPS_LEAD)).containsExactly("mrs-new-lead");
        assertThat(roleUserIds(alpha, SubsystemRole.PRIMARY_OPS)).containsExactly("mrs-primary");
    }

    @Test
    void a_manager_who_already_holds_the_role_may_keep_themselves() {
        givenUser("mrs-both", "主运维兼经理");
        givenUser("mrs-new-lead", "另一位经理");
        givenRow(alpha, "mrs-both", SubsystemRole.PRIMARY_OPS);
        givenRow(alpha, "mrs-both", SubsystemRole.OPS_LEAD);
        login("mrs-both");

        matrix.saveRole(alpha, SubsystemRole.OPS_LEAD, List.of("mrs-both", "mrs-new-lead"));

        assertThat(roleUserIds(alpha, SubsystemRole.OPS_LEAD))
            .as("keeping an already-held seat is allowed; only a new self-appointment is not")
            .containsExactlyInAnyOrder("mrs-both", "mrs-new-lead");
    }

    // ------------------------------------------------------------------ self handover

    @Test
    void a_holder_hands_over_by_removing_self_and_keeping_the_other_holder() {
        givenUser("mrs-self", "本人");
        givenUser("mrs-other", "同角色");
        givenUser("mrs-newcomer", "接班人");
        givenRow(alpha, "mrs-self", SubsystemRole.PM);
        givenRow(alpha, "mrs-other", SubsystemRole.PM);
        login("mrs-self");

        List<MatrixRow> saved = matrix.saveRole(alpha, SubsystemRole.PM,
            List.of("mrs-other", "mrs-newcomer"));

        assertThat(saved).extracting(MatrixRow::userId)
            .containsExactlyInAnyOrder("mrs-other", "mrs-newcomer");
        assertThat(roleUserIds(alpha, SubsystemRole.PM))
            .containsExactlyInAnyOrder("mrs-other", "mrs-newcomer")
            .doesNotContain("mrs-self");
    }

    @Test
    void a_single_holder_hands_the_role_over_to_a_newcomer() {
        givenUser("mrs-self", "本人");
        givenUser("mrs-newcomer", "接班人");
        givenRow(alpha, "mrs-self", SubsystemRole.PM);
        login("mrs-self");

        List<MatrixRow> saved = matrix.saveRole(alpha, SubsystemRole.PM,
            List.of("mrs-newcomer"));

        assertThat(saved).extracting(MatrixRow::userId).containsExactly("mrs-newcomer");
        assertThat(roleUserIds(alpha, SubsystemRole.PM))
            .as("the only holder leaves and the newcomer takes the seat")
            .containsExactly("mrs-newcomer");
        assertThat(jdbc.queryForList("SELECT recipient FROM notification"
                + " WHERE event_key = 'MATRIX_CHANGED' AND channel = 'INAPP'", String.class))
            .as("the newcomer is notified; the actor is not")
            .containsExactly("mrs-newcomer");
    }

    @Test
    void a_holder_may_not_keep_themselves_in_the_handover() {
        givenUser("mrs-self", "本人");
        givenUser("mrs-other", "同角色");
        givenUser("mrs-newcomer", "接班人");
        givenRow(alpha, "mrs-self", SubsystemRole.PM);
        givenRow(alpha, "mrs-other", SubsystemRole.PM);
        login("mrs-self");

        assertThatThrownBy(() -> matrix.saveRole(alpha, SubsystemRole.PM,
                List.of("mrs-other", "mrs-newcomer", "mrs-self")))
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.PARAM_INVALID);
                assertThat(ex.getMessage()).contains("需将自己移出");
            });
        assertThat(roleUserIds(alpha, SubsystemRole.PM))
            .containsExactlyInAnyOrder("mrs-self", "mrs-other");
    }

    @Test
    void a_holder_may_not_remove_another_current_holder() {
        givenUser("mrs-self", "本人");
        givenUser("mrs-other", "同角色");
        givenUser("mrs-newcomer", "接班人");
        givenRow(alpha, "mrs-self", SubsystemRole.PM);
        givenRow(alpha, "mrs-other", SubsystemRole.PM);
        login("mrs-self");

        assertThatThrownBy(() -> matrix.saveRole(alpha, SubsystemRole.PM,
                List.of("mrs-newcomer")))
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.PARAM_INVALID);
                assertThat(ex.getMessage()).contains("不能移除其他现任成员");
            });
        assertThat(roleUserIds(alpha, SubsystemRole.PM))
            .containsExactlyInAnyOrder("mrs-self", "mrs-other");
    }

    // ------------------------------------------------------------------ validation of the whole result

    @Test
    void more_than_one_primary_ops_after_the_change_is_a_40002() {
        givenUser("mrs-p1", "主运维一");
        givenUser("mrs-p2", "主运维二");
        givenRow(alpha, "mrs-p1", SubsystemRole.PRIMARY_OPS);
        loginAdmin("mrs-admin");

        assertThatThrownBy(() -> matrix.saveRole(alpha, SubsystemRole.PRIMARY_OPS,
                List.of("mrs-p1", "mrs-p2")))
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.CONFLICT);
                assertThat(ex.getMessage()).contains("主运维").contains("至多");
            });
        assertThat(roleUserIds(alpha, SubsystemRole.PRIMARY_OPS)).containsExactly("mrs-p1");
    }

    @Test
    void a_c20_conflict_with_another_role_is_a_40000() {
        givenUser("mrs-dev-lead", "研发负责人");
        givenUser("mrs-both", "运维组长");
        givenRow(alpha, "mrs-dev-lead", SubsystemRole.DEV_LEAD);
        givenRow(alpha, "mrs-both", SubsystemRole.OPS_LEAD);
        login("mrs-dev-lead");

        assertThatThrownBy(() -> matrix.saveRole(alpha, SubsystemRole.DEV,
                List.of("mrs-both")))
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.PARAM_INVALID);
                assertThat(ex.getMessage()).contains("按 C20");
            });
        assertThat(roleUserIds(alpha, SubsystemRole.DEV)).isEmpty();
    }

    @Test
    void an_inactive_or_unknown_member_is_a_40000() {
        givenUser("mrs-off", "离职者", "INACTIVE");
        loginAdmin("mrs-admin");

        assertThatThrownBy(() -> matrix.saveRole(alpha, SubsystemRole.PM,
                List.of("mrs-off")))
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.PARAM_INVALID);
                assertThat(ex.getMessage()).contains("不存在或已停用");
            });
        assertThatThrownBy(() -> matrix.saveRole(alpha, SubsystemRole.PM,
                List.of("mrs-ghost")))
            .isInstanceOf(BizException.class);
        assertThat(roleUserIds(alpha, SubsystemRole.PM)).isEmpty();
    }

    @Test
    void a_null_user_id_list_is_a_40000() {
        loginAdmin("mrs-admin");

        assertThatThrownBy(() -> matrix.saveRole(alpha, SubsystemRole.PM, null))
            .isInstanceOfSatisfying(BizException.class,
                ex -> assertThat(ex.getError()).isEqualTo(BizError.PARAM_INVALID));
    }

    @Test
    void a_null_role_is_a_40000_instead_of_an_npe() {
        givenUser("mrs-admin", "管理员");
        loginAdmin("mrs-admin");

        assertThatThrownBy(() -> matrix.saveRole(alpha, (SubsystemRole) null, List.of()))
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.PARAM_INVALID);
                assertThat(ex.getMessage()).contains("角色不能为空");
            });
    }

    @Test
    void a_blank_member_id_is_a_40000_and_does_not_clear_the_populated_role() {
        givenUser("mrs-admin", "管理员");
        givenUser("mrs-holder", "现任");
        givenRow(alpha, "mrs-holder", SubsystemRole.PM);
        loginAdmin("mrs-admin");

        for (List<String> blanks : List.of(List.of(""), List.of("   "),
                Arrays.asList((String) null))) {
            assertThatThrownBy(() -> matrix.saveRole(alpha, SubsystemRole.PM, blanks))
                .as("a blank entry is a malformed payload, never an implicit clear: %s", blanks)
                .isInstanceOfSatisfying(BizException.class, ex -> {
                    assertThat(ex.getError()).isEqualTo(BizError.PARAM_INVALID);
                    assertThat(ex.getMessage()).contains("成员工号不能为空");
                });
            assertThat(roleUserIds(alpha, SubsystemRole.PM))
                .as("the populated role survives every rejected payload")
                .containsExactly("mrs-holder");
        }
        assertThat(auditCount()).as("a rejected save writes no audit").isZero();
        assertThat(notificationCount()).as("a rejected save writes no notification").isZero();
    }

    @Test
    void an_explicit_empty_list_clears_the_populated_role_with_audit_and_notification() {
        givenUser("mrs-admin", "管理员");
        givenUser("mrs-old", "旧成员");
        givenRow(alpha, "mrs-old", SubsystemRole.PM);
        loginAdmin("mrs-admin");

        List<MatrixRow> saved = matrix.saveRole(alpha, SubsystemRole.PM, List.of());

        assertThat(saved).isEmpty();
        assertThat(roleUserIds(alpha, SubsystemRole.PM)).isEmpty();
        assertThat(auditCount()).as("one role change, one audit row").isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT recipient FROM notification"
                + " WHERE event_key = 'MATRIX_CHANGED' AND channel = 'INAPP'", String.class))
            .as("the removed holder loses the role and is told")
            .containsExactly("mrs-old");
    }

    // ------------------------------------------------------------------ no-op

    @Test
    void an_unchanged_set_writes_no_audit_and_no_notification() {
        givenUser("mrs-a", "甲");
        givenUser("mrs-b", "乙");
        givenRow(alpha, "mrs-a", SubsystemRole.PM);
        givenRow(alpha, "mrs-b", SubsystemRole.PM);
        loginAdmin("mrs-admin");

        List<MatrixRow> saved = matrix.saveRole(alpha, SubsystemRole.PM,
            List.of("mrs-b", "mrs-a"));

        assertThat(saved).extracting(MatrixRow::userId)
            .containsExactlyInAnyOrder("mrs-a", "mrs-b");
        assertThat(auditCount()).isZero();
        assertThat(notificationCount()).isZero();
    }

    // ------------------------------------------------------------------ audit and notification

    @Test
    void a_change_notifies_the_union_of_before_and_after_minus_the_actor() {
        givenUser("mrs-admin", "管理员");
        givenUser("mrs-left", "移除者");
        givenUser("mrs-stays", "留任者");
        givenUser("mrs-added", "新增者");
        givenRow(alpha, "mrs-admin", SubsystemRole.PM);
        givenRow(alpha, "mrs-left", SubsystemRole.PM);
        givenRow(alpha, "mrs-stays", SubsystemRole.PM);
        loginAdmin("mrs-admin");

        matrix.saveRole(alpha, SubsystemRole.PM, List.of("mrs-stays", "mrs-added"));

        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT recipient, channel, event_key, object_type, object_id, object_label, body,"
                + " dedupe_key FROM notification WHERE channel = 'INAPP' ORDER BY recipient");
        assertThat(rows).extracting(row -> row.get("recipient"))
            .as("(before ∪ after) - actor")
            .containsExactly("mrs-added", "mrs-left", "mrs-stays");
        assertThat(rows).allSatisfy(row -> {
            assertThat(row.get("event_key")).isEqualTo("MATRIX_CHANGED");
            assertThat(row.get("object_type")).isEqualTo("SUBSYSTEM");
            assertThat(row.get("object_id")).isEqualTo(String.valueOf(alpha));
            assertThat(row.get("object_label")).isEqualTo("MRS-ALPHA");
            assertThat((String) row.get("body"))
                .contains("项管").contains("mrs-added").contains("mrs-left");
            assertThat((String) row.get("dedupe_key")).contains("MATRIX_CHANGED|SUBSYSTEM|"
                + alpha + "|").contains("|INAPP|PM:");
        });
    }

    @Test
    void the_audit_of_a_role_save_contains_only_that_role() {
        givenUser("mrs-admin", "管理员");
        givenUser("mrs-old", "旧项管");
        givenUser("mrs-new", "新项管");
        givenUser("mrs-dev", "研发乙");
        givenRow(alpha, "mrs-old", SubsystemRole.PM);
        givenRow(alpha, "mrs-dev", SubsystemRole.DEV);
        loginAdmin("mrs-admin");

        matrix.saveRole(alpha, SubsystemRole.PM, List.of("mrs-new"));

        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT actor, action, object_id, object_label, before_json, after_json,"
                + " scope_subsystem_id FROM audit_log WHERE action = 'RESOURCE_UPDATE'");
        assertThat(rows).as("one role change, one audit row").hasSize(1);
        Map<String, Object> row = rows.get(0);
        assertThat(row.get("actor")).isEqualTo("mrs-admin");
        assertThat(row.get("object_id")).isEqualTo(String.valueOf(alpha));
        assertThat(row.get("object_label")).isEqualTo("MRS-ALPHA");
        assertThat(((Number) row.get("scope_subsystem_id")).longValue()).isEqualTo(alpha);
        assertThat((String) row.get("before_json"))
            .contains("PM").contains("mrs-old").doesNotContain("DEV").doesNotContain("mrs-dev");
        assertThat((String) row.get("after_json"))
            .contains("PM").contains("mrs-new").doesNotContain("DEV").doesNotContain("mrs-dev");
    }

    @Test
    void a_bulk_save_writes_one_notification_per_changed_role_to_that_roles_audience() {
        givenUser("mrs-admin", "管理员");
        givenUser("mrs-old", "旧项管");
        givenUser("mrs-dev", "研发乙");
        givenUser("mrs-test", "测试丁");
        givenRow(alpha, "mrs-old", SubsystemRole.PM);
        loginAdmin("mrs-admin");

        matrix.save(alpha, List.of(new Row("DEV", "mrs-dev"), new Row("TEST", "mrs-test")));

        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT recipient, dedupe_key FROM notification WHERE event_key = 'MATRIX_CHANGED'"
                + " AND channel = 'INAPP' ORDER BY recipient");
        assertThat(rows).as("PM removed, DEV added, TEST added: one notification per changed role")
            .hasSize(3);
        assertThat(rows).extracting(row -> row.get("recipient"))
            .containsExactly("mrs-dev", "mrs-old", "mrs-test");
        for (String role : List.of("PM", "DEV", "TEST")) {
            String suffix = "|INAPP|" + role + ":";
            assertThat(rows).as("the %s change notifies only its own audience", role)
                .anySatisfy(row -> assertThat((String) row.get("dedupe_key"))
                    .contains(suffix));
        }
    }

    @Test
    void a_handover_notifies_everyone_but_the_actor() {
        givenUser("mrs-self", "本人");
        givenUser("mrs-other", "同角色");
        givenUser("mrs-newcomer", "接班人");
        givenRow(alpha, "mrs-self", SubsystemRole.PM);
        givenRow(alpha, "mrs-other", SubsystemRole.PM);
        login("mrs-self");

        matrix.saveRole(alpha, SubsystemRole.PM, List.of("mrs-other", "mrs-newcomer"));

        assertThat(jdbc.queryForList("SELECT recipient FROM notification"
            + " WHERE event_key = 'MATRIX_CHANGED' AND channel = 'INAPP' ORDER BY recipient",
            String.class))
            .containsExactly("mrs-newcomer", "mrs-other");
    }

    // ------------------------------------------------------------------ HTTP seam

    @Test
    void the_role_endpoint_saves_the_role_and_rejects_an_omitted_body() throws Exception {
        givenUser("mrs-http-admin", "管理员");
        jdbc.update("INSERT INTO user_role (user_id, role) VALUES (?, ?)",
            "mrs-http-admin", Roles.ADMIN);
        givenUser("mrs-http-new", "新人");
        TestUserContext.clear();

        mvc.perform(put("/api/v1/matrix/{subsystemId}/roles/{role}", alpha, "PM")
                .header(USER_HEADER, "mrs-http-admin")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"userIds\":[\"mrs-http-new\"]}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data[0].role").value("PM"))
            .andExpect(jsonPath("$.data[0].userId").value("mrs-http-new"));
        assertThat(roleUserIds(alpha, SubsystemRole.PM))
            .as("the endpoint's write is persisted, not only echoed in the response")
            .containsExactly("mrs-http-new");

        mvc.perform(put("/api/v1/matrix/{subsystemId}/roles/{role}", alpha, "PM")
                .header(USER_HEADER, "mrs-http-admin")
                .contentType(MediaType.APPLICATION_JSON))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40000));
        assertThat(roleUserIds(alpha, SubsystemRole.PM))
            .as("a rejected request does not clear the role")
            .containsExactly("mrs-http-new");
    }

    // ------------------------------------------------------------------ fixtures

    private long givenSubsystem(String name) {
        jdbc.update("INSERT INTO subsystem (name, owner_id, status, created_at, updated_at)"
            + " VALUES (?, 'mrs-owner', 'ACTIVE', NOW(3), NOW(3))", name);
        Long id = jdbc.queryForObject("SELECT id FROM subsystem WHERE name = ?", Long.class, name);
        return id == null ? 0L : id;
    }

    private void givenUser(String id, String name) {
        givenUser(id, name, "ACTIVE");
    }

    private void givenUser(String id, String name, String status) {
        jdbc.update("INSERT INTO app_user (id, name, status, created_at) VALUES (?, ?, ?, NOW(3))",
            id, name, status);
    }

    private void givenRow(long subsystemId, String userId, SubsystemRole role) {
        jdbc.update("INSERT INTO subsystem_role (subsystem_id, user_id, role) VALUES (?, ?, ?)",
            subsystemId, userId, role.name());
    }

    private List<String> roleUserIds(long subsystemId, SubsystemRole role) {
        return jdbc.queryForList("SELECT user_id FROM subsystem_role"
            + " WHERE subsystem_id = ? AND role = ? ORDER BY user_id", String.class,
            subsystemId, role.name());
    }

    private int auditCount() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Integer.class);
        return count == null ? 0 : count;
    }

    private int notificationCount() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM notification", Integer.class);
        return count == null ? 0 : count;
    }

    private static void login(String userId) {
        TestUserContext.as(userId, Set.of(), Set.of());
    }

    private static void loginAdmin(String userId) {
        TestUserContext.as(userId, Set.of(Roles.ADMIN), Set.of());
    }
}

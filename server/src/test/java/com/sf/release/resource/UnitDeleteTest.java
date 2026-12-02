package com.sf.release.resource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Task 8: hard-deleting a deployment unit (system lifecycle / unit layout).
 *
 * <p>A unit with no in-flight work is deleted by one of the four operations roles of its system;
 * the cascade removes {@code env_de}, {@code coding_task_binding} and the unit's {@code UNIT}
 * release window (rules and exceptions included), and the deleted row is recorded in
 * {@code deleted_unit} so historical release records keep their unit name.
 *
 * <p>Every guard is checked through the real interceptor, so the duty matrix is what authorises the
 * caller. A rejection has to leave the whole unit untouched: the delete sequence is one
 * transaction and each guard runs before the first delete.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class UnitDeleteTest {

    private static final String USER_HEADER = "X-User-Id";
    private static final String OWNER = "t8-owner";
    private static final String ADMIN = "t8-admin";

    private static final List<String> OPS_ROLES =
        List.of("OPS_LEAD", "OPS_MASTER", "PRIMARY_OPS", "BACKUP_OPS");

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void resetFixtures() {
        jdbc.update("DELETE FROM window_exception");
        jdbc.update("DELETE FROM window_rule");
        jdbc.update("DELETE FROM release_window");
        jdbc.update("DELETE FROM audit_log");
        jdbc.update("DELETE FROM deleted_unit");
        jdbc.update("DELETE FROM deploy_unit_lock");
        jdbc.update("DELETE FROM pipeline_instance");
        jdbc.update("DELETE FROM release_order");
        jdbc.update("DELETE FROM release_item");
        jdbc.update("DELETE FROM release_task_member");
        jdbc.update("DELETE FROM release_task");
        jdbc.update("DELETE FROM env_de");
        jdbc.update("DELETE FROM coding_task_binding");
        jdbc.update("DELETE FROM deploy_unit");
        jdbc.update("DELETE FROM subsystem_role");
        jdbc.update("DELETE FROM subsystem");
        jdbc.update("DELETE FROM user_scope");
        jdbc.update("DELETE FROM user_role WHERE user_id LIKE 't8-%'");
        jdbc.update("DELETE FROM app_user WHERE id LIKE 't8-%'");
        givenUser(OWNER);
        givenUser(ADMIN, "ADMIN");
    }

    // ------------------------------------------------------------------ successful delete

    @Test
    void every_ops_role_deletes_a_unit_without_in_flight_work() throws Exception {
        for (String role : OPS_ROLES) {
            String userId = "t8-" + role.toLowerCase();
            long subsystemId = givenSubsystem("T8-DEL-" + role, "ONLINE");
            givenMatrix(userId, subsystemId, role);
            String name = "t8-unit-" + role.toLowerCase();
            long unitId = givenUnit(subsystemId, name);
            long windowId = givenDependents(unitId);

            deleteUnit(userId, unitId).andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

            assertThat(count("SELECT COUNT(*) FROM env_de WHERE unit_id = ?", unitId)).isZero();
            assertThat(count("SELECT COUNT(*) FROM coding_task_binding WHERE unit_id = ?", unitId))
                .isZero();
            assertThat(count("SELECT COUNT(*) FROM release_window"
                + " WHERE scope = 'UNIT' AND scope_id = ?", unitId)).isZero();
            assertThat(count("SELECT COUNT(*) FROM window_rule WHERE window_id = ?", windowId))
                .as("the UNIT window's rules are cascaded with it").isZero();
            assertThat(count("SELECT COUNT(*) FROM window_exception WHERE window_id = ?",
                windowId)).as("the UNIT window's exceptions are cascaded with it").isZero();
            assertThat(count("SELECT COUNT(*) FROM deploy_unit WHERE id = ?", unitId)).isZero();

            Map<String, Object> tombstone = jdbc.queryForMap(
                "SELECT id, subsystem_id, name, type, deleted_by, deleted_at"
                    + " FROM deleted_unit WHERE id = ?", unitId);
            assertThat(((Number) tombstone.get("id")).longValue()).isEqualTo(unitId);
            assertThat(((Number) tombstone.get("subsystem_id")).longValue())
                .isEqualTo(subsystemId);
            assertThat(tombstone.get("name")).isEqualTo(name);
            assertThat(tombstone.get("type")).isEqualTo("UNIT");
            assertThat(tombstone.get("deleted_by")).isEqualTo(userId);
            assertThat(tombstone.get("deleted_at")).isInstanceOf(LocalDateTime.class);

            assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'RESOURCE_DELETE'"
                + " AND object_type = 'UNIT' AND object_id = ?"
                + " AND scope_unit_id = ? AND scope_subsystem_id = ?",
                String.valueOf(unitId), unitId, subsystemId)).isEqualTo(1);
            String before = jdbc.queryForObject("SELECT before_json FROM audit_log"
                + " WHERE action = 'RESOURCE_DELETE' AND object_id = ?", String.class,
                String.valueOf(unitId));
            assertThat(before).contains("\"unitId\"").contains("\"name\"")
                .contains("\"subsystemId\"").contains("\"type\"");
        }
    }

    @Test
    void deleting_a_unit_without_a_release_window_is_a_quiet_no_op() throws Exception {
        String userId = "t8-nowindow-ops";
        long subsystemId = givenSubsystem("T8-NO-WINDOW", "ONLINE");
        givenMatrix(userId, subsystemId, "PRIMARY_OPS");
        long unitId = givenUnit(subsystemId, "t8-unit-nowindow");
        // No UNIT window at all: deleteUnitOverrideQuietly must take the no-op branch instead of
        // failing on a missing row.

        deleteUnit(userId, unitId).andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0));

        assertThat(count("SELECT COUNT(*) FROM deploy_unit WHERE id = ?", unitId)).isZero();
        assertThat(count("SELECT COUNT(*) FROM deleted_unit WHERE id = ?", unitId))
            .as("the tombstone is still written when there is no window to cascade").isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM release_window"
            + " WHERE scope = 'UNIT' AND scope_id = ?", unitId)).isZero();
    }

    @Test
    void a_lost_tombstone_race_answers_conflict_not_a_raw_500() throws Exception {
        String userId = "t8-race-ops";
        long subsystemId = givenSubsystem("T8-RACE", "ONLINE");
        givenMatrix(userId, subsystemId, "PRIMARY_OPS");
        long unitId = givenUnit(subsystemId, "t8-unit-race");
        givenDependents(unitId);
        // Exactly the state the loser of a concurrent double-delete sees: the winner has already
        // written the tombstone (same primary key) while the unit row is still visible to this
        // transaction's guards.
        jdbc.update("INSERT INTO deleted_unit (id, subsystem_id, name, type, deleted_by,"
            + " deleted_at) VALUES (?, ?, 't8-unit-race-winner', 'UNIT', 't8-racer', NOW(3))",
            unitId, subsystemId);

        deleteUnit(userId, unitId).andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40002))
            .andExpect(jsonPath("$.message").value("该部署单元已被删除，请刷新后重试"));

        // The losing transaction rolled back: it cascaded nothing and left the winner's row alone.
        assertThat(count("SELECT COUNT(*) FROM deploy_unit WHERE id = ?", unitId))
            .as("a rejected delete leaves the unit row").isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM env_de WHERE unit_id = ?", unitId))
            .as("a rejected delete cascades nothing").isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM coding_task_binding WHERE unit_id = ?", unitId))
            .isEqualTo(1);
        assertThat(jdbc.queryForObject(
            "SELECT name FROM deleted_unit WHERE id = ?", String.class, unitId))
            .as("the winner's tombstone is not overwritten").isEqualTo("t8-unit-race-winner");
    }

    // ------------------------------------------------------------------ permission guards

    @Test
    void a_non_ops_matrix_role_cannot_delete() throws Exception {
        long subsystemId = givenSubsystem("T8-NON-OPS", "ONLINE");
        String userId = "t8-dev";
        givenMatrix(userId, subsystemId, "DEV");
        long unitId = givenUnit(subsystemId, "t8-unit-dev");
        givenDependents(unitId);

        deleteUnit(userId, unitId).andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40009));

        assertUntouched(unitId);
    }

    @Test
    void admin_cannot_delete() throws Exception {
        long subsystemId = givenSubsystem("T8-ADMIN", "ONLINE");
        long unitId = givenUnit(subsystemId, "t8-unit-admin");
        givenDependents(unitId);

        deleteUnit(ADMIN, unitId).andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40009));

        assertUntouched(unitId);
    }

    @Test
    void an_offline_system_is_read_only_even_for_its_ops_roles() throws Exception {
        long subsystemId = givenSubsystem("T8-OFFLINE", "OFFLINE");
        String userId = "t8-offline-ops";
        givenMatrix(userId, subsystemId, "PRIMARY_OPS");
        long unitId = givenUnit(subsystemId, "t8-unit-offline");
        givenDependents(unitId);

        deleteUnit(userId, unitId).andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40009));

        assertUntouched(unitId);
    }

    // ------------------------------------------------------------------ conflict guards

    @Test
    void an_active_pipeline_blocks_deletion() throws Exception {
        // PENDING through the daily path (unit_id on the instance) and RUNNING/PAUSED through the
        // online path (order -> item -> unit): both arms of selectActiveByUnit are covered.
        for (String status : List.of("PENDING", "RUNNING", "PAUSED")) {
            String userId = "t8-pipeline-ops";
            long subsystemId = givenSubsystem("T8-PIPELINE-" + status, "ONLINE");
            givenMatrix(userId, subsystemId, "PRIMARY_OPS");
            long unitId = givenUnit(subsystemId, "t8-unit-" + status.toLowerCase());
            givenDependents(unitId);
            if ("PENDING".equals(status)) {
                givenDailyInstance(unitId, "PL-T8-" + status, status);
            } else {
                long taskId = givenTask(subsystemId, "T8-TASK-" + status);
                long itemId = givenItem(taskId, unitId, "CR-T8-" + status, "DONE");
                long orderId = givenOrder(itemId, "PO-T8-" + status, "DONE");
                givenOnlineInstance(orderId, "PL-T8-" + status, status);
            }

            deleteUnit(userId, unitId).andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(40002))
                .andExpect(jsonPath("$.message")
                    .value("该单元有发布中的流水线，请完成或取消后再删除"));

            assertUntouched(unitId);
        }
    }

    @Test
    void a_blocking_change_item_blocks_deletion() throws Exception {
        String userId = "t8-item-ops";
        long subsystemId = givenSubsystem("T8-BLOCKING-ITEM", "ONLINE");
        givenMatrix(userId, subsystemId, "PRIMARY_OPS");
        long unitId = givenUnit(subsystemId, "t8-unit-blocking");
        givenDependents(unitId);
        long taskId = givenTask(subsystemId, "T8-TASK-BLOCKING");
        givenItem(taskId, unitId, "CR-T8-BLOCKING", "PENDING");

        deleteUnit(userId, unitId).andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40002))
            .andExpect(jsonPath("$.message")
                .value("该单元有未结束的变更项，请完成或取消后再删除"));

        assertUntouched(unitId);
    }

    @Test
    void a_held_unit_lock_blocks_deletion() throws Exception {
        String userId = "t8-lock-ops";
        long subsystemId = givenSubsystem("T8-LOCKED", "ONLINE");
        givenMatrix(userId, subsystemId, "PRIMARY_OPS");
        long unitId = givenUnit(subsystemId, "t8-unit-locked");
        givenDependents(unitId);
        jdbc.update("INSERT INTO deploy_unit_lock (unit_id, instance_id, acquired_at, expire_at)"
            + " VALUES (?, 900001, NOW(3), DATE_ADD(NOW(3), INTERVAL 1 HOUR))", unitId);

        deleteUnit(userId, unitId).andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40002))
            .andExpect(jsonPath("$.message").value("该单元仍被发布占用，请释放后再删除"));

        assertUntouched(unitId);
    }

    // ------------------------------------------------------------------ actions

    private ResultActions deleteUnit(String userId, long id) throws Exception {
        return mvc.perform(delete("/units/{id}", id).header(USER_HEADER, userId));
    }

    /** A rejected delete leaves the unit, its children and the tombstone table untouched. */
    private void assertUntouched(long unitId) {
        assertThat(count("SELECT COUNT(*) FROM deploy_unit WHERE id = ?", unitId))
            .as("the unit row survives a rejected delete").isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM env_de WHERE unit_id = ?", unitId))
            .as("no child row is cascaded by a rejected delete").isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM coding_task_binding WHERE unit_id = ?", unitId))
            .isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM release_window"
            + " WHERE scope = 'UNIT' AND scope_id = ?", unitId)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM deleted_unit WHERE id = ?", unitId)).isZero();
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'RESOURCE_DELETE'"
            + " AND object_id = ?", String.valueOf(unitId))).isZero();
    }

    // ------------------------------------------------------------------ fixtures

    private long givenDependents(long unitId) {
        jdbc.update("INSERT INTO env_de (unit_id, env_kind, de_name, deploy_batch_no,"
            + " created_at, updated_at) VALUES (?, 'TEST', ?, 0, NOW(3), NOW(3))",
            unitId, "de-" + unitId);
        jdbc.update("INSERT INTO coding_task_binding (unit_id, task_kind, task_id, enabled,"
            + " created_at, updated_at) VALUES (?, 'BUILD', ?, 1, NOW(3), NOW(3))",
            unitId, "P-BUILD-" + unitId);
        jdbc.update("INSERT INTO release_window (scope, scope_id, enabled, timezone,"
            + " created_at, updated_at) VALUES ('UNIT', ?, 1, 'Asia/Shanghai', NOW(3), NOW(3))",
            unitId);
        Long windowId = jdbc.queryForObject("SELECT id FROM release_window"
            + " WHERE scope = 'UNIT' AND scope_id = ?", Long.class, unitId);
        jdbc.update("INSERT INTO window_rule (window_id, day_of_week, start_time, end_time)"
            + " VALUES (?, 2, '09:00:00', '10:00:00')", windowId);
        jdbc.update("INSERT INTO window_exception (window_id, the_date, mode, start_time,"
            + " end_time) VALUES (?, '2026-12-10', 'OPEN', '09:00:00', '10:00:00')", windowId);
        return windowId;
    }

    private void givenDailyInstance(long unitId, String pipelineNo, String status) {
        jdbc.update("INSERT INTO pipeline_instance (order_id, pipeline_no, exec_type,"
            + " trigger_type, current_node, status, image_digest, unit_id, created_at)"
            + " VALUES (0, ?, 'DAILY', 'INITIAL', 'BUILD', ?, 'sha256:t8', ?, NOW(3))",
            pipelineNo, status, unitId);
    }

    private void givenOnlineInstance(long orderId, String pipelineNo, String status) {
        jdbc.update("INSERT INTO pipeline_instance (order_id, pipeline_no, exec_type,"
            + " trigger_type, current_node, status, image_digest, created_at)"
            + " VALUES (?, ?, 'ONLINE', 'INITIAL', 'BUILD', ?, 'sha256:t8', NOW(3))",
            orderId, pipelineNo, status);
    }

    private long givenTask(long subsystemId, String name) {
        jdbc.update("INSERT INTO release_task (subsystem_id, name, creator, purpose,"
            + " plan_finish_date, status, created_at, updated_at)"
            + " VALUES (?, ?, ?, '新功能', '2026-12-01', 'ACTIVE', NOW(3), NOW(3))",
            subsystemId, name, OWNER);
        return jdbc.queryForObject(
            "SELECT id FROM release_task WHERE subsystem_id = ? AND name = ?", Long.class,
            subsystemId, name);
    }

    private long givenItem(long taskId, long unitId, String crid, String status) {
        jdbc.update("INSERT INTO release_item (task_id, crid, type, unit_id, build_plan_id,"
            + " source_branch, version, plan_release_date, status, gate_status, test_status,"
            + " row_version, created_at, updated_at)"
            + " VALUES (?, ?, 'UNIT', ?, 'P-BUILD', ?, 'v1', '2026-12-01', ?, 'CHECK_PASS',"
            + " 'TEST_PASS', 0, NOW(3), NOW(3))",
            taskId, crid, unitId, "release/" + crid, status);
        return jdbc.queryForObject(
            "SELECT id FROM release_item WHERE task_id = ? AND crid = ?", Long.class, taskId, crid);
    }

    private long givenOrder(long itemId, String publishNo, String status) {
        jdbc.update("INSERT INTO release_order (publish_no, item_id, oa_ticket_no,"
            + " planned_release_time, window_result, deadline_at, status, row_version, created_at)"
            + " VALUES (?, ?, 'OA-T8', NOW(3), 'IN', DATE_ADD(NOW(3), INTERVAL 2 HOUR), ?, 0,"
            + " NOW(3))", publishNo, itemId, status);
        return jdbc.queryForObject(
            "SELECT id FROM release_order WHERE publish_no = ?", Long.class, publishNo);
    }

    private long givenSubsystem(String name, String status) {
        jdbc.update("INSERT INTO subsystem (name, owner_id, status, created_at, updated_at)"
            + " VALUES (?, ?, ?, NOW(3), NOW(3))", name, OWNER, status);
        Long id = jdbc.queryForObject("SELECT id FROM subsystem WHERE name = ?", Long.class, name);
        return id == null ? 0L : id;
    }

    private long givenUnit(long subsystemId, String name) {
        jdbc.update("INSERT INTO deploy_unit (subsystem_id, name, type, owner_id, status,"
            + " created_at, updated_at) VALUES (?, ?, 'UNIT', ?, 'ACTIVE', NOW(3), NOW(3))",
            subsystemId, name, OWNER);
        return jdbc.queryForObject(
            "SELECT id FROM deploy_unit WHERE subsystem_id = ? AND name = ?", Long.class,
            subsystemId, name);
    }

    private void givenMatrix(String userId, long subsystemId, String role) {
        givenUser(userId);
        jdbc.update("INSERT INTO subsystem_role (subsystem_id, user_id, role, created_at)"
            + " VALUES (?, ?, ?, NOW(3))", subsystemId, userId, role);
    }

    private void givenUser(String userId, String... roles) {
        jdbc.update("INSERT IGNORE INTO app_user (id, name, status, created_at)"
            + " VALUES (?, ?, 'ACTIVE', NOW(3))", userId, "用户" + userId);
        for (String role : roles) {
            jdbc.update("INSERT INTO user_role (user_id, role) VALUES (?, ?)", userId, role);
        }
    }

    private int count(String sql, Object... args) {
        Integer rows = jdbc.queryForObject(sql, Integer.class, args);
        return rows == null ? 0 : rows;
    }
}

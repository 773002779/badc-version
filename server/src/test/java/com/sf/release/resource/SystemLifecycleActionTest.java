package com.sf.release.resource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Online/offline lifecycle actions through the HTTP seam, with the real interceptor, duty matrix
 * and MySQL schema.
 *
 * <p>The guard order is state first, authority second: a repeat online/offline (or an online of an
 * already {@code OFFLINE} system) is a 40001 even for a caller who may not act at all, while a
 * state-legal action by the wrong role is a 40009. Taking a system offline is refused with 40002
 * while anything of the system is still in flight (a pipeline instance, a blocking 变更项, a unit
 * lock).
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SystemLifecycleActionTest {

    private static final String USER_HEADER = "X-User-Id";

    private static final String PRIMARY = "la-primary";
    private static final String MASTER = "la-master";
    private static final String LEAD = "la-lead";
    private static final String BACKUP = "la-backup";
    private static final String ADMIN = "la-admin";
    private static final String OUTSIDER = "la-outsider";
    private static final String OWNER = "la-owner";

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void resetFixtures() {
        jdbc.update("DELETE FROM notification");
        jdbc.update("UPDATE notification_setting SET wecom_enabled = 0, wecom_webhook = NULL"
            + " WHERE id = 1");
        jdbc.update("DELETE FROM audit_log");
        jdbc.update("DELETE FROM deploy_unit_lock");
        jdbc.update("DELETE FROM pipeline_instance");
        jdbc.update("DELETE FROM release_order");
        jdbc.update("DELETE FROM release_item");
        jdbc.update("DELETE FROM deploy_unit");
        jdbc.update("DELETE FROM subsystem_role");
        jdbc.update("DELETE FROM subsystem");
        jdbc.update("DELETE FROM user_scope");
        jdbc.update("DELETE FROM user_role");
        jdbc.update("DELETE FROM app_user");

        givenUser(PRIMARY);
        givenUser(MASTER);
        givenUser(LEAD);
        givenUser(BACKUP);
        givenUser(ADMIN, "ADMIN");
        givenUser(OUTSIDER);
        givenUser(OWNER);
    }

    // ------------------------------------------------------------------ online / offline

    @Test
    void primary_ops_online_makes_a_draft_system_online_and_a_repeat_is_rejected() throws Exception {
        long id = givenSystem("LIFE-ACT-ONLINE", "DRAFT");
        givenMatrix(id, PRIMARY, "PRIMARY_OPS");

        mvc.perform(post("/subsystems/{id}/online", id).header(USER_HEADER, PRIMARY))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0));
        assertThat(statusOf(id)).isEqualTo("ONLINE");

        mvc.perform(post("/subsystems/{id}/online", id).header(USER_HEADER, PRIMARY))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40001));
        assertThat(statusOf(id)).isEqualTo("ONLINE");
    }

    @Test
    void ops_master_offline_is_terminal_and_a_second_offline_or_online_is_rejected()
            throws Exception {
        long id = givenSystem("LIFE-ACT-OFFLINE", "ONLINE");
        givenMatrix(id, PRIMARY, "PRIMARY_OPS");
        givenMatrix(id, MASTER, "OPS_MASTER");

        mvc.perform(post("/subsystems/{id}/offline", id).header(USER_HEADER, MASTER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0));
        assertThat(statusOf(id)).isEqualTo("OFFLINE");

        mvc.perform(post("/subsystems/{id}/offline", id).header(USER_HEADER, MASTER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40001));
        mvc.perform(post("/subsystems/{id}/online", id).header(USER_HEADER, PRIMARY))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40001));
        assertThat(statusOf(id)).isEqualTo("OFFLINE");
    }

    @Test
    void the_wrong_role_and_a_non_member_are_forbidden() throws Exception {
        long id = givenSystem("LIFE-ACT-ROLE", "DRAFT");
        givenMatrix(id, PRIMARY, "PRIMARY_OPS");
        givenMatrix(id, MASTER, "OPS_MASTER");

        // Only PRIMARY_OPS may take a DRAFT system online.
        mvc.perform(post("/subsystems/{id}/online", id).header(USER_HEADER, MASTER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40009))
            .andExpect(jsonPath("$.data.subsystemId").value(id));
        mvc.perform(post("/subsystems/{id}/online", id).header(USER_HEADER, OUTSIDER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40009));
        assertThat(statusOf(id)).isEqualTo("DRAFT");

        mvc.perform(post("/subsystems/{id}/online", id).header(USER_HEADER, PRIMARY))
            .andExpect(jsonPath("$.code").value(0));
        assertThat(statusOf(id)).isEqualTo("ONLINE");

        // Only OPS_MASTER may take an ONLINE system offline.
        mvc.perform(post("/subsystems/{id}/offline", id).header(USER_HEADER, PRIMARY))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40009))
            .andExpect(jsonPath("$.data.subsystemId").value(id));
        mvc.perform(post("/subsystems/{id}/offline", id).header(USER_HEADER, OUTSIDER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40009));
        assertThat(statusOf(id)).isEqualTo("ONLINE");

        mvc.perform(post("/subsystems/{id}/offline", id).header(USER_HEADER, MASTER))
            .andExpect(jsonPath("$.code").value(0));
        assertThat(statusOf(id)).isEqualTo("OFFLINE");
    }

    // ------------------------------------------------------------------ offline in-flight guards

    @ParameterizedTest
    @ValueSource(strings = {"PENDING", "RUNNING", "PAUSED"})
    void an_in_flight_pipeline_blocks_offline_whatever_its_live_status(String liveStatus)
            throws Exception {
        long id = givenSystem("LIFE-ACT-PIPE", "ONLINE");
        givenMatrix(id, MASTER, "OPS_MASTER");
        long unit = givenUnit(id, "LIFE-ACT-PIPE-UNIT");
        givenPipeline(unit, "PL-LIFE-ACT-" + liveStatus, liveStatus);

        mvc.perform(post("/subsystems/{id}/offline", id).header(USER_HEADER, MASTER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40002))
            .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers
                .containsString("在途")));
        assertThat(statusOf(id)).isEqualTo("ONLINE");
    }

    @Test
    void an_online_pipeline_is_found_through_its_order_and_item() throws Exception {
        long id = givenSystem("LIFE-ACT-ORDER", "ONLINE");
        givenMatrix(id, MASTER, "OPS_MASTER");
        long unit = givenUnit(id, "LIFE-ACT-ORDER-UNIT");
        // A non-blocking item isolates the pipeline branch from the blocking-item guard.
        long item = givenItem(unit, "LA-ORDER-1", "DONE");
        givenPipelineThroughOrder(item, "PL-LIFE-ACT-ORDER-1", "RUNNING");

        mvc.perform(post("/subsystems/{id}/offline", id).header(USER_HEADER, MASTER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40002))
            .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers
                .containsString("在途")));
        assertThat(statusOf(id)).isEqualTo("ONLINE");
    }

    @Test
    void another_systems_order_pipeline_does_not_block_offline() throws Exception {
        long id = givenSystem("LIFE-ACT-ORDER-OK", "ONLINE");
        givenMatrix(id, MASTER, "OPS_MASTER");

        long other = givenSystem("LIFE-ACT-ORDER-OTHER", "ONLINE");
        long otherUnit = givenUnit(other, "LIFE-ACT-ORDER-OTHER-UNIT");
        long otherItem = givenItem(otherUnit, "LA-OTHER-1", "DONE");
        givenPipelineThroughOrder(otherItem, "PL-LIFE-ACT-OTHER-1", "RUNNING");

        mvc.perform(post("/subsystems/{id}/offline", id).header(USER_HEADER, MASTER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0));
        assertThat(statusOf(id)).isEqualTo("OFFLINE");
    }

    @Test
    void a_blocking_item_blocks_offline() throws Exception {
        long id = givenSystem("LIFE-ACT-BLOCK", "ONLINE");
        givenMatrix(id, MASTER, "OPS_MASTER");
        long unit = givenUnit(id, "LIFE-ACT-BLOCK-UNIT");
        givenItem(unit, "LA-BLOCK-1", "PENDING");

        mvc.perform(post("/subsystems/{id}/offline", id).header(USER_HEADER, MASTER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40002));
        assertThat(statusOf(id)).isEqualTo("ONLINE");
    }

    @Test
    void a_done_or_failed_item_does_not_block_offline() throws Exception {
        long id = givenSystem("LIFE-ACT-DONE", "ONLINE");
        givenMatrix(id, MASTER, "OPS_MASTER");
        long unit = givenUnit(id, "LIFE-ACT-DONE-UNIT");
        givenItem(unit, "LA-DONE-1", "DONE");
        givenItem(unit, "LA-DONE-2", "FAILED");

        mvc.perform(post("/subsystems/{id}/offline", id).header(USER_HEADER, MASTER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0));
        assertThat(statusOf(id)).isEqualTo("OFFLINE");
    }

    @Test
    void a_unit_lock_blocks_offline() throws Exception {
        long id = givenSystem("LIFE-ACT-LOCK", "ONLINE");
        givenMatrix(id, MASTER, "OPS_MASTER");
        long unit = givenUnit(id, "LIFE-ACT-LOCK-UNIT");
        jdbc.update("INSERT INTO deploy_unit_lock (unit_id, instance_id, acquired_at, expire_at)"
            + " VALUES (?, 999, NOW(3), DATE_ADD(NOW(3), INTERVAL 4 HOUR))", unit);

        mvc.perform(post("/subsystems/{id}/offline", id).header(USER_HEADER, MASTER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40002));
        assertThat(statusOf(id)).isEqualTo("ONLINE");
    }

    // ------------------------------------------------------------------ audit and notification

    @Test
    void online_and_offline_write_one_audit_row_each_with_the_status_transition() throws Exception {
        long id = givenSystem("LIFE-ACT-AUDIT", "DRAFT");
        givenMatrix(id, PRIMARY, "PRIMARY_OPS");
        givenMatrix(id, MASTER, "OPS_MASTER");

        mvc.perform(post("/subsystems/{id}/online", id).header(USER_HEADER, PRIMARY))
            .andExpect(jsonPath("$.code").value(0));
        mvc.perform(post("/subsystems/{id}/offline", id).header(USER_HEADER, MASTER))
            .andExpect(jsonPath("$.code").value(0));

        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT actor, action, object_type, object_id, object_label, before_json, after_json,"
                + " scope_subsystem_id FROM audit_log"
                + " WHERE action IN ('SYSTEM_ONLINE', 'SYSTEM_OFFLINE') ORDER BY id");
        assertThat(rows).hasSize(2);

        Map<String, Object> online = rows.get(0);
        assertThat(online.get("actor")).isEqualTo(PRIMARY);
        assertThat(online.get("action")).isEqualTo("SYSTEM_ONLINE");
        assertThat(online.get("object_type")).isEqualTo("SUBSYSTEM");
        assertThat(online.get("object_id")).isEqualTo(String.valueOf(id));
        assertThat(online.get("object_label")).isEqualTo("LIFE-ACT-AUDIT");
        assertThat((String) online.get("before_json")).contains("\"status\": \"DRAFT\"");
        assertThat((String) online.get("after_json")).contains("\"status\": \"ONLINE\"");
        assertThat(((Number) online.get("scope_subsystem_id")).longValue()).isEqualTo(id);

        Map<String, Object> offline = rows.get(1);
        assertThat(offline.get("actor")).isEqualTo(MASTER);
        assertThat(offline.get("action")).isEqualTo("SYSTEM_OFFLINE");
        assertThat(offline.get("object_type")).isEqualTo("SUBSYSTEM");
        assertThat(offline.get("object_id")).isEqualTo(String.valueOf(id));
        assertThat(offline.get("object_label")).isEqualTo("LIFE-ACT-AUDIT");
        assertThat((String) offline.get("before_json")).contains("\"status\": \"ONLINE\"");
        assertThat((String) offline.get("after_json")).contains("\"status\": \"OFFLINE\"");
        assertThat(((Number) offline.get("scope_subsystem_id")).longValue()).isEqualTo(id);
    }

    @Test
    void a_status_change_notifies_the_matrix_members_but_not_the_actor() throws Exception {
        long id = givenSystem("LIFE-ACT-NOTIFY", "DRAFT");
        givenMatrix(id, PRIMARY, "PRIMARY_OPS");
        givenMatrix(id, MASTER, "OPS_MASTER");
        givenMatrix(id, BACKUP, "BACKUP_OPS");

        mvc.perform(post("/subsystems/{id}/online", id).header(USER_HEADER, PRIMARY))
            .andExpect(jsonPath("$.code").value(0));

        List<String> recipients = jdbc.queryForList(
            "SELECT DISTINCT recipient FROM notification WHERE event_key = 'SUBSYSTEM_ONLINE'"
                + " AND channel = 'INAPP' ORDER BY recipient", String.class);
        assertThat(recipients).containsExactlyInAnyOrder(MASTER, BACKUP);
        assertThat(recipients).as("the actor never notifies themselves").doesNotContain(PRIMARY);
        assertThat(jdbc.queryForObject("SELECT object_type FROM notification"
            + " WHERE event_key = 'SUBSYSTEM_ONLINE' LIMIT 1", String.class))
            .isEqualTo("SUBSYSTEM");
    }

    @Test
    void an_offline_status_change_notifies_the_matrix_members_but_not_the_actor()
            throws Exception {
        long id = givenSystem("LIFE-ACT-NOTIFY-OFF", "ONLINE");
        givenMatrix(id, MASTER, "OPS_MASTER");
        givenMatrix(id, BACKUP, "BACKUP_OPS");

        mvc.perform(post("/subsystems/{id}/offline", id).header(USER_HEADER, MASTER))
            .andExpect(jsonPath("$.code").value(0));

        List<String> recipients = jdbc.queryForList(
            "SELECT DISTINCT recipient FROM notification WHERE event_key = 'SUBSYSTEM_OFFLINE'"
                + " AND channel = 'INAPP' ORDER BY recipient", String.class);
        assertThat(recipients).containsExactly(BACKUP);
        assertThat(recipients).as("the actor never notifies themselves").doesNotContain(MASTER);
        assertThat(jdbc.queryForObject("SELECT object_type FROM notification"
            + " WHERE event_key = 'SUBSYSTEM_OFFLINE' LIMIT 1", String.class))
            .isEqualTo("SUBSYSTEM");
        assertThat(jdbc.queryForObject("SELECT body FROM notification"
            + " WHERE event_key = 'SUBSYSTEM_OFFLINE' LIMIT 1", String.class))
            .contains("操作人：" + MASTER);
    }

    @Test
    void a_matrix_that_leaves_only_the_actor_writes_no_notification() throws Exception {
        long id = givenSystem("LIFE-ACT-NOTIFY-SELF", "ONLINE");
        givenMatrix(id, MASTER, "OPS_MASTER");

        mvc.perform(post("/subsystems/{id}/offline", id).header(USER_HEADER, MASTER))
            .andExpect(jsonPath("$.code").value(0));
        assertThat(statusOf(id)).isEqualTo("OFFLINE");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM notification", Long.class))
            .isZero();
    }

    // ------------------------------------------------------------------ capabilities

    @Test
    void capabilities_follow_the_lifecycle_state_and_the_ops_roles() throws Exception {
        long draft = givenSystem("LIFE-ACT-CAP-DRAFT", "DRAFT");
        givenMatrix(draft, PRIMARY, "PRIMARY_OPS");
        givenMatrix(draft, MASTER, "OPS_MASTER");
        long online = givenSystem("LIFE-ACT-CAP-ONLINE", "ONLINE");
        givenMatrix(online, PRIMARY, "PRIMARY_OPS");
        givenMatrix(online, MASTER, "OPS_MASTER");
        givenMatrix(online, LEAD, "OPS_LEAD");
        givenMatrix(online, BACKUP, "BACKUP_OPS");

        mvc.perform(get("/subsystems/{id}/capabilities", draft).header(USER_HEADER, PRIMARY))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.canOnline").value(true))
            .andExpect(jsonPath("$.data.canOffline").value(false))
            .andExpect(jsonPath("$.data.canManageUnits").value(true))
            .andExpect(jsonPath("$.data.canEditBaseInfo").value(false));

        mvc.perform(get("/subsystems/{id}/capabilities", online).header(USER_HEADER, MASTER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.canOnline").value(false))
            .andExpect(jsonPath("$.data.canOffline").value(true))
            .andExpect(jsonPath("$.data.canManageUnits").value(true))
            .andExpect(jsonPath("$.data.canEditBaseInfo").value(true));

        for (String member : new String[] {PRIMARY, MASTER, LEAD, BACKUP}) {
            mvc.perform(get("/subsystems/{id}/capabilities", online).header(USER_HEADER, member))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.canManageUnits").value(true));
        }

        mvc.perform(get("/subsystems/{id}/capabilities", online).header(USER_HEADER, ADMIN))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.admin").value(true))
            .andExpect(jsonPath("$.data.canOnline").value(false))
            .andExpect(jsonPath("$.data.canOffline").value(false))
            .andExpect(jsonPath("$.data.canManageUnits").value(false))
            .andExpect(jsonPath("$.data.canEditBaseInfo").value(false));
    }

    @Test
    void an_offline_system_is_read_only_for_units_while_online_checks_stay_false() throws Exception {
        long offline = givenSystem("LIFE-ACT-CAP-OFFLINE", "OFFLINE");
        givenMatrix(offline, LEAD, "OPS_LEAD");
        givenMatrix(offline, MASTER, "OPS_MASTER");

        mvc.perform(get("/subsystems/{id}/capabilities", offline).header(USER_HEADER, LEAD))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.canOnline").value(false))
            .andExpect(jsonPath("$.data.canOffline").value(false))
            .andExpect(jsonPath("$.data.canManageUnits").value(false));

        // Offline is terminal: even OPS_MASTER cannot offline it again.
        mvc.perform(get("/subsystems/{id}/capabilities", offline).header(USER_HEADER, MASTER))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.canOffline").value(false))
            .andExpect(jsonPath("$.data.canManageUnits").value(false))
            .andExpect(jsonPath("$.data.canEditBaseInfo").value(true));
    }

    // ------------------------------------------------------------------ fixtures

    private long givenSystem(String name, String status) {
        jdbc.update("INSERT INTO subsystem (name, owner_id, status, created_at, updated_at)"
            + " VALUES (?, ?, ?, NOW(3), NOW(3))", name, OWNER, status);
        Long id = jdbc.queryForObject("SELECT id FROM subsystem WHERE name = ?", Long.class, name);
        return id == null ? 0L : id;
    }

    private long givenUnit(long subsystemId, String name) {
        jdbc.update("INSERT INTO deploy_unit (subsystem_id, name, type, owner_id, status,"
            + " created_at, updated_at) VALUES (?, ?, 'UNIT', ?, 'ACTIVE', NOW(3), NOW(3))",
            subsystemId, name, OWNER);
        Long id = jdbc.queryForObject("SELECT id FROM deploy_unit WHERE name = ?", Long.class, name);
        return id == null ? 0L : id;
    }

    private void givenPipeline(long unitId, String pipelineNo, String status) {
        jdbc.update("INSERT INTO pipeline_instance (order_id, pipeline_no, exec_type,"
                + " trigger_type, status, item_id, unit_id, created_at)"
                + " VALUES (0, ?, 'DAILY', 'INITIAL', ?, 0, ?, NOW(3))",
            pipelineNo, status, unitId);
    }

    private long givenItem(long unitId, String crid, String status) {
        jdbc.update("INSERT INTO release_item (task_id, crid, type, unit_id, build_plan_id,"
                + " source_branch, version, plan_release_date, status, gate_status, test_status,"
                + " last_test_pass_by, last_test_pass_at, row_version, created_at, updated_at)"
                + " VALUES (0, ?, 'UNIT', ?, 'P-LIFE', ?, 'v1', '2026-12-02', ?, 'CHECK_PENDING',"
                + " 'TEST_PENDING', NULL, NULL, 0, NOW(3), NOW(3))",
            crid, unitId, "release/" + crid, status);
        Long id = jdbc.queryForObject("SELECT id FROM release_item WHERE crid = ?", Long.class, crid);
        return id == null ? 0L : id;
    }

    /**
     * An online-shaped instance: {@code unit_id} and {@code item_id} stay NULL and the unit is
     * reached through {@code release_order.item_id -> release_item.unit_id}, exactly as V28
     * documents for a real online pipeline.
     */
    private void givenPipelineThroughOrder(long itemId, String pipelineNo, String status) {
        String publishNo = "PB-" + pipelineNo;
        jdbc.update("INSERT INTO release_order (publish_no, item_id, status, row_version,"
            + " created_at) VALUES (?, ?, 'SUBMITTED', 0, NOW(3))", publishNo, itemId);
        Long orderId = jdbc.queryForObject(
            "SELECT id FROM release_order WHERE publish_no = ?", Long.class, publishNo);
        jdbc.update("INSERT INTO pipeline_instance (order_id, pipeline_no, exec_type,"
                + " trigger_type, status, created_at)"
                + " VALUES (?, ?, 'ONLINE', 'INITIAL', ?, NOW(3))",
            orderId == null ? 0L : orderId, pipelineNo, status);
    }

    private void givenUser(String userId, String... roles) {
        jdbc.update("INSERT INTO app_user (id, name, status, created_at)"
            + " VALUES (?, ?, 'ACTIVE', NOW(3))", userId, "用户" + userId);
        for (String role : roles) {
            jdbc.update("INSERT INTO user_role (user_id, role) VALUES (?, ?)", userId, role);
        }
    }

    private void givenMatrix(long subsystemId, String userId, String role) {
        jdbc.update("INSERT INTO subsystem_role (subsystem_id, user_id, role) VALUES (?, ?, ?)",
            subsystemId, userId, role);
    }

    private String statusOf(long id) {
        return jdbc.queryForObject("SELECT status FROM subsystem WHERE id = ?", String.class, id);
    }
}

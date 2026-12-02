package com.sf.release.resource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Task 11 defect 1: an {@code OFFLINE} system is terminal and read-only, so its four system-level
 * writes are refused with {@link com.sf.release.common.BizError#STATE_NOT_ALLOWED} (40001) — not a
 * permission code, because the caller does hold the role. The writes are:
 *
 * <ul>
 *   <li>base info ({@code PUT /subsystems/{id}}),</li>
 *   <li>level ({@code PUT /subsystems/{id}/level}),</li>
 *   <li>the subsystem-scope release window ({@code PUT /api/v1/windows}),</li>
 *   <li>the duty matrix, per role ({@code PUT /api/v1/matrix/{id}/roles/{role}}) and as a whole
 *       ({@code PUT /api/v1/matrix?subsystemId=}).</li>
 * </ul>
 *
 * <p>Every rejected write must leave the row untouched. {@code DRAFT} and {@code ONLINE} keep
 * succeeding for the authorised caller, so the guard is a state restriction, not a blanket deny.
 * The {@code OFFLINE} state is seeded directly with JDBC: the offline endpoint refuses while any
 * work of the system is still in flight.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SystemOfflineReadOnlyTest {

    private static final String USER_HEADER = "X-User-Id";
    private static final String MASTER = "ro-master";
    private static final String ADMIN = "ro-admin";
    private static final String NEWCOMER = "ro-new";
    private static final String OWNER = "ro-owner";
    private static final int STATE_NOT_ALLOWED = 40001;

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void resetFixtures() {
        jdbc.update("DELETE FROM notification");
        jdbc.update("DELETE FROM audit_log");
        jdbc.update("DELETE FROM window_exception");
        jdbc.update("DELETE FROM window_rule");
        jdbc.update("DELETE FROM release_window");
        jdbc.update("DELETE FROM subsystem_role");
        jdbc.update("DELETE FROM deploy_unit");
        jdbc.update("DELETE FROM subsystem");
        jdbc.update("DELETE FROM user_scope WHERE user_id LIKE 'ro-%'");
        jdbc.update("DELETE FROM user_role WHERE user_id LIKE 'ro-%'");
        jdbc.update("DELETE FROM app_user WHERE id LIKE 'ro-%'");

        givenUser(MASTER);
        // ADMIN carries setting:manage (and allUnits), which the bulk matrix endpoint requires.
        givenUser(ADMIN, "ADMIN");
        givenUser(NEWCOMER);
        givenUser(OWNER);
    }

    // ------------------------------------------------------------------ base info

    @Test
    void base_info_edit_of_an_offline_system_is_refused_and_changes_nothing() throws Exception {
        long id = givenSystem("RO-BASE-OFF", "OFFLINE", "L2");
        givenMatrix(id, MASTER, "OPS_MASTER");

        updateBaseInfo(id, "RO-BASE-OFF-NEW")
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(STATE_NOT_ALLOWED))
            .andExpect(jsonPath("$.message").value(containsString("系统已下线")))
            .andExpect(jsonPath("$.data.subsystemId").value(id));

        assertThat(nameOf(id)).isEqualTo("RO-BASE-OFF");
    }

    @ParameterizedTest
    @ValueSource(strings = {"DRAFT", "ONLINE"})
    void base_info_edit_still_succeeds_while_draft_or_online(String status) throws Exception {
        long id = givenSystem("RO-BASE-" + status, status, "L2");
        givenMatrix(id, MASTER, "OPS_MASTER");

        updateBaseInfo(id, "RO-BASE-" + status + "-NEW")
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0));

        assertThat(nameOf(id)).isEqualTo("RO-BASE-" + status + "-NEW");
    }

    // ------------------------------------------------------------------ level

    @Test
    void level_change_of_an_offline_system_is_refused_and_changes_nothing() throws Exception {
        long id = givenSystem("RO-LEVEL-OFF", "OFFLINE", "L2");
        givenMatrix(id, MASTER, "OPS_MASTER");

        updateLevel(id, "L1")
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(STATE_NOT_ALLOWED))
            .andExpect(jsonPath("$.message").value(containsString("系统已下线")))
            .andExpect(jsonPath("$.data.subsystemId").value(id));

        assertThat(levelOf(id)).isEqualTo("L2");
    }

    @ParameterizedTest
    @ValueSource(strings = {"DRAFT", "ONLINE"})
    void level_change_still_succeeds_while_draft_or_online(String status) throws Exception {
        long id = givenSystem("RO-LEVEL-" + status, status, "L2");
        givenMatrix(id, MASTER, "OPS_MASTER");

        updateLevel(id, "L1")
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0));

        assertThat(levelOf(id)).isEqualTo("L1");
    }

    // ------------------------------------------------------------------ subsystem window

    @Test
    void subsystem_window_save_of_an_offline_system_is_refused_and_writes_no_row()
            throws Exception {
        long id = givenSystem("RO-WIN-OFF", "OFFLINE", "L2");
        givenMatrix(id, MASTER, "OPS_MASTER");

        saveSubsystemWindow(id)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(STATE_NOT_ALLOWED))
            .andExpect(jsonPath("$.message").value(containsString("系统已下线")))
            .andExpect(jsonPath("$.data.subsystemId").value(id));

        assertThat(windowCount(id)).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"DRAFT", "ONLINE"})
    void subsystem_window_save_still_succeeds_while_draft_or_online(String status)
            throws Exception {
        long id = givenSystem("RO-WIN-" + status, status, "L2");
        givenMatrix(id, MASTER, "OPS_MASTER");

        saveSubsystemWindow(id)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.scope").value("SUBSYSTEM"));

        assertThat(windowCount(id)).isEqualTo(1);
    }

    // ------------------------------------------------------------------ matrix

    @Test
    void per_role_matrix_save_of_an_offline_system_is_refused_and_keeps_the_matrix()
            throws Exception {
        long id = givenSystem("RO-MX-OFF", "OFFLINE", "L2");
        givenMatrix(id, MASTER, "OPS_MASTER");
        givenMatrix(id, NEWCOMER, "PRIMARY_OPS");

        saveRole(id, "PRIMARY_OPS", MASTER)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(STATE_NOT_ALLOWED))
            .andExpect(jsonPath("$.message").value(containsString("系统已下线")))
            .andExpect(jsonPath("$.data.subsystemId").value(id));

        assertThat(roleMembers(id, "PRIMARY_OPS")).containsExactly(NEWCOMER);
        assertThat(roleMembers(id, "OPS_MASTER")).containsExactly(MASTER);
    }

    @ParameterizedTest
    @ValueSource(strings = {"DRAFT", "ONLINE"})
    void per_role_matrix_save_still_succeeds_while_draft_or_online(String status) throws Exception {
        long id = givenSystem("RO-MX-" + status, status, "L2");
        givenMatrix(id, MASTER, "OPS_MASTER");
        givenMatrix(id, NEWCOMER, "PRIMARY_OPS");

        saveRole(id, "PRIMARY_OPS", MASTER)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0));

        assertThat(roleMembers(id, "PRIMARY_OPS")).containsExactly(NEWCOMER);
    }

    @Test
    void bulk_matrix_save_of_an_offline_system_is_refused_and_keeps_the_matrix()
            throws Exception {
        long id = givenSystem("RO-MX-BULK-OFF", "OFFLINE", "L2");
        givenMatrix(id, MASTER, "OPS_MASTER");

        saveWholeMatrix(id)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(STATE_NOT_ALLOWED))
            .andExpect(jsonPath("$.message").value(containsString("系统已下线")))
            .andExpect(jsonPath("$.data.subsystemId").value(id));

        assertThat(roleMembers(id, "OPS_MASTER")).containsExactly(MASTER);
        assertThat(roleMembers(id, "DEV")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"DRAFT", "ONLINE"})
    void bulk_matrix_save_still_succeeds_while_draft_or_online(String status) throws Exception {
        long id = givenSystem("RO-MX-BULK-" + status, status, "L2");
        givenMatrix(id, MASTER, "OPS_MASTER");

        saveWholeMatrix(id)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0));

        assertThat(roleMembers(id, "OPS_MASTER")).containsExactly(MASTER);
        assertThat(roleMembers(id, "DEV")).containsExactly(NEWCOMER);
    }

    // ------------------------------------------------------------------ fixture helpers

    private org.springframework.test.web.servlet.ResultActions updateBaseInfo(long id, String name)
            throws Exception {
        return mvc.perform(put("/subsystems/{id}", id)
            .header(USER_HEADER, MASTER)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"name\":\"" + name + "\",\"ownerId\":\"" + OWNER + "\"}"));
    }

    private org.springframework.test.web.servlet.ResultActions updateLevel(long id, String level)
            throws Exception {
        return mvc.perform(put("/subsystems/{id}/level", id)
            .header(USER_HEADER, MASTER)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"level\":\"" + level + "\"}"));
    }

    private org.springframework.test.web.servlet.ResultActions saveSubsystemWindow(long id)
            throws Exception {
        return mvc.perform(put("/api/v1/windows")
            .header(USER_HEADER, MASTER)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"scope\":\"SUBSYSTEM\",\"scopeId\":" + id + ",\"enabled\":true,"
                + "\"rules\":[{\"dayOfWeek\":1,\"start\":\"09:00\",\"end\":\"18:00\"}],"
                + "\"exceptions\":[]}"));
    }

    private org.springframework.test.web.servlet.ResultActions saveRole(long id, String role,
                                                                        String caller)
            throws Exception {
        return mvc.perform(put("/api/v1/matrix/{id}/roles/{role}", id, role)
            .header(USER_HEADER, caller)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"userIds\":[\"" + NEWCOMER + "\"]}"));
    }

    /**
     * The bulk matrix endpoint requires {@code setting:manage}, which the platform ADMIN holds;
     * the caller must also be unrestricted, which ADMIN is.
     */
    private org.springframework.test.web.servlet.ResultActions saveWholeMatrix(long id)
            throws Exception {
        return mvc.perform(put("/api/v1/matrix")
            .param("subsystemId", String.valueOf(id))
            .header(USER_HEADER, ADMIN)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"rows\":[{\"role\":\"OPS_MASTER\",\"userId\":\"" + MASTER + "\"},"
                + "{\"role\":\"DEV\",\"userId\":\"" + NEWCOMER + "\"}]}"));
    }

    private long givenSystem(String name, String status, String level) {
        jdbc.update("INSERT INTO subsystem (name, owner_id, status, level, created_at, updated_at)"
            + " VALUES (?, ?, ?, ?, NOW(3), NOW(3))", name, OWNER, status, level);
        Long id = jdbc.queryForObject("SELECT id FROM subsystem WHERE name = ?", Long.class, name);
        return id == null ? 0L : id;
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

    private String nameOf(long id) {
        return jdbc.queryForObject("SELECT name FROM subsystem WHERE id = ?", String.class, id);
    }

    private String levelOf(long id) {
        return jdbc.queryForObject("SELECT level FROM subsystem WHERE id = ?", String.class, id);
    }

    private int windowCount(long subsystemId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM release_window"
            + " WHERE scope = 'SUBSYSTEM' AND scope_id = ?", Integer.class, subsystemId);
        return count == null ? 0 : count;
    }

    private List<String> roleMembers(long subsystemId, String role) {
        return jdbc.queryForList("SELECT user_id FROM subsystem_role"
            + " WHERE subsystem_id = ? AND role = ? ORDER BY user_id", String.class,
            subsystemId, role);
    }
}

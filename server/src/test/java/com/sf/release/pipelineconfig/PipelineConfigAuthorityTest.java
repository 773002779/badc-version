package com.sf.release.pipelineconfig;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The pipeline configuration follows the same duty-matrix authority as the rest of the unit
 * (system lifecycle / unit layout task 6): its four operations roles read and write the unit's
 * parameters, ADMIN and a plain {@code DEV} matrix member only read, and an {@code OFFLINE} system
 * refuses every write even for its operations roles.
 *
 * <p>Reading is intentionally wider than writing: any caller with data scope (matrix membership or
 * a unit scope row) may read the configuration, so the DEV/TEST/PM pages of tasks 9/10 can show it.
 * A caller with neither scope nor matrix membership is still refused with 40009.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PipelineConfigAuthorityTest {

    private static final String USER_HEADER = "X-User-Id";
    private static final String PATH = "/api/v1/units/{unitId}/pipeline-config";

    private static final List<String> OPS_ROLES =
        List.of("OPS_LEAD", "OPS_MASTER", "PRIMARY_OPS", "BACKUP_OPS");

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    private long subsystemId;
    private long unitId;

    @BeforeEach
    void setUp() {
        PipelineConfigFixtures.clean(jdbc);
        PipelineConfigFixtures.givenUser(jdbc, PipelineConfigFixtures.OWNER);
        subsystemId = PipelineConfigFixtures.givenSubsystem(jdbc, "p6c-auth");
        unitId = PipelineConfigFixtures.givenUnit(jdbc, subsystemId, "p6c-auth-api");
    }

    @Test
    void every_ops_role_reads_and_writes_the_unit_parameters() throws Exception {
        for (String role : OPS_ROLES) {
            String userId = "p6c-ops-" + role.toLowerCase();
            givenMatrix(userId, role);
            long roleUnitId = PipelineConfigFixtures.givenUnit(jdbc, subsystemId,
                "p6c-auth-" + role.toLowerCase());

            mvc.perform(get(PATH, roleUnitId).header(USER_HEADER, userId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.configured").value(false));

            mvc.perform(put(PATH, roleUnitId).header(USER_HEADER, userId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(body("false", "15", "3", "REVERSE")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.buildTimeoutMinutes").value(15))
                .andExpect(jsonPath("$.data.updatedBy").value(userId));

            assertThat(configRows(roleUnitId)).isEqualTo(1);
        }
    }

    @Test
    void admin_may_read_but_not_write() throws Exception {
        PipelineConfigFixtures.givenUser(jdbc, PipelineConfigFixtures.ADMIN, "ADMIN");

        mvc.perform(get(PATH, unitId).header(USER_HEADER, PipelineConfigFixtures.ADMIN))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0));

        mvc.perform(put(PATH, unitId).header(USER_HEADER, PipelineConfigFixtures.ADMIN)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("false", "15", "3", "REVERSE")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40009));

        assertThat(configRows(unitId)).isZero();
    }

    @Test
    void a_dev_matrix_member_may_read_but_not_write() throws Exception {
        String userId = "p6c-dev-reader";
        givenMatrix(userId, "DEV");

        mvc.perform(get(PATH, unitId).header(USER_HEADER, userId))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.unitId").value(unitId));

        mvc.perform(put(PATH, unitId).header(USER_HEADER, userId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("false", "15", "3", "REVERSE")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40009));

        assertThat(configRows(unitId)).isZero();
    }

    @Test
    void a_caller_with_neither_scope_nor_matrix_membership_is_refused_both_ways() throws Exception {
        String userId = "p6c-outsider";
        PipelineConfigFixtures.givenUser(jdbc, userId);

        mvc.perform(get(PATH, unitId).header(USER_HEADER, userId))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40009));

        mvc.perform(put(PATH, unitId).header(USER_HEADER, userId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("false", "15", "3", "REVERSE")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40009));
    }

    @Test
    void an_offline_system_is_read_only_even_for_its_ops_roles() throws Exception {
        jdbc.update("UPDATE subsystem SET status = 'OFFLINE' WHERE id = ?", subsystemId);

        for (String role : OPS_ROLES) {
            String userId = "p6c-offline-" + role.toLowerCase();
            givenMatrix(userId, role);

            mvc.perform(get(PATH, unitId).header(USER_HEADER, userId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

            mvc.perform(put(PATH, unitId).header(USER_HEADER, userId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(body("false", "15", "3", "REVERSE")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(40009));
        }
        assertThat(configRows(unitId)).isZero();
    }

    /**
     * The write authority is derived from the loaded unit's subsystem: an operations role on
     * subsystem A must not save the configuration of a unit of subsystem B, even when the caller
     * has unit scope on it (so the refusal is the authority check, not the scope guard).
     */
    @Test
    void an_ops_member_of_another_system_cannot_save() throws Exception {
        long ownSystem = subsystemId;
        long foreignSystem = PipelineConfigFixtures.givenSubsystem(jdbc, "p6c-auth-foreign");
        long foreignUnit = PipelineConfigFixtures.givenUnit(jdbc, foreignSystem,
            "p6c-auth-foreign-api");
        String userId = "p6c-cross-a";
        givenMatrix(userId, "PRIMARY_OPS");
        assertThat(ownSystem).isNotEqualTo(foreignSystem);
        PipelineConfigFixtures.givenScope(jdbc, userId, foreignUnit);

        mvc.perform(get(PATH, foreignUnit).header(USER_HEADER, userId))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.unitId").value(foreignUnit));

        mvc.perform(put(PATH, foreignUnit).header(USER_HEADER, userId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("false", "15", "3", "REVERSE")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(40009));

        assertThat(configRows(foreignUnit))
            .as("a cross-system save writes no row")
            .isZero();
    }

    // ------------------------------------------------------------------ helpers

    private void givenMatrix(String userId, String role) {
        PipelineConfigFixtures.givenUser(jdbc, userId);
        jdbc.update("INSERT INTO subsystem_role (subsystem_id, user_id, role, created_at)"
            + " VALUES (?, ?, ?, NOW(3))", subsystemId, userId, role);
    }

    private static String body(String envChecksEnabled, String build, String deploy, String order) {
        return "{\"envChecksEnabled\":\"" + envChecksEnabled + "\",\"buildTimeoutMinutes\":\""
            + build + "\",\"deployTimeoutMinutes\":\"" + deploy + "\",\"batchOrder\":\"" + order
            + "\"}";
    }

    private int configRows(long id) {
        Integer rows = jdbc.queryForObject(
            "SELECT COUNT(*) FROM unit_pipeline_config WHERE unit_id = ?", Integer.class, id);
        return rows == null ? 0 : rows;
    }
}

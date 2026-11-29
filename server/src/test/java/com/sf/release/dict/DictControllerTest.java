package com.sf.release.dict;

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

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP seam of the dictionary endpoints (tech design slice 4-1): any logged-in employee reads
 * the picker list (a release form needs the vendor options before any permission question),
 * while the write endpoints ({@code PUT}, {@code DELETE}) require {@code dict:manage}, granted by
 * the duty matrix's 运维组长 (OPS_MASTER) — the platform ADMIN holds no business operation (V39).
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DictControllerTest {

    private static final String USER_HEADER = "X-User-Id";
    private static final String ADMIN = "dict-ctl-admin";
    private static final String DEV = "dict-ctl-dev";

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM audit_log");
        DictAppServiceTest.cleanDicts(jdbc);
        jdbc.update("DELETE FROM subsystem_role");
        jdbc.update("DELETE FROM subsystem WHERE name = ?", "DICT-MX-SYS");
        jdbc.update("DELETE FROM user_role WHERE user_id IN (?, ?)", ADMIN, DEV);
        jdbc.update("DELETE FROM app_user WHERE id IN (?, ?)", ADMIN, DEV);
        givenUser(ADMIN, "ADMIN");
        givenUser(DEV, "DEV");
        // dict:manage comes from the duty matrix's OPS_MASTER; the ADMIN role alone no longer
        // opens the write endpoint (V39).
        givenMatrixRole(ADMIN, "OPS_MASTER");
        DictAppServiceTest.insertDict(jdbc, "DEPLOY_ENV", "AWS", "亚马逊云", 4, 1);
        DictAppServiceTest.insertDict(jdbc, "DEPLOY_ENV", "PRIVATE", "私有云", 6, 0);
        DictAppServiceTest.insertDict(jdbc, "BUSINESS_LINE", "BANK", "银行", 1, 1);
    }

    @AfterEach
    void tearDown() {
        jdbc.update("DELETE FROM audit_log");
        jdbc.update("DELETE FROM subsystem_role");
        jdbc.update("DELETE FROM subsystem WHERE name = ?", "DICT-MX-SYS");
        jdbc.update("DELETE FROM user_role WHERE user_id IN (?, ?)", ADMIN, DEV);
        jdbc.update("DELETE FROM app_user WHERE id IN (?, ?)", ADMIN, DEV);
        DictAppServiceTest.resetDicts(jdbc);
    }

    // ------------------------------------------------------------------ reads

    @Test
    void a_logged_in_employee_reads_only_the_enabled_entries_of_the_requested_type()
            throws Exception {
        mvc.perform(get("/api/v1/dicts").queryParam("type", "DEPLOY_ENV")
                .header(USER_HEADER, DEV))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.length()").value(1))
            .andExpect(jsonPath("$.data[0].id").isNotEmpty())
            .andExpect(jsonPath("$.data[0].dictType").value("DEPLOY_ENV"))
            .andExpect(jsonPath("$.data[0].code").value("AWS"))
            .andExpect(jsonPath("$.data[0].label").value("亚马逊云"))
            .andExpect(jsonPath("$.data[0].sort").value(4))
            .andExpect(jsonPath("$.data[0].enabled").value(true));

        mvc.perform(get("/api/v1/dicts").queryParam("type", "BUSINESS_LINE")
                .header(USER_HEADER, DEV))
            .andExpect(jsonPath("$.data.length()").value(1))
            .andExpect(jsonPath("$.data[0].code").value("BANK"));

        mvc.perform(get("/api/v1/dicts").queryParam("type", "VENDOR")
                .header(USER_HEADER, DEV))
            .andExpect(jsonPath("$.code").value(40000));
    }

    @Test
    void include_disabled_is_manage_only_and_then_returns_the_disabled_rows() throws Exception {
        mvc.perform(get("/api/v1/dicts")
                .queryParam("type", "DEPLOY_ENV")
                .queryParam("includeDisabled", "true")
                .header(USER_HEADER, DEV))
            .andExpect(jsonPath("$.code").value(40009))
            .andExpect(jsonPath("$.data.perm").value("dict:manage"));

        mvc.perform(get("/api/v1/dicts")
                .queryParam("type", "DEPLOY_ENV")
                .queryParam("includeDisabled", "true")
                .header(USER_HEADER, ADMIN))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.length()").value(2))
            .andExpect(jsonPath("$.data[0].code").value("AWS"))
            .andExpect(jsonPath("$.data[1].code").value("PRIVATE"))
            .andExpect(jsonPath("$.data[1].enabled").value(false));
    }

    // ------------------------------------------------------------------ permission gate

    @Test
    void mutations_require_dict_manage() throws Exception {
        long id = DictAppServiceTest.insertDict(jdbc, "DEPLOY_ENV", "ALI", "阿里云", 2, 1);

        mvc.perform(put("/api/v1/dicts")
                .header(USER_HEADER, DEV)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"dictType\":\"DEPLOY_ENV\",\"code\":\"HUAWEI\","
                    + "\"label\":\"华为云\",\"sort\":1}"))
            .andExpect(jsonPath("$.code").value(40009))
            .andExpect(jsonPath("$.data.perm").value("dict:manage"));

        mvc.perform(delete("/api/v1/dicts/" + id).header(USER_HEADER, DEV))
            .andExpect(jsonPath("$.code").value(40009));
    }

    // ------------------------------------------------------------------ writes

    @Test
    void put_with_dict_manage_saves_the_entry_and_orders_it_into_the_picker() throws Exception {
        mvc.perform(put("/api/v1/dicts")
                .header(USER_HEADER, ADMIN)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"dictType\":\"DEPLOY_ENV\",\"code\":\"HUAWEI\","
                    + "\"label\":\"华为云\",\"sort\":1}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0))
            .andExpect(jsonPath("$.data.id").isNotEmpty())
            .andExpect(jsonPath("$.data.dictType").value("DEPLOY_ENV"))
            .andExpect(jsonPath("$.data.code").value("HUAWEI"))
            .andExpect(jsonPath("$.data.label").value("华为云"))
            .andExpect(jsonPath("$.data.sort").value(1))
            .andExpect(jsonPath("$.data.enabled").value(true));

        mvc.perform(get("/api/v1/dicts").queryParam("type", "DEPLOY_ENV")
                .header(USER_HEADER, DEV))
            .andExpect(jsonPath("$.data.length()").value(2))
            .andExpect(jsonPath("$.data[0].code").value("HUAWEI"))
            .andExpect(jsonPath("$.data[1].code").value("AWS"));

        // A duplicate code inside the same type answers 40002 (CONFLICT).
        mvc.perform(put("/api/v1/dicts")
                .header(USER_HEADER, ADMIN)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"dictType\":\"DEPLOY_ENV\",\"code\":\"AWS\","
                    + "\"label\":\"亚马逊云\",\"sort\":9}"))
            .andExpect(jsonPath("$.code").value(40002));
    }

    @Test
    void delete_with_dict_manage_removes_the_entry() throws Exception {
        long id = jdbc.queryForObject(
            "SELECT id FROM app_dict WHERE dict_type = 'DEPLOY_ENV' AND code = 'AWS'", Long.class);

        mvc.perform(delete("/api/v1/dicts/" + id).header(USER_HEADER, ADMIN))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(0));

        Integer count = jdbc.queryForObject(
            "SELECT COUNT(*) FROM app_dict WHERE id = ?", Integer.class, id);
        assertThat(count).isZero();
    }

    private void givenUser(String userId, String... roles) {
        jdbc.update("INSERT INTO app_user (id, name, status, created_at)"
            + " VALUES (?, ?, 'ACTIVE', NOW(3))", userId, "用户" + userId);
        for (String role : roles) {
            jdbc.update("INSERT INTO user_role (user_id, role) VALUES (?, ?)", userId, role);
        }
    }

    /** Grants a matrix role on a unit-less subsystem: permissions only, no data scope needed. */
    private void givenMatrixRole(String userId, String role) {
        jdbc.update("INSERT INTO subsystem (name, owner_id, status, created_at, updated_at)"
            + " VALUES ('DICT-MX-SYS', ?, 'ACTIVE', NOW(3), NOW(3))", userId);
        Long matrixSystem = jdbc.queryForObject(
            "SELECT id FROM subsystem WHERE name = 'DICT-MX-SYS'", Long.class);
        jdbc.update("INSERT INTO subsystem_role (subsystem_id, user_id, role) VALUES (?, ?, ?)",
            matrixSystem, userId, role);
    }
}

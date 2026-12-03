package com.sf.release.pipeline;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sf.release.ReleaseApplication;
import com.sf.release.application.GateCheckService;
import com.sf.release.application.GateService;
import com.sf.release.application.GateWaiverService;
import com.sf.release.domain.engine.GateCheckOutcome;
import com.sf.release.domain.gate.Severity;
import com.sf.release.domain.pipeline.NodeTaskStatus;
import com.sf.release.domain.pipeline.NodeType;
import com.sf.release.domain.pipeline.PipelineOrchestrator;
import com.sf.release.domain.pipeline.TaskType;
import com.sf.release.domain.pipeline.port.DistributedLock;
import com.sf.release.infra.job.GateReconcileJob;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Advisory publish, end to end: a {@code DRAFT} system's real BUILD → TEST_DEPLOY → VERIFY run
 * must still <strong>generate and record</strong> the checks, let a failing check and a failing
 * test be recorded, reach {@code GATE_PENDING}, and allow {@code submit-prod}. The same fixture
 * flipped to {@code ONLINE} blocks exactly as before ({@code GATE_FAILED}, submit refused).
 *
 * <p>The item is never seeded as {@code GATE_PENDING}: {@code VerifyNodeHandler.start} used to
 * return early on an advisory system (because {@code verifySatisfied} is unconditionally true on
 * {@code DRAFT}), so no check row was ever written and no {@code GATE_PASS} ever fired. Moving only
 * a hand-seeded item would hide exactly that defect.
 */
@SpringBootTest(classes = {
    ReleaseApplication.class,
    AdvisoryPublishEndToEndTest.StubEngineConfig.class
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AdvisoryPublishEndToEndTest {

    private static final String USER_HEADER = "X-User-Id";
    private static final String OWNER = "adv-e2e-owner";
    private static final String DEV = "adv-e2e-dev";
    private static final String TESTER = "adv-e2e-tester";

    private static final String BRANCH = "release/advisory-e2e";
    private static final String MODULE = "outbound-os/advisory";
    private static final String DIGEST = "sha256:advisory-e2e";
    private static final String COMMIT = "ab".repeat(32);
    private static final LocalDate PLAN_DATE = LocalDate.of(2026, 12, 3);

    private static final String ITEMS = "/api/v1/items";
    private static final String PUBLISH = "/api/v1/items/{itemId}/publish";
    private static final String TEST_FAIL = "/api/v1/items/{itemId}/gate/test-fail";
    private static final String SUBMIT_PROD = "/api/v1/releases/{publishNo}/submit-prod";

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired PipelineOrchestrator orchestrator;
    @Autowired P2BoundaryEndToEndTest.StubEngine engine;
    @Autowired GateCheckService checkService;
    @Autowired GateService gateService;
    @Autowired GateWaiverService waiverService;
    @Autowired DistributedLock lock;

    private long subsystemId;
    private long taskId;
    private long unitId;
    private long testDeOne;
    private long testDeTwo;
    private long itemId;
    private long instanceId;
    private String publishNo;

    @BeforeEach
    void publishARealDraftRelease() throws Exception {
        cleanDatabase();
        engine.clear();

        givenUser(OWNER, "OWNER");
        givenUser(DEV, "DEV");
        givenUser(TESTER, "TEST");
        for (String user : List.of(OWNER, DEV, TESTER)) {
            jdbc.update("INSERT INTO user_scope (user_id, scope_type, scope_id)"
                + " VALUES (?, 'ALL', 0)", user);
        }
        givenMatrixRole(DEV, "DEV_LEAD");
        givenMatrixRole(TESTER, "TEST");

        subsystemId = givenSubsystem("SCC-ADVISORY-E2E", "DRAFT");
        taskId = givenTask(subsystemId, "202612-ADVISORY-E2E");
        unitId = givenUnit(subsystemId, "advisory-e2e-api");
        givenMember(taskId, DEV, "DEV");
        givenMember(taskId, TESTER, "TEST");
        givenMember(taskId, OWNER, "OWNER");
        givenBinding(unitId, "BUILD", "P-BUILD-ADV", "{\"branch\":\"" + BRANCH + "\"}");
        givenBinding(unitId, "TEST_DEPLOY", "P-TEST-ADV", null);
        givenBinding(unitId, "PROD_DEPLOY", "P-PROD-ADV", null);
        testDeOne = givenDe(unitId, "TEST", "advisory-sit", 0);
        testDeTwo = givenDe(unitId, "TEST", "advisory-uat", 0);
        givenDe(unitId, "PROD", "advisory-prod", 1);

        itemId = createItem();
        publishNo = publish(itemId);
        instanceId = jdbc.queryForObject(
            "SELECT id FROM pipeline_instance WHERE order_id = (SELECT id FROM release_order"
                + " WHERE publish_no = ?)", Long.class, publishNo);
    }

    @Test
    void a_draft_publish_records_failing_checks_and_test_then_submits_production()
            throws Exception {
        runToChecksRunning();
        assertThat(gateCheckCount())
            .as("an advisory system still generates the checks instead of returning early")
            .isEqualTo(7);

        // The tester records a failure while the checks are still running: on DRAFT that warning
        // must move the item forward, not fail it.
        assertOk(testFail(TESTER, "接口返回 500，阻塞"));
        assertThat(itemStatus()).isEqualTo("GATE_PENDING");
        assertThat(testStatus()).isEqualTo("TEST_FAIL");

        // The engine now reports a high-risk failure too: recorded, still no GATE_FAILED.
        engine.reportAll(GateCheckOutcome.FAILED, Severity.S1);
        pollChecks();

        assertThat(gateCheckStatuses()).hasSize(7).containsOnly("FAIL");
        assertThat(gateStatus()).isEqualTo("CHECK_FAIL");
        assertThat(itemStatus())
            .as("a DRAFT system's failing checks and test are warnings, never GATE_FAILED")
            .isEqualTo("GATE_PENDING");
        assertThat(nodeStatus(NodeType.VERIFY)).isEqualTo("SUCCESS");
        assertThat(instanceStatus()).isEqualTo("PAUSED");
        assertThat(currentNode()).isEqualTo("PROD_DEPLOY");
        assertThat(waiverCount()).as("an advisory gate never raises a waiver").isZero();

        MvcResult submitted = submitProd();
        assertThat(code(submitted)).as(body(submitted)).isZero();
        JsonNode data = data(submitted);
        assertThat(data.path("admitted").asBoolean()).isTrue();
        assertThat(data.path("itemStatus").asText()).isEqualTo("READY");
        assertThat(data.path("chain")).isEmpty();
        assertThat(data.path("snapshot").path("advisory").asBoolean()).isTrue();

        assertThat(jdbc.queryForObject(
            "SELECT COUNT(*) FROM gate_check WHERE item_id = ?", Integer.class, itemId))
            .as("the failing checks stay recorded after submission")
            .isEqualTo(7);
    }

    @Test
    void the_same_release_on_an_online_system_fails_the_item_and_refuses_submission()
            throws Exception {
        jdbc.update("UPDATE subsystem SET status = 'ONLINE' WHERE id = ?", subsystemId);

        runToChecksRunning();
        assertOk(testFail(TESTER, "接口返回 500，阻塞"));
        engine.reportAll(GateCheckOutcome.FAILED, Severity.S1);
        pollChecks();

        assertThat(itemStatus()).isEqualTo("GATE_FAILED");
        assertThat(nodeStatus(NodeType.VERIFY)).isEqualTo("FAILED");
        assertThat(instanceStatus()).isEqualTo("FAILED");

        MvcResult submitted = submitProd();
        assertThat(code(submitted))
            .as("an ONLINE system refuses the same submission")
            .isNotZero();
        assertThat(itemStatus()).isEqualTo("GATE_FAILED");
    }

    // ------------------------------------------------------------------ flow helpers

    /** Drives the real handlers up to "the VERIFY node is running and the checks were triggered". */
    private void runToChecksRunning() {
        orchestrator.advance(instanceId);
        orchestrator.onTaskCompleted(buildTask(TaskType.CODE_CHECK), NodeTaskStatus.SUCCESS,
            null, null);
        orchestrator.onTaskCompleted(buildTask(TaskType.PKG_BUILD), NodeTaskStatus.SUCCESS,
            null, null);
        orchestrator.onTaskCompleted(buildTask(TaskType.IMG_BUILD), NodeTaskStatus.SUCCESS,
            DIGEST, null);
        orchestrator.onTaskCompleted(deployTask(testDeOne), NodeTaskStatus.SUCCESS, null, null);
        orchestrator.onTaskCompleted(deployTask(testDeTwo), NodeTaskStatus.SUCCESS, null, null);

        // On DRAFT the advisory VERIFY node completes as soon as it is entered (and the pipeline
        // pauses at PROD_DEPLOY); on ONLINE it waits for the checks. Both must have triggered the
        // seven checks — the record is what the advisory defect used to skip entirely.
        assertThat(gateCheckCount()).isEqualTo(7);
        assertThat(testReadyAt()).isNotNull();
    }

    /** Runs the gate polling round; the checks are aged so they are due for observation. */
    private void pollChecks() {
        jdbc.update("UPDATE gate_check SET updated_at = DATE_SUB(UTC_TIMESTAMP(3),"
            + " INTERVAL 5 MINUTE)");
        new GateReconcileJob(lock, checkService, gateService, waiverService).pollChecks();
    }

    // ------------------------------------------------------------------ HTTP helpers

    private long createItem() throws Exception {
        MvcResult result = mvc.perform(post(ITEMS)
                .header(USER_HEADER, DEV)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(json.createObjectNode()
                    .put("taskId", taskId)
                    .put("unitId", unitId)
                    .put("version", "advisory 端到端")
                    .put("planReleaseDate", PLAN_DATE.toString())
                    .put("sourceBranch", BRANCH))))
            .andReturn();
        assertThat(code(result)).as(body(result)).isZero();
        return data(result).path("itemId").asLong();
    }

    private String publish(long item) throws Exception {
        MvcResult result = mvc.perform(post(PUBLISH, item).header(USER_HEADER, DEV)).andReturn();
        assertThat(code(result)).as(body(result)).isZero();
        return data(result).path("publishNo").asText();
    }

    private MvcResult submitProd() throws Exception {
        return mvc.perform(post(SUBMIT_PROD, publishNo)
                .header(USER_HEADER, DEV)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                    "plannedReleaseTime", Instant.now().plusSeconds(3600).toString(),
                    "oaTicketNo", "OA-ADVISORY-E2E-1"))))
            .andReturn();
    }

    private int testFail(String user, String reason) throws Exception {
        return code(mvc.perform(post(TEST_FAIL, itemId)
            .header(USER_HEADER, user)
            .contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("reason", reason)))).andReturn());
    }

    private void assertOk(int code) {
        assertThat(code).as("the call should succeed").isZero();
    }

    private int code(MvcResult result) throws Exception {
        return json.readTree(body(result)).path("code").asInt();
    }

    private JsonNode data(MvcResult result) throws Exception {
        return json.readTree(body(result)).path("data");
    }

    private static String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString();
    }

    // ------------------------------------------------------------------ database helpers

    private long buildTask(TaskType type) {
        Long id = jdbc.queryForObject(
            "SELECT id FROM node_task WHERE instance_id = ? AND node_type = 'BUILD'"
                + " AND task_type = ?", Long.class, instanceId, type.name());
        return id == null ? 0L : id;
    }

    private long deployTask(long deId) {
        Long id = jdbc.queryForObject(
            "SELECT id FROM node_task WHERE instance_id = ? AND node_type = 'TEST_DEPLOY'"
                + " AND target_id = ?", Long.class, instanceId, deId);
        return id == null ? 0L : id;
    }

    private String nodeStatus(NodeType type) {
        return jdbc.queryForObject(
            "SELECT status FROM pipeline_node WHERE instance_id = ? AND node_type = ?",
            String.class, instanceId, type.name());
    }

    private String instanceStatus() {
        return jdbc.queryForObject("SELECT status FROM pipeline_instance WHERE id = ?",
            String.class, instanceId);
    }

    private String currentNode() {
        return jdbc.queryForObject("SELECT current_node FROM pipeline_instance WHERE id = ?",
            String.class, instanceId);
    }

    private Instant testReadyAt() {
        java.sql.Timestamp value = jdbc.queryForObject(
            "SELECT test_ready_at FROM pipeline_instance WHERE id = ?",
            java.sql.Timestamp.class, instanceId);
        return value == null ? null : value.toInstant();
    }

    private String itemStatus() {
        return jdbc.queryForObject("SELECT status FROM release_item WHERE id = ?", String.class,
            itemId);
    }

    private String gateStatus() {
        return jdbc.queryForObject("SELECT gate_status FROM release_item WHERE id = ?",
            String.class, itemId);
    }

    private String testStatus() {
        return jdbc.queryForObject("SELECT test_status FROM release_item WHERE id = ?",
            String.class, itemId);
    }

    private int gateCheckCount() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM gate_check WHERE item_id = ?",
            Integer.class, itemId);
        return count == null ? 0 : count;
    }

    private List<String> gateCheckStatuses() {
        return jdbc.queryForList("SELECT status FROM gate_check WHERE item_id = ? ORDER BY id",
            String.class, itemId);
    }

    private int waiverCount() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM gate_waiver WHERE item_id = ?",
            Integer.class, itemId);
        return count == null ? 0 : count;
    }

    private void cleanDatabase() {
        jdbc.update("DELETE FROM approval");
        jdbc.update("DELETE FROM admission_snapshot");
        jdbc.update("DELETE FROM subsystem_role");
        jdbc.update("DELETE FROM gate_waiver");
        jdbc.update("DELETE FROM gate_check");
        jdbc.update("DELETE FROM node_task");
        jdbc.update("DELETE FROM pipeline_node");
        jdbc.update("DELETE FROM pipeline_instance");
        jdbc.update("DELETE FROM release_order");
        jdbc.update("DELETE FROM deploy_unit_lock");
        jdbc.update("DELETE FROM release_item");
        jdbc.update("DELETE FROM release_task_member");
        jdbc.update("DELETE FROM release_task");
        jdbc.update("DELETE FROM env_de");
        jdbc.update("DELETE FROM coding_task_binding");
        jdbc.update("DELETE FROM deploy_unit");
        jdbc.update("DELETE FROM subsystem");
        jdbc.update("DELETE FROM user_scope");
        jdbc.update("DELETE FROM user_role");
        jdbc.update("DELETE FROM app_user");
    }

    // ------------------------------------------------------------------ fixtures

    private void givenMatrixRole(String userId, String role) {
        String name = "MX-ADV-" + userId;
        jdbc.update("INSERT INTO subsystem (name, owner_id, status, created_at, updated_at)"
            + " VALUES (?, ?, 'ONLINE', NOW(3), NOW(3))", name, OWNER);
        Long matrixSystem = jdbc.queryForObject(
            "SELECT id FROM subsystem WHERE name = ?", Long.class, name);
        jdbc.update("INSERT INTO subsystem_role (subsystem_id, user_id, role) VALUES (?, ?, ?)",
            matrixSystem, userId, role);
    }

    private void givenUser(String userId, String role) {
        jdbc.update("INSERT INTO app_user (id, name, status, created_at) VALUES (?, ?, 'ACTIVE',"
            + " NOW(3))", userId, "用户" + userId);
        jdbc.update("INSERT INTO user_role (user_id, role) VALUES (?, ?)", userId, role);
    }

    private long givenSubsystem(String name, String status) {
        jdbc.update("INSERT INTO subsystem (name, owner_id, status, created_at, updated_at)"
            + " VALUES (?, ?, ?, NOW(3), NOW(3))", name, OWNER, status);
        Long id = jdbc.queryForObject("SELECT id FROM subsystem WHERE name = ?", Long.class, name);
        return id == null ? 0L : id;
    }

    private long givenTask(long subsystem, String name) {
        jdbc.update("INSERT INTO release_task (subsystem_id, name, creator, purpose,"
                + " plan_finish_date, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, '新功能', ?, 'ACTIVE', NOW(3), NOW(3))",
            subsystem, name, OWNER, PLAN_DATE);
        Long id = jdbc.queryForObject(
            "SELECT id FROM release_task WHERE subsystem_id = ? AND name = ?", Long.class,
            subsystem, name);
        return id == null ? 0L : id;
    }

    private void givenMember(long task, String user, String role) {
        jdbc.update("INSERT INTO release_task_member (task_id, user_id, role, created_at,"
            + " updated_at) VALUES (?, ?, ?, NOW(3), NOW(3))", task, user, role);
    }

    private long givenUnit(long subsystem, String name) {
        jdbc.update("INSERT INTO deploy_unit (subsystem_id, name, type, owner_id,"
                + " framework_template, branch_mode, status, module_path, created_at, updated_at)"
                + " VALUES (?, ?, 'UNIT', ?, 'spring-boot', 'STANDARD', 'ACTIVE', ?,"
                + " NOW(3), NOW(3))",
            subsystem, name, OWNER, MODULE);
        Long id = jdbc.queryForObject(
            "SELECT id FROM deploy_unit WHERE subsystem_id = ? AND name = ?", Long.class,
            subsystem, name);
        return id == null ? 0L : id;
    }

    private void givenBinding(long unit, String kind, String codingTaskId, String paramsJson) {
        jdbc.update("INSERT INTO coding_task_binding (unit_id, task_kind, task_id, params_json,"
                + " enabled, created_at, updated_at) VALUES (?, ?, ?, ?, 1, NOW(3), NOW(3))",
            unit, kind, codingTaskId, paramsJson);
    }

    private long givenDe(long unit, String envKind, String name, int batchNo) {
        jdbc.update("INSERT INTO env_de (unit_id, env_kind, de_name, deploy_batch_no,"
                + " created_at, updated_at) VALUES (?, ?, ?, ?, NOW(3), NOW(3))",
            unit, envKind, name, batchNo);
        Long id = jdbc.queryForObject(
            "SELECT id FROM env_de WHERE unit_id = ? AND de_name = ?", Long.class, unit, name);
        return id == null ? 0L : id;
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class StubEngineConfig {

        @Bean
        @Primary
        P2BoundaryEndToEndTest.StubEngine advisoryE2eStubEngine() {
            return new P2BoundaryEndToEndTest.StubEngine();
        }
    }
}

package com.sf.release.resource;

import com.sf.release.application.DailyReleaseService;
import com.sf.release.application.ItemAppService;
import com.sf.release.application.ItemAppService.CreateItemCmd;
import com.sf.release.application.PublishAppService;
import com.sf.release.application.PublishAppService.PublishResult;
import com.sf.release.application.SubmitProdService;
import com.sf.release.application.UnitAppService;
import com.sf.release.application.UnitAppService.BindingCmd;
import com.sf.release.application.UnitAppService.CreateCmd;
import com.sf.release.application.UnitAppService.EnvDeCmd;
import com.sf.release.common.BizError;
import com.sf.release.common.BizException;
import com.sf.release.common.security.Permissions;
import com.sf.release.domain.matrix.SubsystemRole;
import com.sf.release.domain.pipeline.ExecType;
import com.sf.release.domain.pipeline.port.GitCommitProbe;
import com.sf.release.infra.security.TestUserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 分阶段发布配置校验 (system lifecycle / unit layout task 5) against the real test schema.
 *
 * <p>The same unit can now be exercised up to the test stage before production is configured: a
 * 变更项 only needs {@code BUILD} + its read-only branch, 发起上线 needs {@code BUILD} +
 * {@code TEST_DEPLOY} + a {@code TEST} DE, and only 提交生产 needs {@code PROD_DEPLOY} + a
 * production-family ({@code PROD}/{@code DR}/{@code BLUE}) DE. 日常发布 keeps its own
 * {@code BUILD} + {@code DAILY_DEPLOY}/{@code TEST_DEPLOY} + DE rule.
 *
 * <p>The submit fixtures reach {@code GATE_PENDING} by hand (order + instance + a passing check),
 * exactly like {@code AdmissionServiceTest}; what is under test here is the configuration split,
 * not the pipeline that produced the item.
 */
@SpringBootTest
@ActiveProfiles("test")
class PublishStageConfigTest {

    private static final String OWNER = "01388007";
    private static final String USER = "stage-dev";
    private static final String BRANCH = "release/202612";
    private static final LocalDate PLAN_DATE = LocalDate.of(2026, 12, 10);
    private static final String OA = "OA-STAGE-0001";
    private static final int UNIT_NOT_CONFIGURED_CODE = 40011;

    @Autowired ItemAppService itemService;
    @Autowired PublishAppService publishService;
    @Autowired SubmitProdService submitProdService;
    @Autowired DailyReleaseService dailyService;
    @Autowired UnitAppService unitService;
    @Autowired JdbcTemplate jdbc;
    @MockBean GitCommitProbe commitProbe;

    @BeforeEach
    void setUp() {
        cleanSchema();
        TestUserContext.as(USER, Set.of("ADMIN"),
            Set.of(Permissions.CONTROL_SUBMIT_PROD, Permissions.RELEASE_DAILY));
        givenUser(OWNER);
    }

    @AfterEach
    void tearDown() {
        TestUserContext.clear();
    }

    // ------------------------------------------------------------------ 发起上线: test stage only

    @Test
    void publish_succeeds_with_test_stage_configuration_only() {
        long subsystemId = givenSubsystem("STAGE-PUBLISH", "ONLINE");
        long taskId = givenTask(subsystemId, "STAGE-PUBLISH-TASK");
        long unitId = givenUnit(subsystemId, "stage-publish-api");
        bind(unitId, "BUILD", "P-BUILD");
        bind(unitId, "TEST_DEPLOY", "P-TEST");
        addDe(unitId, "TEST", "stage-publish-sit");
        long itemId = createItem(taskId, unitId);

        PublishResult published = publishService.publish(itemId);

        assertThat(published.pipelineNo()).isNotBlank();
        assertThat(count("release_order")).isEqualTo(1);
        assertThat(count("pipeline_instance")).isEqualTo(1);
        assertThat(itemStatus(itemId)).isEqualTo("BUILDING");
    }

    @Test
    void publish_requires_the_test_deploy_binding() {
        long subsystemId = givenSubsystem("STAGE-NO-TEST-BINDING", "ONLINE");
        long taskId = givenTask(subsystemId, "STAGE-NO-TEST-BINDING-TASK");
        long unitId = givenUnit(subsystemId, "stage-no-test-binding-api");
        bind(unitId, "BUILD", "P-BUILD");
        addDe(unitId, "TEST", "stage-no-test-binding-sit");
        long itemId = createItem(taskId, unitId);

        assertThatThrownBy(() -> publishService.publish(itemId))
            .as("发起上线 needs BUILD + TEST_DEPLOY, and names the missing binding")
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.UNIT_NOT_CONFIGURED);
                assertThat(ex.getError().getCode()).isEqualTo(UNIT_NOT_CONFIGURED_CODE);
                assertThat(ex.getMessage()).contains("缺少 CODING 任务").contains("TEST_DEPLOY");
                assertThat(payload(ex)).containsEntry("missing", List.of("TEST_DEPLOY"));
            });
        assertNothingPublished(itemId);
    }

    @Test
    void publish_requires_a_test_de_even_when_production_is_configured() {
        long subsystemId = givenSubsystem("STAGE-NO-TEST-DE", "ONLINE");
        long taskId = givenTask(subsystemId, "STAGE-NO-TEST-DE-TASK");
        long unitId = givenUnit(subsystemId, "stage-no-test-de-api");
        bind(unitId, "BUILD", "P-BUILD");
        bind(unitId, "TEST_DEPLOY", "P-TEST");
        bind(unitId, "PROD_DEPLOY", "P-PROD");
        addDe(unitId, "PROD", "stage-no-test-de-prod");
        long itemId = createItem(taskId, unitId);

        assertThatThrownBy(() -> publishService.publish(itemId))
            .as("a TEST_DEPLOY node without a TEST DE can never run")
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.UNIT_NOT_CONFIGURED);
                assertThat(ex.getError().getCode()).isEqualTo(UNIT_NOT_CONFIGURED_CODE);
                assertThat(ex.getMessage()).contains("测试环境 DE");
                assertThat(payload(ex)).containsEntry("missing", List.of("TEST_DE"));
            });
        assertNothingPublished(itemId);
    }

    // ------------------------------------------------------------------ 提交生产: production stage

    @Test
    void submit_prod_requires_production_configuration_and_passes_once_it_is_added() {
        long subsystemId = givenSubsystem("STAGE-SUBMIT", "ONLINE");
        long taskId = givenTask(subsystemId, "STAGE-SUBMIT-TASK");
        long unitId = givenUnit(subsystemId, "stage-submit-api");
        bind(unitId, "BUILD", "P-BUILD");
        bind(unitId, "TEST_DEPLOY", "P-TEST");
        addDe(unitId, "TEST", "stage-submit-sit");
        long itemId = createItem(taskId, unitId);
        givenGatePendingRelease(itemId, subsystemId, "PASS", "S3", 0);

        assertThatThrownBy(() -> submitProdService.submit(publishNoOf(itemId), planned(), OA))
            .as("no PROD_DEPLOY binding")
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.UNIT_NOT_CONFIGURED);
                assertThat(ex.getError().getCode()).isEqualTo(UNIT_NOT_CONFIGURED_CODE);
                assertThat(ex.getMessage()).contains("生产部署任务").contains("PROD_DEPLOY");
                assertThat(payload(ex)).containsEntry("missing", List.of("PROD_DEPLOY"));
            });
        assertThat(itemStatus(itemId)).isEqualTo("GATE_PENDING");
        assertThat(count("admission_snapshot")).isZero();

        bind(unitId, "PROD_DEPLOY", "P-PROD");

        assertThatThrownBy(() -> submitProdService.submit(publishNoOf(itemId), planned(), OA))
            .as("PROD_DEPLOY without a production-family DE")
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.UNIT_NOT_CONFIGURED);
                assertThat(ex.getError().getCode()).isEqualTo(UNIT_NOT_CONFIGURED_CODE);
                assertThat(ex.getMessage()).contains("生产族 DE");
                assertThat(payload(ex)).containsEntry("missing", List.of("PROD_DE"));
            });
        assertThat(itemStatus(itemId)).isEqualTo("GATE_PENDING");
        assertThat(count("admission_snapshot")).isZero();

        addDe(unitId, "DR", "stage-submit-dr");

        var view = submitProdService.submit(publishNoOf(itemId), planned(), OA);

        assertThat(view.snapshot()).isNotNull();
        assertThat(view.itemStatus()).isEqualTo("PENDING_APPROVAL");
        assertThat(itemStatus(itemId)).isEqualTo("PENDING_APPROVAL");
        assertThat(count("admission_snapshot")).isEqualTo(1);
    }

    @Test
    void missing_production_configuration_wins_over_an_admission_conflict() {
        long subsystemId = givenSubsystem("STAGE-PRECEDENCE", "ONLINE");
        long taskId = givenTask(subsystemId, "STAGE-PRECEDENCE-TASK");
        long unitId = givenUnit(subsystemId, "stage-precedence-api");
        bind(unitId, "BUILD", "P-BUILD");
        bind(unitId, "TEST_DEPLOY", "P-TEST");
        addDe(unitId, "TEST", "stage-precedence-sit");
        long itemId = createItem(taskId, unitId);
        // Both conditions hold: the production config is missing AND the gate would block (40002).
        givenGatePendingRelease(itemId, subsystemId, "FAIL", "S1", 2);

        assertThatThrownBy(() -> submitProdService.submit(publishNoOf(itemId), planned(), OA))
            .as("the actionable 40011 must not be masked by the admission conflict")
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.UNIT_NOT_CONFIGURED);
                assertThat(ex.getError().getCode()).isEqualTo(UNIT_NOT_CONFIGURED_CODE);
                assertThat(payload(ex)).containsEntry("missing", List.of("PROD_DEPLOY"));
            });
        assertThat(count("admission_snapshot")).isZero();
        assertThat(itemStatus(itemId)).isEqualTo("GATE_PENDING");
    }

    // ------------------------------------------------------------------ 日常发布: its own binding/DE

    @Test
    void daily_release_requires_a_daily_or_test_de() {
        long subsystemId = givenSubsystem("STAGE-DAILY-NO-DE", "ONLINE");
        long taskId = givenTask(subsystemId, "STAGE-DAILY-NO-DE-TASK");
        long unitId = givenUnit(subsystemId, "stage-daily-no-de-api");
        bind(unitId, "BUILD", "P-BUILD");
        bind(unitId, "DAILY_DEPLOY", "P-DAILY");
        long itemId = createItem(taskId, unitId);

        assertThatThrownBy(() -> dailyService.start(itemId))
            .as("the resolved daily kind has no DE")
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.UNIT_NOT_CONFIGURED);
                assertThat(ex.getError().getCode()).isEqualTo(UNIT_NOT_CONFIGURED_CODE);
                assertThat(ex.getMessage()).contains("日常/测试环境 DE");
            });
        assertThat(count("pipeline_instance")).isZero();
    }

    @Test
    void daily_release_requires_a_daily_or_test_deploy_binding() {
        long subsystemId = givenSubsystem("STAGE-DAILY-NO-BINDING", "ONLINE");
        long taskId = givenTask(subsystemId, "STAGE-DAILY-NO-BINDING-TASK");
        long unitId = givenUnit(subsystemId, "stage-daily-no-binding-api");
        bind(unitId, "BUILD", "P-BUILD");
        addDe(unitId, "TEST", "stage-daily-no-binding-sit");
        long itemId = createItem(taskId, unitId);

        assertThatThrownBy(() -> dailyService.start(itemId))
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.UNIT_NOT_CONFIGURED);
                assertThat(ex.getError().getCode()).isEqualTo(UNIT_NOT_CONFIGURED_CODE);
                assertThat(ex.getMessage()).contains("日常部署");
            });
        assertThat(count("pipeline_instance")).isZero();
    }

    @Test
    void daily_release_falls_back_to_the_test_binding_and_test_de() {
        long subsystemId = givenSubsystem("STAGE-DAILY-FALLBACK", "ONLINE");
        long taskId = givenTask(subsystemId, "STAGE-DAILY-FALLBACK-TASK");
        long unitId = givenUnit(subsystemId, "stage-daily-fallback-api");
        bind(unitId, "BUILD", "P-BUILD");
        bind(unitId, "TEST_DEPLOY", "P-TEST");
        addDe(unitId, "TEST", "stage-daily-fallback-sit");
        long itemId = createItem(taskId, unitId);

        var started = dailyService.start(itemId);

        assertThat(started.pipelineNo()).isNotBlank();
        assertThat(jdbc.queryForObject(
            "SELECT exec_type FROM pipeline_instance WHERE id = ?", String.class,
            started.instanceId())).isEqualTo(ExecType.DAILY.name());
    }

    // ------------------------------------------------------------------ fixtures

    private void assertNothingPublished(long itemId) {
        assertThat(count("release_order")).isZero();
        assertThat(count("pipeline_instance")).isZero();
        assertThat(count("deploy_unit_lock")).isZero();
        assertThat(itemStatus(itemId)).isEqualTo("PENDING");
    }

    private long givenSubsystem(String name, String status) {
        jdbc.update("INSERT INTO subsystem (name, owner_id, status, created_at, updated_at)"
            + " VALUES (?, ?, ?, NOW(3), NOW(3))", name, OWNER, status);
        Long id = jdbc.queryForObject("SELECT id FROM subsystem WHERE name = ?", Long.class, name);
        return id == null ? 0L : id;
    }

    private long givenTask(long subsystemId, String name) {
        jdbc.update("INSERT INTO release_task (subsystem_id, name, creator, status, created_at,"
                + " updated_at) VALUES (?, ?, ?, 'ACTIVE', NOW(3), NOW(3))", subsystemId, name,
            OWNER);
        Long id = jdbc.queryForObject("SELECT id FROM release_task WHERE name = ?", Long.class,
            name);
        return id == null ? 0L : id;
    }

    private long givenUnit(long subsystemId, String name) {
        return unitService.create(new CreateCmd(subsystemId, name, OWNER));
    }

    private void bind(long unitId, String kind, String taskId) {
        unitService.bindCodingTasks(unitId, List.of(new BindingCmd(kind, taskId)));
    }

    private void addDe(long unitId, String kind, String deName) {
        unitService.addEnvDe(unitId, new EnvDeCmd(kind, deName));
    }

    private long createItem(long taskId, long unitId) {
        return itemService.create(taskId, new CreateItemCmd(unitId, BRANCH, "阶段配置", PLAN_DATE));
    }

    /**
     * Hand-builds the release the gate would hand over: an order + instance + one gate check, the
     * item in {@code GATE_PENDING} and a complete duty matrix so the submission's own gates are
     * not the variable under test.
     */
    private void givenGatePendingRelease(long itemId, long subsystemId, String checkStatus,
                                         String severity, int issues) {
        String publishNo = "PO-STAGE-" + itemId;
        jdbc.update("INSERT INTO release_order (publish_no, item_id, status, row_version,"
            + " created_at) VALUES (?, ?, 'INIT', 0, NOW(3))", publishNo, itemId);
        Long orderId = jdbc.queryForObject("SELECT id FROM release_order WHERE publish_no = ?",
            Long.class, publishNo);
        jdbc.update("INSERT INTO pipeline_instance (order_id, pipeline_no, exec_type, trigger_type,"
                + " current_node, status, image_digest, commit_sha, start_at, created_at)"
                + " VALUES (?, ?, 'ONLINE', 'INITIAL', 'VERIFY', 'RUNNING', 'sha256:stage',"
                + " '0123456789abcdef0123456789abcdef01234567', NOW(3), NOW(3))",
            orderId, "PL-STAGE-" + itemId);
        jdbc.update("UPDATE release_item SET status = 'GATE_PENDING', gate_status = 'CHECK_PASS',"
            + " test_status = 'TEST_PASS', last_test_pass_by = 'stage-tester',"
            + " last_test_pass_at = NOW(3) WHERE id = ?", itemId);
        jdbc.update("INSERT INTO gate_check (item_id, order_id, check_kind, stage, status, severity,"
                + " issues, attempt, created_at, updated_at)"
                + " VALUES (?, ?, 'SONAR', 'IMAGE', ?, ?, ?, 1, NOW(3), NOW(3))",
            itemId, orderId, checkStatus, severity, issues);
        givenCompleteMatrix(subsystemId);
    }

    /** One holder per nine roles: the completeness gate is not the variable of these tests. */
    private void givenCompleteMatrix(long subsystemId) {
        for (SubsystemRole role : SubsystemRole.values()) {
            String holder = "stage-mx-" + role.name().toLowerCase(Locale.ROOT);
            jdbc.update("INSERT IGNORE INTO app_user (id, name, status, created_at)"
                + " VALUES (?, ?, 'ACTIVE', NOW(3))", holder, "用户" + holder);
            jdbc.update("INSERT INTO subsystem_role (subsystem_id, user_id, role) VALUES (?, ?, ?)",
                subsystemId, holder, role.name());
        }
    }

    private void givenUser(String userId) {
        jdbc.update("INSERT INTO app_user (id, name, status, created_at) VALUES (?, ?, 'ACTIVE',"
            + " NOW(3))", userId, "用户" + userId);
    }

    private String publishNoOf(long itemId) {
        return jdbc.queryForObject("SELECT publish_no FROM release_order WHERE item_id = ?",
            String.class, itemId);
    }

    private String itemStatus(long itemId) {
        return jdbc.queryForObject("SELECT status FROM release_item WHERE id = ?", String.class,
            itemId);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> payload(BizException ex) {
        return (Map<String, Object>) ex.getPayload();
    }

    private long count(String table) {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
        return count == null ? 0L : count;
    }

    private static Instant planned() {
        return Instant.now().plusSeconds(3600);
    }

    private void cleanSchema() {
        jdbc.update("DELETE FROM subsystem_role");
        jdbc.update("DELETE FROM approval");
        jdbc.update("DELETE FROM admission_snapshot");
        jdbc.update("DELETE FROM freeze_event");
        jdbc.update("DELETE FROM gate_waiver");
        jdbc.update("DELETE FROM gate_check");
        jdbc.update("DELETE FROM node_task");
        jdbc.update("DELETE FROM pipeline_node");
        jdbc.update("DELETE FROM pipeline_instance");
        jdbc.update("DELETE FROM deploy_unit_lock");
        jdbc.update("DELETE FROM release_order");
        jdbc.update("DELETE FROM release_item");
        jdbc.update("DELETE FROM release_task_member");
        jdbc.update("DELETE FROM release_task");
        jdbc.update("DELETE FROM env_de");
        jdbc.update("DELETE FROM coding_task_binding");
        jdbc.update("DELETE FROM deploy_unit");
        jdbc.update("DELETE FROM subsystem");
        jdbc.update("DELETE FROM window_exception");
        jdbc.update("DELETE FROM window_rule");
        jdbc.update("DELETE FROM release_window");
        jdbc.update("DELETE FROM user_scope");
        jdbc.update("DELETE FROM user_role");
        jdbc.update("DELETE FROM app_user");
    }
}

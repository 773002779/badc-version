package com.sf.release.resource;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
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
import com.sf.release.domain.pipeline.BatchOrder;
import com.sf.release.domain.pipeline.ExecType;
import com.sf.release.domain.pipeline.PipelineFactory;
import com.sf.release.domain.pipeline.handler.ProdDeployNodeHandler;
import com.sf.release.domain.pipeline.port.GitCommitProbe;
import com.sf.release.domain.pipeline.port.PipelineRepository;
import com.sf.release.domain.resource.EnvDe;
import com.sf.release.infra.repo.EnvDeMapper;
import com.sf.release.infra.repo.po.EnvDePO;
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
    @Autowired ProdDeployNodeHandler prodDeployHandler;
    @Autowired PipelineRepository pipelineRepository;
    @Autowired EnvDeMapper envDeMapper;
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

    /** The positive control of the precedence test: with production configured, 40002 answers. */
    @Test
    void a_fully_configured_unit_with_a_blocking_gate_is_refused_with_40002() {
        long subsystemId = givenSubsystem("STAGE-PRECEDENCE-OK", "ONLINE");
        long taskId = givenTask(subsystemId, "STAGE-PRECEDENCE-OK-TASK");
        long unitId = givenUnit(subsystemId, "stage-precedence-ok-api");
        bind(unitId, "BUILD", "P-BUILD");
        bind(unitId, "TEST_DEPLOY", "P-TEST");
        bind(unitId, "PROD_DEPLOY", "P-PROD");
        addDe(unitId, "TEST", "stage-precedence-ok-sit");
        addDe(unitId, "PROD", "stage-precedence-ok-prod");
        long itemId = createItem(taskId, unitId);
        givenGatePendingRelease(itemId, subsystemId, "FAIL", "S1", 2);

        assertThatThrownBy(() -> submitProdService.submit(publishNoOf(itemId), planned(), OA))
            .as("production is configured now, so the admission conflict is the answer")
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.GATE_BLOCKED);
                assertThat(ex.getError().getCode()).isEqualTo(40002);
            });
        assertThat(count("admission_snapshot")).isZero();
        assertThat(itemStatus(itemId)).isEqualTo("GATE_PENDING");
    }

    @Test
    void resubmit_requires_the_production_configuration_too() {
        long subsystemId = givenSubsystem("STAGE-RESUBMIT-CONFIG", "ONLINE");
        long taskId = givenTask(subsystemId, "STAGE-RESUBMIT-CONFIG-TASK");
        long unitId = givenUnit(subsystemId, "stage-resubmit-config-api");
        bind(unitId, "BUILD", "P-BUILD");
        bind(unitId, "TEST_DEPLOY", "P-TEST");
        addDe(unitId, "TEST", "stage-resubmit-config-sit");
        long itemId = createItem(taskId, unitId);
        PublishResult published = publishService.publish(itemId);
        long instanceId = instanceIdOf(published.pipelineNo());
        jdbc.update("UPDATE release_item SET status = 'REJECTED' WHERE id = ?", itemId);

        assertThatThrownBy(() -> submitProdService.resubmit(publishNoOf(itemId), planned(), OA))
            .as("the resubmit path performs the same production-configuration check")
            .isInstanceOfSatisfying(BizException.class, ex -> {
                assertThat(ex.getError()).isEqualTo(BizError.UNIT_NOT_CONFIGURED);
                assertThat(ex.getError().getCode()).isEqualTo(UNIT_NOT_CONFIGURED_CODE);
                assertThat(payload(ex)).containsEntry("missing", List.of("PROD_DEPLOY"));
            });
        assertThat(count("admission_snapshot")).isZero();
        assertThat(itemStatus(itemId)).isEqualTo("REJECTED");
        assertThat(productionTasks(instanceId)).isEmpty();
    }

    @Test
    void a_library_submission_is_not_checked_for_production_configuration() {
        long subsystemId = givenSubsystem("STAGE-LIB", "ONLINE");
        long taskId = givenTask(subsystemId, "STAGE-LIB-TASK");
        long libUnitId = givenLibUnit(subsystemId, "stage-lib-sdk");
        bind(libUnitId, "BUILD", "P-LIB-BUILD");
        long itemId = createItem(taskId, libUnitId);
        givenGatePendingRelease(itemId, subsystemId, "PASS", "S3", 0);

        // No PROD_DEPLOY binding and no production-family DE: a UNIT item would receive 40011.
        var view = submitProdService.submit(publishNoOf(itemId), planned(), OA);

        assertThat(view.snapshot()).isNotNull();
        assertThat(count("admission_snapshot")).isEqualTo(1);
    }

    // ------------------------------------------------------------------ materialize at submit

    /**
     * The regression this task exists for: a release published before production is configured
     * must still reach the production boundary after production is added. Publishing pre-generates
     * an empty {@code PROD_DEPLOY} node, so the tasks have to appear when the release is submitted;
     * otherwise the handler finds no batch and the instance can never pause at {@code PROD_DEPLOY}.
     */
    @Test
    void publishing_without_production_then_submitting_materializes_the_production_node() {
        long subsystemId = givenSubsystem("STAGE-MATERIALIZE", "ONLINE");
        long taskId = givenTask(subsystemId, "STAGE-MATERIALIZE-TASK");
        long unitId = givenUnit(subsystemId, "stage-materialize-api");
        bind(unitId, "BUILD", "P-BUILD");
        bind(unitId, "TEST_DEPLOY", "P-TEST");
        addDe(unitId, "TEST", "stage-materialize-sit");

        long itemId = createItem(taskId, unitId);
        PublishResult published = publishService.publish(itemId);
        long instanceId = instanceIdOf(published.pipelineNo());
        assertThat(productionTasks(instanceId))
            .as("publish creates the PROD_DEPLOY node with no task while production is unset")
            .isEmpty();

        bind(unitId, "PROD_DEPLOY", "P-PROD");
        long prodDe = addDe(unitId, "PROD", "stage-materialize-prod", 1);
        long drDe = addDe(unitId, "DR", "stage-materialize-dr", 2);
        givenGatePendingOnLatestOrder(itemId, subsystemId, "PASS", "S3", 0);

        var view = submitProdService.submit(publishNoOf(itemId), planned(), OA);

        assertThat(view.snapshot()).isNotNull();
        assertThat(productionTasks(instanceId))
            .as("submit fills the same rows a publish with production configured would generate")
            .containsExactly(prodDe + ":1", drDe + ":2");

        // Drive the real production handler with the same fixture the handler tests use: the
        // earlier nodes already succeeded and the instance is about to run PROD_DEPLOY. Before the
        // fix the node had no task, so the handler found no batch and returned without pausing.
        intoProductionReady(instanceId);
        prodDeployHandler.start(pipelineRepository.loadInstance(instanceId));

        assertThat(instanceStatus(instanceId))
            .as("the instance must stop at the production boundary, not run through it")
            .isEqualTo("PAUSED");
        assertThat(currentNode(instanceId)).isEqualTo("PROD_DEPLOY");
        assertThat(nodeStatus(instanceId, "PROD_DEPLOY")).isEqualTo("RUNNING");
        assertThat(statusReason(instanceId)).contains("等待「执行生产」");
        assertThat(productionTasks(instanceId)).containsExactly(prodDe + ":1", drDe + ":2");
    }

    @Test
    void resubmitting_does_not_duplicate_the_materialized_production_tasks() {
        long subsystemId = givenSubsystem("STAGE-MATERIALIZE-TWICE", "ONLINE");
        long taskId = givenTask(subsystemId, "STAGE-MATERIALIZE-TWICE-TASK");
        long unitId = givenUnit(subsystemId, "stage-materialize-twice-api");
        bind(unitId, "BUILD", "P-BUILD");
        bind(unitId, "TEST_DEPLOY", "P-TEST");
        addDe(unitId, "TEST", "stage-materialize-twice-sit");
        long itemId = createItem(taskId, unitId);
        PublishResult published = publishService.publish(itemId);
        long instanceId = instanceIdOf(published.pipelineNo());
        bind(unitId, "PROD_DEPLOY", "P-PROD");
        addDe(unitId, "PROD", "stage-materialize-twice-prod", 1);
        givenGatePendingOnLatestOrder(itemId, subsystemId, "PASS", "S3", 0);

        submitProdService.submit(publishNoOf(itemId), planned(), OA);
        List<String> afterSubmit = productionTasks(instanceId);
        long taskRowsAfterSubmit = count("node_task");

        // The second write path: a rejected release is resubmitted and runs the materialization
        // again. The node already has its tasks, so it must be a no-op.
        jdbc.update("UPDATE release_item SET status = 'REJECTED' WHERE id = ?", itemId);
        submitProdService.resubmit(publishNoOf(itemId), planned(), OA);

        assertThat(productionTasks(instanceId)).containsExactlyElementsOf(afterSubmit);
        assertThat(count("node_task"))
            .as("a resubmit must not duplicate the production deploy tasks")
            .isEqualTo(taskRowsAfterSubmit);
    }

    @Test
    void an_admission_rejected_submit_does_not_materialize_production_tasks() {
        long subsystemId = givenSubsystem("STAGE-MATERIALIZE-BLOCKED", "ONLINE");
        long taskId = givenTask(subsystemId, "STAGE-MATERIALIZE-BLOCKED-TASK");
        long unitId = givenUnit(subsystemId, "stage-materialize-blocked-api");
        bind(unitId, "BUILD", "P-BUILD");
        bind(unitId, "TEST_DEPLOY", "P-TEST");
        addDe(unitId, "TEST", "stage-materialize-blocked-sit");
        long itemId = createItem(taskId, unitId);
        PublishResult published = publishService.publish(itemId);
        long instanceId = instanceIdOf(published.pipelineNo());

        // The configuration exists, so the 40011 check passes; the admission gate still blocks.
        bind(unitId, "PROD_DEPLOY", "P-PROD");
        addDe(unitId, "PROD", "stage-materialize-blocked-prod", 1);
        givenGatePendingOnLatestOrder(itemId, subsystemId, "FAIL", "S1", 2);

        assertThatThrownBy(() -> submitProdService.submit(publishNoOf(itemId), planned(), OA))
            .isInstanceOfSatisfying(BizException.class, ex ->
                assertThat(ex.getError()).isEqualTo(BizError.GATE_BLOCKED));

        assertThat(productionTasks(instanceId))
            .as("a rejected submission must leave the instance untouched")
            .isEmpty();
        assertThat(count("admission_snapshot")).isZero();
        assertThat(itemStatus(itemId)).isEqualTo("GATE_PENDING");
    }

    @Test
    void production_tasks_are_unchanged_when_production_was_configured_at_publish() {
        long subsystemId = givenSubsystem("STAGE-MATERIALIZE-NATIVE", "ONLINE");
        long taskId = givenTask(subsystemId, "STAGE-MATERIALIZE-NATIVE-TASK");
        long unitId = givenUnit(subsystemId, "stage-materialize-native-api");
        bind(unitId, "BUILD", "P-BUILD");
        bind(unitId, "TEST_DEPLOY", "P-TEST");
        bind(unitId, "PROD_DEPLOY", "P-PROD");
        addDe(unitId, "TEST", "stage-materialize-native-sit");
        long prodDe = addDe(unitId, "PROD", "stage-materialize-native-prod", 1);
        long blueDe = addDe(unitId, "BLUE", "stage-materialize-native-blue", 1);
        long drDe = addDe(unitId, "DR", "stage-materialize-native-dr", 2);
        long itemId = createItem(taskId, unitId);

        PublishResult published = publishService.publish(itemId);
        long instanceId = instanceIdOf(published.pipelineNo());
        List<String> publishedTasks = productionTasks(instanceId);
        assertThat(publishedTasks)
            .as("the publish path still pre-generates the production node (C14 order)")
            .containsExactly(prodDe + ":1", blueDe + ":1", drDe + ":2");

        // The same rows the shared factory produces for this unit, in the same order.
        List<EnvDe> envDes = envDeMapper.selectList(Wrappers.<EnvDePO>lambdaQuery()
                .eq(EnvDePO::getUnitId, unitId))
            .stream()
            .map(EnvDePO::toDomain)
            .toList();
        assertThat(publishedTasks).containsExactlyElementsOf(
            PipelineFactory.productionTasks(envDes, BatchOrder.FORWARD).stream()
                .map(task -> task.targetId() + ":" + task.batchNo())
                .toList());

        // Submitting an instance that already carries its tasks changes nothing.
        long taskRows = count("node_task");
        givenGatePendingOnLatestOrder(itemId, subsystemId, "PASS", "S3", 0);
        submitProdService.submit(publishNoOf(itemId), planned(), OA);

        assertThat(productionTasks(instanceId)).containsExactlyElementsOf(publishedTasks);
        assertThat(count("node_task")).isEqualTo(taskRows);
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

    /** A second-party library unit: it carries artifact coordinates and has no DEs. */
    private long givenLibUnit(long subsystemId, String name) {
        return unitService.create(new CreateCmd(subsystemId, name, "LIB", null, OWNER, null, null,
            null, null, null, null, null, null, null, "com.example", name));
    }

    private void bind(long unitId, String kind, String taskId) {
        unitService.bindCodingTasks(unitId, List.of(new BindingCmd(kind, taskId)));
    }

    private long addDe(long unitId, String kind, String deName) {
        return unitService.addEnvDe(unitId, new EnvDeCmd(kind, deName));
    }

    private long addDe(long unitId, String kind, String deName, int batchNo) {
        return unitService.addEnvDe(unitId, new EnvDeCmd(kind, deName, batchNo));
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
        givenGatePendingOnLatestOrder(itemId, subsystemId, checkStatus, severity, issues);
    }

    /**
     * Puts an already-published release into the state the gate hands over: {@code GATE_PENDING}
     * with a passing/blocking check row on its latest order and a complete duty matrix. Used by the
     * materialization tests, whose instance is the real one published above.
     */
    private void givenGatePendingOnLatestOrder(long itemId, long subsystemId, String checkStatus,
                                               String severity, int issues) {
        jdbc.update("UPDATE release_item SET status = 'GATE_PENDING', gate_status = 'CHECK_PASS',"
            + " test_status = 'TEST_PASS', last_test_pass_by = 'stage-tester',"
            + " last_test_pass_at = NOW(3) WHERE id = ?", itemId);
        Long orderId = jdbc.queryForObject("SELECT id FROM release_order WHERE item_id = ?"
            + " ORDER BY id DESC LIMIT 1", Long.class, itemId);
        jdbc.update("INSERT INTO gate_check (item_id, order_id, check_kind, stage, status, severity,"
                + " issues, attempt, created_at, updated_at)"
                + " VALUES (?, ?, 'SONAR', 'IMAGE', ?, ?, ?, 1, NOW(3), NOW(3))",
            itemId, orderId, checkStatus, severity, issues);
        givenCompleteMatrix(subsystemId);
    }

    /**
     * Moves a freshly published instance to "the earlier nodes succeeded, {@code PROD_DEPLOY} is
     * about to run": the same hand-built state the production handler tests use, so calling the
     * real handler is the exact step the pipeline would take on entering the node.
     */
    private void intoProductionReady(long instanceId) {
        jdbc.update("UPDATE pipeline_instance SET status = 'RUNNING', current_node = 'PROD_DEPLOY',"
            + " image_digest = 'sha256:stage', start_at = NOW(3) WHERE id = ?", instanceId);
        jdbc.update("UPDATE pipeline_node SET status = 'SUCCESS', started_at = NOW(3),"
            + " finished_at = NOW(3) WHERE instance_id = ? AND node_type IN"
            + " ('BUILD', 'TEST_DEPLOY', 'VERIFY')", instanceId);
        jdbc.update("UPDATE pipeline_node SET status = 'RUNNING', started_at = NOW(3)"
            + " WHERE instance_id = ? AND node_type = 'PROD_DEPLOY'", instanceId);
        jdbc.update("UPDATE node_task SET status = 'SUCCESS', started_at = NOW(3),"
            + " finished_at = NOW(3) WHERE instance_id = ? AND node_type IN"
            + " ('BUILD', 'TEST_DEPLOY', 'VERIFY')", instanceId);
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

    private long instanceIdOf(String pipelineNo) {
        Long id = jdbc.queryForObject("SELECT id FROM pipeline_instance WHERE pipeline_no = ?",
            Long.class, pipelineNo);
        return id == null ? 0L : id;
    }

    /** The production deploy tasks as {@code targetId:batchNo}, in the handler's batch order. */
    private List<String> productionTasks(long instanceId) {
        return jdbc.queryForList(
            "SELECT CONCAT(target_id, ':', batch_no) FROM node_task WHERE instance_id = ?"
                + " AND node_type = 'PROD_DEPLOY' ORDER BY batch_no, target_id",
            String.class, instanceId);
    }

    private String instanceStatus(long instanceId) {
        return jdbc.queryForObject("SELECT status FROM pipeline_instance WHERE id = ?",
            String.class, instanceId);
    }

    private String currentNode(long instanceId) {
        return jdbc.queryForObject("SELECT current_node FROM pipeline_instance WHERE id = ?",
            String.class, instanceId);
    }

    private String statusReason(long instanceId) {
        return jdbc.queryForObject("SELECT status_reason FROM pipeline_instance WHERE id = ?",
            String.class, instanceId);
    }

    private String nodeStatus(long instanceId, String nodeType) {
        return jdbc.queryForObject("SELECT status FROM pipeline_node WHERE instance_id = ?"
            + " AND node_type = ?", String.class, instanceId, nodeType);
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

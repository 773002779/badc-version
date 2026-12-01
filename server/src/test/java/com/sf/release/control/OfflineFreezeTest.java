package com.sf.release.control;

import com.sf.release.application.DailyReleaseService;
import com.sf.release.application.ItemAppService;
import com.sf.release.application.ItemAppService.CreateItemCmd;
import com.sf.release.application.PublishAppService;
import com.sf.release.application.ReleaseControlService;
import com.sf.release.application.ReleaseResumeService;
import com.sf.release.application.RerunAppService;
import com.sf.release.application.RollbackService;
import com.sf.release.application.TaskAppService;
import com.sf.release.application.TaskAppService.CreateTaskCmd;
import com.sf.release.common.BizError;
import com.sf.release.common.BizException;
import com.sf.release.common.security.Permissions;
import com.sf.release.infra.security.TestUserContext;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDate;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Every pipeline entry point is frozen once its system is {@code OFFLINE}, and only then: the same
 * calls on a {@code DRAFT} or {@code ONLINE} system reach their next validation layer instead of
 * being answered with the offline guard.
 *
 * <p>The {@code OFFLINE} row is seeded directly (V41 states are staged through JDBC, exactly like
 * the other lifecycle fixtures): the offline endpoint itself refuses to run while anything of the
 * system is still in flight, and these fixtures hold an order and a running instance.
 *
 * <p>The services are called directly, not through MockMvc, matching the existing
 * {@code control}/pipeline service tests. The assertion in the non-offline cases is deliberately
 * about the <em>guard</em>: a later business error (missing binding, not rerunnable, no production
 * version, not paused) is fine, only the offline message may never appear.
 */
@SpringBootTest
@ActiveProfiles("test")
class OfflineFreezeTest {

    private static final String USER = "of-freeze-user";
    private static final String OFFLINE_MESSAGE = "系统已下线，不能再新建或推进流水线";
    private static final String BRANCH = "release/offline";
    private static final LocalDate PLAN_DATE = LocalDate.of(2026, 12, 2);
    private static final String TARGET = "sha256:offline-target";
    private static final String REASON = "线上故障止损";
    private static final String PUBLISH_NO = "PO-OF-FREEZE";
    private static final String PIPELINE_NO = "PL-OF-FREEZE";

    @Autowired TaskAppService tasks;
    @Autowired ItemAppService items;
    @Autowired PublishAppService publish;
    @Autowired DailyReleaseService daily;
    @Autowired RerunAppService rerun;
    @Autowired RollbackService rollback;
    @Autowired ReleaseResumeService resume;
    @Autowired ReleaseControlService control;
    @Autowired JdbcTemplate jdbc;

    private long subsystemId;
    private long unitId;
    private long taskId;
    private long itemId;

    @BeforeEach
    void setUp() {
        TestUserContext.as(USER, Set.of("ADMIN"),
            Set.of(Permissions.RELEASE_DAILY, Permissions.ROLLBACK_EXECUTE,
                Permissions.RELEASE_PUBLISH));
        ControlFixtures.clean(jdbc);
        ControlFixtures.givenUser(jdbc, USER);
        subsystemId = ControlFixtures.givenSubsystem(jdbc, "OF-FREEZE-SYS", USER);
        unitId = ControlFixtures.givenUnit(jdbc, subsystemId, "of-freeze-api", USER);
        taskId = ControlFixtures.givenTask(jdbc, subsystemId, "OF-FREEZE-TASK", USER);
        itemId = ControlFixtures.givenItem(jdbc, taskId, unitId, "OF-CRID-1", BRANCH, "UNIT",
            "PENDING", "CHECK_RUNNING");
        long orderId = ControlFixtures.givenOrder(jdbc, itemId, PUBLISH_NO, "SUBMITTED", USER);
        ControlFixtures.givenInstance(jdbc, orderId, PIPELINE_NO, "RUNNING", "INITIAL", "BUILD",
            null);
    }

    @AfterEach
    void clearUser() {
        TestUserContext.clear();
    }

    // ------------------------------------------------------------------ the seven entry points

    @ParameterizedTest
    @ValueSource(strings = {"OFFLINE", "DRAFT", "ONLINE"})
    void task_creation_is_frozen_only_offline(String status) {
        givenStatus(status);

        if (isOffline(status)) {
            int before = count("release_task");
            assertFrozen(() -> tasks.create(new CreateTaskCmd("OF-FREEZE-NEW-TASK", subsystemId,
                null)));
            assertThat(count("release_task"))
                .as("the guard runs before the task row is written").isEqualTo(before);
        } else {
            int before = count("release_task");
            assertNotFrozen(() -> tasks.create(new CreateTaskCmd("OF-TASK-" + status,
                subsystemId, null)));
            assertThat(count("release_task")).isEqualTo(before + 1);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"OFFLINE", "DRAFT", "ONLINE"})
    void item_creation_is_frozen_only_offline(String status) {
        givenStatus(status);

        if (isOffline(status)) {
            int before = count("release_item");
            assertFrozen(() -> items.createFromBinding(taskId, unitId, "冻结校验", PLAN_DATE));
            assertThat(count("release_item"))
                .as("the guard runs before the item row is written").isEqualTo(before);
        } else {
            // The fixture has no BUILD binding, so the next layer answers 40011; the point is that
            // the offline guard did not intercept it.
            assertNotFrozen(() -> items.createFromBinding(taskId, unitId, "冻结校验", PLAN_DATE));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"OFFLINE", "DRAFT", "ONLINE"})
    void internal_item_creation_is_frozen_only_offline(String status) {
        givenStatus(status);
        CreateItemCmd cmd = new CreateItemCmd(unitId, BRANCH, "内部创建", PLAN_DATE);

        if (isOffline(status)) {
            int before = count("release_item");
            // ItemAppService.create is public but has no HTTP caller today; the shared insert path
            // must still refuse it, or a later caller reopens the freeze hole.
            assertFrozen(() -> items.create(taskId, cmd));
            assertThat(count("release_item"))
                .as("the guard runs before the item row is written").isEqualTo(before);
        } else {
            // The fixture has no BUILD binding, so the next layer answers 40011.
            assertNotFrozen(() -> items.create(taskId, cmd));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"OFFLINE", "DRAFT", "ONLINE"})
    void publishing_is_frozen_only_offline(String status) {
        givenStatus(status);

        if (isOffline(status)) {
            int orders = count("release_order");
            int instances = count("pipeline_instance");
            assertFrozen(() -> publish.publish(itemId));
            assertThat(count("release_order"))
                .as("no 发布单 is written").isEqualTo(orders);
            assertThat(count("pipeline_instance"))
                .as("no pipeline instance is written").isEqualTo(instances);
            assertThat(count("deploy_unit_lock"))
                .as("no deployment-unit lock is taken").isZero();
        } else {
            assertNotFrozen(() -> publish.publish(itemId));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"OFFLINE", "DRAFT", "ONLINE"})
    void daily_release_start_is_frozen_only_offline(String status) {
        givenStatus(status);

        if (isOffline(status)) {
            int before = count("pipeline_instance");
            assertFrozen(() -> daily.start(itemId));
            assertThat(count("pipeline_instance"))
                .as("no daily instance is written").isEqualTo(before);
        } else {
            assertNotFrozen(() -> daily.start(itemId));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"OFFLINE", "DRAFT", "ONLINE"})
    void rerun_is_frozen_only_offline(String status) {
        givenStatus(status);

        if (isOffline(status)) {
            int before = count("pipeline_instance");
            assertFrozen(() -> rerun.rerun(itemId));
            assertThat(count("pipeline_instance"))
                .as("no rerun instance is written").isEqualTo(before);
            assertThat(count("deploy_unit_lock"))
                .as("no deployment-unit lock is taken").isZero();
        } else {
            assertNotFrozen(() -> rerun.rerun(itemId));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"OFFLINE", "DRAFT", "ONLINE"})
    void rollback_is_frozen_only_offline(String status) {
        givenStatus(status);

        if (isOffline(status)) {
            assertFrozen(() -> rollback.execute(unitId, TARGET, REASON));
            assertThat(count("rollback_record"))
                .as("no rollback record is written").isZero();
            assertThat(count("pipeline_instance"))
                .as("no rollback instance is written").isEqualTo(1);
        } else {
            assertNotFrozen(() -> rollback.execute(unitId, TARGET, REASON));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"OFFLINE", "DRAFT", "ONLINE"})
    void resuming_a_paused_pipeline_is_frozen_only_offline(String status) {
        givenStatus(status);
        // Seed the paused production boundary so every variant takes the paused-resume path and
        // reaches the layer after the paused/handler checks. Production resume deliberately has its
        // own endpoint, so DRAFT/ONLINE stop at that refusal; the guard must not answer first.
        jdbc.update("UPDATE pipeline_instance SET status = 'PAUSED', current_node = 'PROD_DEPLOY'"
            + " WHERE pipeline_no = ?", PIPELINE_NO);

        if (isOffline(status)) {
            assertFrozen(() -> resume.resume(PUBLISH_NO));
            assertThat(instanceStatus())
                .as("the instance is not resumed").isEqualTo("PAUSED");
        } else {
            Throwable thrown = assertNotFrozen(() -> resume.resume(PUBLISH_NO));
            assertThat(thrown)
                .as("the paused path was exercised and reached the production-resume refusal")
                .isInstanceOf(BizException.class)
                .hasMessageContaining("生产部署");
            assertThat(instanceStatus())
                .as("the production boundary refuses before resuming").isEqualTo("PAUSED");
        }
    }

    // ------------------------------------------------------------------ cleanup actions stay open

    @Test
    void closing_an_item_is_not_frozen_on_an_offline_system() {
        givenStatus("OFFLINE");

        // 关闭变更项 is a cleanup action: the freeze guard must not be on it. The fixture's PENDING
        // item is closable, so the action runs to completion instead of stopping at an error.
        Throwable thrown = assertNotFrozen(() -> control.close(itemId, REASON));

        assertThat(thrown).as("cleanup succeeds on an OFFLINE system").isNull();
        assertThat(itemStatus()).isEqualTo("CLOSED");
    }

    @Test
    void the_freeze_guard_is_not_on_the_read_paths() {
        givenStatus("OFFLINE");
        // A read must still answer: the freeze only blocks pipeline entry points, not inspection.
        assertThat(jdbc.queryForObject("SELECT status FROM subsystem WHERE id = ?", String.class,
            subsystemId)).isEqualTo("OFFLINE");
        assertThat(tasks.detail(taskId).task().id()).isEqualTo(taskId);
        assertThat(items.view(itemId).id()).isEqualTo(itemId);
    }

    // ------------------------------------------------------------------ assertions and fixtures

    private void givenStatus(String status) {
        jdbc.update("UPDATE subsystem SET status = ? WHERE id = ?", status, subsystemId);
    }

    private static boolean isOffline(String status) {
        return "OFFLINE".equals(status);
    }

    private void assertFrozen(ThrowingCallable call) {
        assertThatThrownBy(call)
            .isInstanceOf(BizException.class)
            .satisfies(thrown -> {
                BizException ex = (BizException) thrown;
                assertThat(ex.getError()).isEqualTo(BizError.STATE_NOT_ALLOWED);
                assertThat(ex.getError().getCode()).isEqualTo(40001);
                assertThat(ex.getMessage()).contains(OFFLINE_MESSAGE);
            });
    }

    private Throwable assertNotFrozen(ThrowingCallable call) {
        Throwable thrown = catchThrowable(call);
        assertThat(thrown == null || thrown instanceof BizException)
            .as("expected success or a business error from the next layer, but got %s", thrown)
            .isTrue();
        if (thrown instanceof BizException ex) {
            boolean lifecycleFreeze = ex.getError() == BizError.STATE_NOT_ALLOWED
                && ex.getMessage() != null && ex.getMessage().contains(OFFLINE_MESSAGE);
            assertThat(lifecycleFreeze)
                .as("a DRAFT/ONLINE system must not be answered with the lifecycle freeze (40001)")
                .isFalse();
        }
        return thrown;
    }

    private int count(String table) {
        Integer value = jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
        return value == null ? 0 : value;
    }

    private String itemStatus() {
        return jdbc.queryForObject("SELECT status FROM release_item WHERE id = ?", String.class,
            itemId);
    }

    private String instanceStatus() {
        return jdbc.queryForObject(
            "SELECT status FROM pipeline_instance WHERE pipeline_no = ?", String.class,
            PIPELINE_NO);
    }
}

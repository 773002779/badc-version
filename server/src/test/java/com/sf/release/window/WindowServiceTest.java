package com.sf.release.window;

import com.sf.release.application.WindowCheckView;
import com.sf.release.application.WindowService;
import com.sf.release.application.WindowService.ExceptionInput;
import com.sf.release.application.WindowService.RuleInput;
import com.sf.release.application.WindowService.SaveCommand;
import com.sf.release.application.WindowService.SaveResult;
import com.sf.release.application.WindowView;
import com.sf.release.common.BizError;
import com.sf.release.common.BizException;
import com.sf.release.infra.repo.DeployUnitMapper;
import com.sf.release.infra.repo.ReleaseWindowMapper;
import com.sf.release.infra.repo.SubsystemMapper;
import com.sf.release.infra.repo.WindowExceptionMapper;
import com.sf.release.infra.repo.WindowRuleMapper;
import com.sf.release.infra.repo.po.ReleaseWindowPO;
import com.sf.release.infra.repo.po.SubsystemPO;
import com.sf.release.infra.repo.po.WindowRulePO;
import com.sf.release.infra.security.TestUserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The 发布窗口 service against the real test schema: persistence of rules and exceptions, the
 * subsystem-level read model, the save validation, the short/long-slot warnings and the check
 * answer (in window, span, next, configured, windowId). The two-level unit resolution has its own
 * {@link WindowUnitScopeTest}.
 *
 * <p>Every test seeds its own rows: the test schema is cleaned when the Spring context is created,
 * not between test methods.
 */
@SpringBootTest
@ActiveProfiles("test")
class WindowServiceTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final LocalDate MONDAY = LocalDate.of(2026, 11, 23);
    private static final LocalDate TUESDAY = MONDAY.plusDays(1);
    private static final int MON = 1;
    private static final int TUE = 2;
    private static final LocalTime NINE = LocalTime.of(9, 0);
    private static final LocalTime TEN = LocalTime.of(10, 0);
    private static final LocalTime TWELVE = LocalTime.of(12, 0);
    private static final LocalTime EIGHTEEN = LocalTime.of(18, 0);
    private static final LocalTime TWENTY_TWO = LocalTime.of(22, 0);
    private static final LocalTime TWO = LocalTime.of(2, 0);

    @Autowired WindowService windows;
    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;

    /**
     * How long the helper transaction holds its uncommitted row. A timing assumption: it gives the
     * test thread time to reach the unique-key check and block on the row. See the race test.
     */
    private static final long LOCK_HOLD_MS = 300;

    /** The subsystem the generic save helper writes; created fresh for every test method. */
    private long owner;

    @BeforeEach
    void cleanFixtures() {
        jdbc.update("DELETE FROM window_exception");
        jdbc.update("DELETE FROM window_rule");
        jdbc.update("DELETE FROM release_window");
        jdbc.update("DELETE FROM deploy_unit");
        jdbc.update("DELETE FROM subsystem");
        owner = givenSubsystem("W-SELF");
        // Every save is data scoped now; this class exercises validation and persistence, so it
        // writes as an unrestricted caller. The scope rules themselves are covered by
        // WindowUnitScopeTest (service level) and WindowControllerTest (HTTP level).
        TestUserContext.allUnits("w-service-test");
    }

    @AfterEach
    void clearUser() {
        TestUserContext.clear();
    }

    // ------------------------------------------------------------------ read model

    @Test
    void save_then_read_round_trips_the_subsystem_window() {
        SaveResult result = saveSubsystem(true,
            List.of(new RuleInput(TUE, NINE, TEN), new RuleInput(MON, NINE, EIGHTEEN)),
            List.of(new ExceptionInput(MONDAY.plusDays(9), "CLOSED", null, null)));

        assertThat(result.warnings()).isEmpty();
        WindowView view = windows.effectiveWindow(owner);

        assertThat(view).isNotNull();
        assertThat(view.id()).isEqualTo(result.window().id());
        assertThat(view.scope()).isEqualTo("SUBSYSTEM");
        assertThat(view.scopeId()).isEqualTo(owner);
        assertThat(view.enabled()).isTrue();
        assertThat(view.inherited()).isFalse();
        assertThat(view.timezone()).isEqualTo("Asia/Shanghai");
        assertThat(view.rules()).extracting(WindowView.RuleView::dayOfWeek)
            .as("rules come back ordered by weekday")
            .containsExactly(MON, TUE);
        assertThat(view.exceptions()).hasSize(1);
        assertThat(view.exceptions().get(0).mode()).isEqualTo("CLOSED");
        assertThat(view.exceptions().get(0).start()).isNull();
    }

    @Test
    void an_unconfigured_subsystem_has_no_window_at_all() {
        assertThat(windows.effectiveWindow(owner)).isNull();
        assertThat(windows.effectiveWindow(42L)).isNull();
    }

    @Test
    void a_subsystem_without_a_window_has_none() {
        long subsystemId = givenSubsystem("W-NONE");

        assertThat(windows.effectiveWindow(subsystemId)).isNull();
        assertThat(windows.check(subsystemId, instant(MONDAY, 10, 0)).configured())
            .as("no window row: outside, so a release still needs approval")
            .isFalse();
    }

    @Test
    void a_window_belongs_only_to_its_own_subsystem() {
        long other = givenSubsystem("W-OTHER");
        saveSubsystem(true, List.of(new RuleInput(MON, NINE, EIGHTEEN)), List.of());

        WindowView view = windows.effectiveWindow(owner);

        assertThat(view).isNotNull();
        assertThat(view.scope()).isEqualTo("SUBSYSTEM");
        assertThat(view.scopeId()).isEqualTo(owner);
        assertThat(view.inherited()).isFalse();
        assertThat(windows.effectiveWindow(other))
            .as("the window of one subsystem is not visible to another")
            .isNull();
    }

    @Test
    void saving_the_same_scope_twice_replaces_its_children() {
        saveSubsystem(true, List.of(new RuleInput(MON, NINE, TEN), new RuleInput(MON, TEN, TWELVE)),
            List.of());
        saveSubsystem(true, List.of(new RuleInput(MON, NINE, EIGHTEEN)), List.of());

        assertThat(count("SELECT COUNT(*) FROM release_window")).isOne();
        assertThat(count("SELECT COUNT(*) FROM window_rule")).isOne();
        assertThat(windows.effectiveWindow(owner).rules()).hasSize(1);
    }

    // ------------------------------------------------------------------ save validation

    @Test
    void a_rule_with_equal_start_and_end_is_rejected() {
        assertParamInvalid(() -> saveSubsystem(true,
            List.of(new RuleInput(MON, TEN, TEN)), List.of()), "start");
    }

    @Test
    void overlapping_rules_of_the_same_weekday_are_rejected() {
        assertParamInvalid(() -> saveSubsystem(true, List.of(
            new RuleInput(MON, NINE, TWELVE),
            new RuleInput(MON, LocalTime.of(11, 0), EIGHTEEN)), List.of()), "rules");
    }

    @Test
    void rules_that_touch_at_their_boundary_are_accepted() {
        saveSubsystem(true, List.of(
            new RuleInput(MON, NINE, TWELVE),
            new RuleInput(MON, TWELVE, EIGHTEEN)), List.of());

        assertThat(windows.effectiveWindow(owner).rules()).hasSize(2);
    }

    @Test
    void rules_of_different_weekdays_may_overlap_in_time() {
        saveSubsystem(true, List.of(
            new RuleInput(MON, NINE, EIGHTEEN),
            new RuleInput(TUE, NINE, EIGHTEEN)), List.of());

        assertThat(windows.effectiveWindow(owner).rules()).hasSize(2);
    }

    @Test
    void a_bad_weekday_is_rejected() {
        assertParamInvalid(() -> saveSubsystem(true,
            List.of(new RuleInput(0, NINE, EIGHTEEN)), List.of()), "dayOfWeek");
    }

    @Test
    void a_short_slot_is_saved_with_a_warning() {
        SaveResult result = saveSubsystem(true,
            List.of(new RuleInput(MON, TWENTY_TWO, LocalTime.of(22, 10))), List.of());

        assertThat(result.warnings()).hasSize(1);
        assertThat(result.warnings().get(0)).contains("少于 30 分钟");
        assertThat(windows.effectiveWindow(owner).rules()).hasSize(1);
    }

    @Test
    void a_long_slot_is_saved_with_a_warning() {
        SaveResult result = saveSubsystem(true,
            List.of(new RuleInput(MON, LocalTime.of(8, 0), LocalTime.of(21, 0))), List.of());

        assertThat(result.warnings()).hasSize(1);
        assertThat(result.warnings().get(0)).contains("超过 12 小时");
        assertThat(windows.effectiveWindow(owner).rules()).hasSize(1);
    }

    @Test
    void a_subsystem_window_requires_an_existing_subsystem() {
        assertParamInvalid(() -> windows.save(new SaveCommand("SUBSYSTEM", 999_999L, true, null,
            List.of(), List.of())), "subsystemId");
    }

    @Test
    void a_bad_scope_is_rejected() {
        assertParamInvalid(() -> windows.save(new SaveCommand("TENANT", null, true, null,
            List.of(), List.of())), "scope");
    }

    @Test
    void a_bad_timezone_is_rejected() {
        assertParamInvalid(() -> windows.save(new SaveCommand("SUBSYSTEM", owner, true, "Mars/Base",
            List.of(), List.of())), "timezone");
    }

    @Test
    void two_exceptions_on_the_same_date_are_rejected() {
        assertParamInvalid(() -> saveSubsystem(true, List.of(), List.of(
            new ExceptionInput(MONDAY, "OPEN", null, null),
            new ExceptionInput(MONDAY, "CLOSED", null, null))), "date");
    }

    @Test
    void an_unknown_exception_mode_is_rejected() {
        assertParamInvalid(() -> saveSubsystem(true, List.of(), List.of(
            new ExceptionInput(MONDAY, "MAYBE", null, null))), "mode");
    }

    @Test
    void an_exception_with_only_one_bound_is_rejected() {
        assertParamInvalid(() -> saveSubsystem(true, List.of(), List.of(
            new ExceptionInput(MONDAY, "OPEN", TWENTY_TWO, null))), "start");
    }

    @Test
    void a_closed_exception_drops_any_submitted_times() {
        saveSubsystem(true, List.of(), List.of(
            new ExceptionInput(MONDAY, "CLOSED", TWENTY_TWO, TWO)));

        WindowView.ExceptionView stored = windows.effectiveWindow(owner).exceptions().get(0);

        assertThat(stored.mode()).isEqualTo("CLOSED");
        assertThat(stored.start()).isNull();
        assertThat(stored.end()).isNull();
    }

    // ------------------------------------------------------------------ check

    @Test
    void a_check_without_a_window_is_outside_and_not_configured() {
        WindowCheckView check = windows.check(owner, instant(MONDAY, 10, 0));

        assertThat(check.inWindow()).isFalse();
        assertThat(check.configured()).isFalse();
        assertThat(check.enabled()).isFalse();
        assertThat(check.windowId()).isNull();
        assertThat(check.span()).isNull();
        assertThat(check.next()).isNull();
        assertThat(check.timezone()).isNull();
        assertThat(check.scope()).isNull();
        assertThat(check.inherited()).isFalse();
    }

    @Test
    void a_check_inside_the_window_reports_the_span_and_the_next_window() {
        saveSubsystem(true, List.of(new RuleInput(MON, TWENTY_TWO, TWO)), List.of());

        WindowCheckView check = windows.check(owner, instant(TUESDAY, 1, 0));

        assertThat(check.configured()).isTrue();
        assertThat(check.enabled()).isTrue();
        assertThat(check.inWindow()).isTrue();
        assertThat(check.windowId()).isNotNull();
        assertThat(check.timezone()).isEqualTo("Asia/Shanghai");
        assertThat(check.scope()).isEqualTo("SUBSYSTEM");
        assertThat(check.inherited()).isFalse();
        assertThat(check.span().start()).isEqualTo(MONDAY.atTime(22, 0));
        assertThat(check.span().end()).isEqualTo(TUESDAY.atTime(2, 0));
        assertThat(check.next().start()).isEqualTo(MONDAY.plusWeeks(1).atTime(22, 0));
        assertThat(check.next().end()).isEqualTo(TUESDAY.plusWeeks(1).atTime(2, 0));
    }

    @Test
    void a_negative_subsystem_id_is_a_parameter_error() {
        assertParamInvalid(() -> windows.effectiveWindow(-1L), "subsystemId");
        assertParamInvalid(() -> windows.check(-1L, Instant.now()), "subsystemId");
    }

    @Test
    void a_check_outside_the_window_reports_the_next_one() {
        saveSubsystem(true, List.of(new RuleInput(MON, TWENTY_TWO, TWO)), List.of());

        WindowCheckView check = windows.check(owner, instant(MONDAY, 21, 0));

        assertThat(check.inWindow()).isFalse();
        assertThat(check.span()).isNull();
        assertThat(check.next()).isNotNull();
        assertThat(check.next().start()).isEqualTo(MONDAY.atTime(22, 0));
    }

    @Test
    void a_switched_off_window_answers_inside_and_says_why() {
        SaveResult saved = saveSubsystem(false, List.of(), List.of());

        WindowCheckView check = windows.check(owner, instant(TUESDAY, 3, 0));

        assertThat(check.inWindow())
            .as("enabled=false is the constraint switched off: always inside, even with no rules")
            .isTrue();
        assertThat(check.configured()).isTrue();
        assertThat(check.enabled()).isFalse();
        assertThat(check.windowId()).isEqualTo(saved.window().id());
        assertThat(check.timezone()).isEqualTo("Asia/Shanghai");
        assertThat(check.scope()).isEqualTo("SUBSYSTEM");
        assertThat(check.inherited()).isFalse();
        assertThat(check.span()).isNull();
        assertThat(check.next()).isNull();
    }

    @Test
    void a_check_is_scoped_to_the_subsystem_it_asks_about() {
        long other = givenSubsystem("W-CHECK");
        saveSubsystem(true, List.of(new RuleInput(MON, TWENTY_TWO, TWO)), List.of());
        windows.save(new SaveCommand("SUBSYSTEM", other, true, null,
            List.of(new RuleInput(TUE, NINE, TEN)), List.of()));

        WindowCheckView otherCheck = windows.check(other, instant(TUESDAY, 9, 30));

        assertThat(otherCheck.inWindow())
            .as("the other subsystem's own window opens Tuesday morning")
            .isTrue();
        assertThat(otherCheck.scope()).isEqualTo("SUBSYSTEM");
        assertThat(otherCheck.inherited())
            .as("a subsystem window is never inherited from another subsystem")
            .isFalse();
        assertThat(otherCheck.windowId()).isNotEqualTo(windows.effectiveWindow(owner).id());
        assertThat(windows.check(other, instant(MONDAY, 23, 0)).inWindow())
            .as("the first subsystem's evening rule does not apply here")
            .isFalse();
        assertThat(windows.check(owner, instant(MONDAY, 23, 0)).inWindow()).isTrue();
    }

    @Test
    void a_check_of_an_unconfigured_subsystem_is_not_configured() {
        long other = givenSubsystem("W-NO-WINDOW");
        saveSubsystem(true, List.of(new RuleInput(MON, TWENTY_TWO, TWO)), List.of());

        WindowCheckView check = windows.check(other, instant(TUESDAY, 1, 0));

        assertThat(check.configured())
            .as("there is no platform fallback any more")
            .isFalse();
        assertThat(check.inWindow()).isFalse();
        assertThat(check.windowId()).isNull();
        assertThat(check.scope()).isNull();
        assertThat(check.inherited()).isFalse();
    }

    @Test
    void a_check_without_an_explicit_instant_uses_now() {
        // A window that opens on a fixed date two days from now: if a null `at` were silently
        // replaced by some default (epoch, a fixed date), the next window would not be this date.
        LocalDate target = LocalDate.now(SHANGHAI).plusDays(2);
        saveSubsystem(true, List.of(), List.of(new ExceptionInput(target, "OPEN", null, null)));

        WindowCheckView viaNull = windows.check(owner, null);
        WindowCheckView viaNow = windows.check(owner, Instant.now());

        assertThat(viaNull.configured()).isTrue();
        assertThat(viaNull.inWindow()).isFalse();
        assertThat(viaNull.next().start()).isEqualTo(target.atStartOfDay());
        assertThat(viaNow.next().start()).isEqualTo(target.atStartOfDay());
    }

    @Test
    void the_check_result_uses_the_configured_timezone() {
        windows.save(new SaveCommand("SUBSYSTEM", owner, true, "UTC",
            List.of(new RuleInput(MON, TWENTY_TWO, TWO)), List.of()));

        WindowCheckView check = windows.check(owner, Instant.parse("2026-11-24T01:00:00Z"));

        assertThat(check.inWindow())
            .as("01:00 UTC is Monday 22:00-24:00 in the UTC window")
            .isTrue();
        assertThat(check.span().start()).isEqualTo(LocalDateTime.of(2026, 11, 23, 22, 0));
    }

    // ------------------------------------------------------------------ input bounds

    @Test
    void a_rule_time_with_seconds_is_rejected() {
        assertParamInvalid(() -> saveSubsystem(true, List.of(
            new RuleInput(MON, LocalTime.of(22, 0, 30), LocalTime.of(23, 0))), List.of()), "start");
        assertParamInvalid(() -> saveSubsystem(true, List.of(
            new RuleInput(MON, LocalTime.of(22, 0), LocalTime.of(23, 0, 0, 1))), List.of()), "end");
    }

    @Test
    void an_exception_time_with_seconds_is_rejected() {
        assertParamInvalid(() -> saveSubsystem(true, List.of(), List.of(
            new ExceptionInput(MONDAY, "OPEN", LocalTime.of(20, 0, 0, 500_000_000),
                TWENTY_TWO))), "start");
    }

    @Test
    void more_rules_than_the_page_can_show_are_rejected() {
        // 7 weekdays x 4 one-hour slots are all valid and non-overlapping; the 29th is the one the
        // cap must refuse. (Repeating one slot 29 times would be refused by the overlap rule, which
        // would make the assertion pass for the wrong reason.)
        List<RuleInput> rules = weekdaySlots(4);
        rules.add(new RuleInput(MON, LocalTime.of(8, 0), LocalTime.of(9, 0)));
        assertThat(rules).hasSize(29);

        assertParamInvalid(() -> saveSubsystem(true, rules, List.of()), "rules");
    }

    @Test
    void twenty_eight_non_overlapping_rules_are_accepted() {
        List<RuleInput> rules = weekdaySlots(4);

        saveSubsystem(true, rules, List.of());

        assertThat(windows.effectiveWindow(owner).rules()).hasSize(28);
    }

    @Test
    void more_exceptions_than_the_contract_allows_are_rejected() {
        List<ExceptionInput> exceptions = new ArrayList<>();
        for (int i = 0; i <= 100; i++) {
            exceptions.add(new ExceptionInput(MONDAY.plusDays(i), "CLOSED", null, null));
        }
        assertParamInvalid(() -> saveSubsystem(true, List.of(), exceptions), "exceptions");
    }

    @Test
    void a_concurrently_created_header_is_reused_instead_of_failing() {
        ReleaseWindowMapper windowMapper = mock(ReleaseWindowMapper.class);
        WindowRuleMapper ruleMapper = mock(WindowRuleMapper.class);
        WindowExceptionMapper exceptionMapper = mock(WindowExceptionMapper.class);
        SubsystemMapper subsystemMapper = mock(SubsystemMapper.class);
        DeployUnitMapper unitMapper = mock(DeployUnitMapper.class);
        when(subsystemMapper.selectById(owner)).thenReturn(new SubsystemPO());
        ReleaseWindowPO raced = new ReleaseWindowPO();
        raced.setId(77L);
        raced.setScope("SUBSYSTEM");
        raced.setScopeId(owner);
        raced.setEnabled(true);
        raced.setTimezone("Asia/Shanghai");
        when(windowMapper.selectByScope("SUBSYSTEM", owner)).thenReturn(null);
        when(windowMapper.selectByScopeForUpdate("SUBSYSTEM", owner)).thenReturn(raced);
        when(windowMapper.insert(any(ReleaseWindowPO.class)))
            .thenThrow(new DuplicateKeyException("simulated concurrent save"));

        WindowService racing = new WindowService(windowMapper, ruleMapper, exceptionMapper,
            subsystemMapper, unitMapper, mock(com.sf.release.application.SubsystemAuthority.class));
        SaveResult result = racing.save(new SaveCommand("SUBSYSTEM", owner, true, null,
            List.of(new RuleInput(MON, NINE, EIGHTEEN)), List.of()));

        assertThat(result.window().id())
            .as("the save adopts the row the other transaction created")
            .isEqualTo(77L);
        assertThat(result.window().rules()).hasSize(1);
        verify(ruleMapper).insert(any(WindowRulePO.class));
    }

    @Test
    @Timeout(10)
    void a_header_committed_by_another_transaction_is_adopted() throws Exception {
        // A second connection inserts the subsystem header and holds it uncommitted. Our insert
        // blocks on the unique key, then fails after the holder commits; only a LOCKING re-read
        // can see the committed row (a plain one still sees the pre-collision snapshot).
        CountDownLatch inserted = new CountDownLatch(1);
        AtomicReference<Throwable> holderFailure = new AtomicReference<>();
        Thread holder = new Thread(() -> {
            try (Connection connection = dataSource.getConnection()) {
                connection.setAutoCommit(false);
                try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO release_window (scope, scope_id, enabled, timezone,"
                        + " created_at, updated_at)"
                        + " VALUES ('SUBSYSTEM', ?, 1, 'UTC', NOW(3), NOW(3))")) {
                    statement.setLong(1, owner);
                    statement.executeUpdate();
                }
                inserted.countDown();
                Thread.sleep(LOCK_HOLD_MS);
                connection.commit();
            } catch (Throwable failure) {
                holderFailure.set(failure);
                inserted.countDown();
            }
        }, "window-race-holder");
        holder.start();
        try {
            assertThat(inserted.await(5, TimeUnit.SECONDS)).isTrue();

            SaveResult result = saveSubsystem(true,
                List.of(new RuleInput(MON, NINE, EIGHTEEN)), List.of());

            assertThat(result.window().id())
                .as("the save adopts the committed header instead of failing")
                .isNotNull();
            assertThat(result.window().scope()).isEqualTo("SUBSYSTEM");
            assertThat(result.window().scopeId()).isEqualTo(owner);
            assertThat(result.window().rules()).hasSize(1);
            assertThat(count("SELECT COUNT(*) FROM release_window")).isOne();
            assertThat(count("SELECT COUNT(*) FROM window_rule")).isOne();
        } finally {
            holder.join(5_000);
        }
        assertThat(holderFailure.get()).isNull();
    }

    @Test
    void clearing_a_unit_override_removes_its_children_and_writes_a_unit_scoped_audit_row() {
        long unitId = givenUnit(owner, "w-clear-audit-unit");
        windows.save(new SaveCommand("UNIT", unitId, true, null,
            List.of(new RuleInput(MON, NINE, TEN)), List.of()));
        jdbc.update("DELETE FROM audit_log");

        windows.clearUnitOverride(unitId);

        assertThat(windows.effectiveWindowForUnit(unitId))
            .as("with no subsystem window the unit falls back to nothing")
            .isNull();
        assertThat(count("SELECT COUNT(*) FROM release_window")).isZero();
        assertThat(count("SELECT COUNT(*) FROM window_rule")).isZero();

        Map<String, Object> row = jdbc.queryForMap(
            "SELECT action, object_id, scope_unit_id, before_json FROM audit_log"
                + " WHERE action = 'WINDOW_UPDATE'");
        assertThat(row.get("object_id")).isEqualTo("WINDOW:UNIT:" + unitId);
        assertThat(((Number) row.get("scope_unit_id")).longValue()).isEqualTo(unitId);
        assertThat((String) row.get("before_json"))
            .contains("\"ruleCount\": 1").contains("\"exceptionCount\": 0");
    }

    @Test
    void clearing_a_unit_without_an_override_is_a_40000() {
        long unitId = givenUnit(owner, "w-clear-empty-unit");

        assertParamInvalid(() -> windows.clearUnitOverride(unitId), "unitId");
    }

    // ------------------------------------------------------------------ fixtures

    private long givenUnit(long subsystemId, String name) {
        jdbc.update("INSERT INTO deploy_unit (subsystem_id, name, type, owner_id, status,"
                + " created_at, updated_at) VALUES (?, ?, 'UNIT', 'w-owner', 'ACTIVE', NOW(3),"
                + " NOW(3))", subsystemId, name);
        Long id = jdbc.queryForObject("SELECT id FROM deploy_unit WHERE name = ?", Long.class,
            name);
        return id == null ? 0L : id;
    }

    private SaveResult saveSubsystem(boolean enabled, List<RuleInput> rules,
                                  List<ExceptionInput> exceptions) {
        return windows.save(new SaveCommand("SUBSYSTEM", owner, enabled, null, rules, exceptions));
    }

    private long givenSubsystem(String name) {
        jdbc.update("INSERT INTO subsystem (name, owner_id, status, created_at, updated_at)"
            + " VALUES (?, 'w-owner', 'ACTIVE', NOW(3), NOW(3))", name);
        Long id = jdbc.queryForObject("SELECT id FROM subsystem WHERE name = ?", Long.class, name);
        return id == null ? 0L : id;
    }

    private long count(String sql) {
        Long value = jdbc.queryForObject(sql, Long.class);
        return value == null ? 0L : value;
    }

    private static Instant instant(LocalDate date, int hour, int minute) {
        return date.atTime(hour, minute).atZone(SHANGHAI).toInstant();
    }

    /**
     * Non-overlapping one-hour slots for every weekday: 7 days x {@code slotsPerDay}, at
     * 00:00-01:00, 02:00-03:00 and so on. Used to test the rule-count cap with input that the
     * overlap rule would accept.
     */
    private static List<RuleInput> weekdaySlots(int slotsPerDay) {
        List<RuleInput> rules = new ArrayList<>();
        for (int day = 1; day <= 7; day++) {
            for (int slot = 0; slot < slotsPerDay; slot++) {
                LocalTime start = LocalTime.of(slot * 2, 0);
                rules.add(new RuleInput(day, start, start.plusHours(1)));
            }
        }
        return rules;
    }

    private static void assertParamInvalid(org.assertj.core.api.ThrowableAssert.ThrowingCallable call,
                                           String field) {
        assertThatThrownBy(call).isInstanceOfSatisfying(BizException.class, ex -> {
            assertThat(ex.getError()).isEqualTo(BizError.PARAM_INVALID);
            assertThat((Map<String, Object>) ex.getPayload())
                .as("the payload names the offending field")
                .containsKey(field);
        });
    }
}
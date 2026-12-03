package com.sf.release.window;

import com.sf.release.application.WindowCheckView;
import com.sf.release.application.WindowService;
import com.sf.release.application.WindowService.RuleInput;
import com.sf.release.application.WindowService.SaveCommand;
import com.sf.release.application.WindowService.SaveResult;
import com.sf.release.application.WindowView;
import com.sf.release.common.BizError;
import com.sf.release.common.BizException;
import com.sf.release.infra.security.TestUserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The two-level release window (slice ①): a deployment unit's effective window is its own UNIT
 * override, else the window of the subsystem it belongs to, else nothing at all.
 *
 * <p>"Nothing at all" is <em>outside</em> the window, never "always exempt": a unit without any
 * window still needs approval. The old GLOBAL level is gone for good — V36's CHECK constraint makes
 * a GLOBAL row unrepresentable, and the resolution never queries that scope either.
 */
@SpringBootTest
@ActiveProfiles("test")
class WindowUnitScopeTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final LocalDate MONDAY = LocalDate.of(2026, 11, 23);
    private static final LocalDate TUESDAY = MONDAY.plusDays(1);
    private static final int MON = 1;
    private static final int TUE = 2;
    private static final LocalTime NINE = LocalTime.of(9, 0);
    private static final LocalTime TEN = LocalTime.of(10, 0);
    private static final LocalTime TWENTY_TWO = LocalTime.of(22, 0);
    private static final LocalTime TWO = LocalTime.of(2, 0);

    @Autowired WindowService windows;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void cleanFixtures() {
        jdbc.update("DELETE FROM window_exception");
        jdbc.update("DELETE FROM window_rule");
        jdbc.update("DELETE FROM release_window");
        jdbc.update("DELETE FROM deploy_unit");
        jdbc.update("DELETE FROM subsystem");
        // Existing cases exercise resolution and validation; they save as an unrestricted caller.
        // The write-scope rule has dedicated cases at the end of this class.
        TestUserContext.allUnits("wu-admin");
    }

    @AfterEach
    void clearUser() {
        TestUserContext.clear();
    }

    // ------------------------------------------------------------------ resolution

    @Test
    void a_unit_without_an_override_inherits_the_window_of_its_subsystem() {
        long subsystemId = givenSubsystem("WU-INHERIT");
        long unitId = givenUnit(subsystemId, "wu-inherit-unit");
        windows.save(new SaveCommand("SUBSYSTEM", subsystemId, true, null,
            List.of(new RuleInput(MON, TWENTY_TWO, TWO)), List.of()));

        WindowView view = windows.effectiveWindowForUnit(unitId);

        assertThat(view).isNotNull();
        assertThat(view.scope()).isEqualTo("SUBSYSTEM");
        assertThat(view.scopeId()).isEqualTo(subsystemId);
        assertThat(view.inherited())
            .as("the unit has no override, the subsystem window is inherited")
            .isTrue();
        assertThat(view.rules()).hasSize(1);

        WindowCheckView check = windows.checkForUnit(unitId, instant(TUESDAY, 1, 0));
        assertThat(check.inWindow()).isTrue();
        assertThat(check.scope()).isEqualTo("SUBSYSTEM");
        assertThat(check.inherited()).isTrue();
    }

    @Test
    void a_unit_override_wins_and_shadows_the_subsystem_window() {
        long subsystemId = givenSubsystem("WU-OVERRIDE");
        long unitId = givenUnit(subsystemId, "wu-override-unit");
        windows.save(new SaveCommand("SUBSYSTEM", subsystemId, true, null,
            List.of(new RuleInput(MON, TWENTY_TWO, TWO)), List.of()));
        SaveResult saved = windows.save(new SaveCommand("UNIT", unitId, true, null,
            List.of(new RuleInput(TUE, NINE, TEN)), List.of()));

        WindowView view = windows.effectiveWindowForUnit(unitId);

        assertThat(view).isNotNull();
        assertThat(view.scope()).isEqualTo("UNIT");
        assertThat(view.scopeId()).isEqualTo(unitId);
        assertThat(view.id()).isEqualTo(saved.window().id());
        assertThat(view.inherited()).isFalse();
        assertThat(view.rules()).extracting(WindowView.RuleView::dayOfWeek).containsExactly(TUE);

        assertThat(windows.checkForUnit(unitId, instant(TUESDAY, 9, 30)).inWindow())
            .as("the UNIT override opens Tuesday morning")
            .isTrue();
        assertThat(windows.checkForUnit(unitId, instant(MONDAY, 23, 0)).inWindow())
            .as("the subsystem's Monday night rule is shadowed by the override")
            .isFalse();
        assertThat(windows.effectiveWindow(subsystemId).rules())
            .as("the subsystem window itself is untouched")
            .hasSize(1);
    }

    @Test
    void a_unit_with_neither_override_nor_subsystem_window_has_no_window() {
        long subsystemId = givenSubsystem("WU-NONE");
        long unitId = givenUnit(subsystemId, "wu-none-unit");

        assertThat(windows.effectiveWindowForUnit(unitId)).isNull();

        WindowCheckView check = windows.checkForUnit(unitId, instant(MONDAY, 10, 0));
        assertThat(check.configured()).isFalse();
        assertThat(check.inWindow())
            .as("not configured is outside: the release still needs approval")
            .isFalse();
        assertThat(check.windowId()).isNull();
        assertThat(check.scope()).isNull();
        assertThat(check.inherited()).isFalse();
    }

    @Test
    void a_switched_off_unit_override_answers_inside() {
        long subsystemId = givenSubsystem("WU-OFF");
        long unitId = givenUnit(subsystemId, "wu-off-unit");
        SaveResult saved = windows.save(new SaveCommand("UNIT", unitId, false, null,
            List.of(), List.of()));

        WindowCheckView check = windows.checkForUnit(unitId, instant(TUESDAY, 3, 0));

        assertThat(check.inWindow())
            .as("enabled=false is the constraint switched off: always inside")
            .isTrue();
        assertThat(check.configured()).isTrue();
        assertThat(check.enabled()).isFalse();
        assertThat(check.windowId()).isEqualTo(saved.window().id());
        assertThat(check.scope()).isEqualTo("UNIT");
        assertThat(check.inherited()).isFalse();
    }

    // ------------------------------------------------------------------ save validation

    @Test
    void saving_a_unit_override_validates_rules_like_a_subsystem_window() {
        long subsystemId = givenSubsystem("WU-VALIDATE");
        long unitId = givenUnit(subsystemId, "wu-validate-unit");

        assertParamInvalid(() -> windows.save(new SaveCommand("UNIT", unitId, true, null,
            List.of(new RuleInput(MON, TEN, TEN)), List.of())), "start");
        assertParamInvalid(() -> windows.save(new SaveCommand("UNIT", unitId, true, null,
            List.of(new RuleInput(MON, NINE, LocalTime.of(12, 0)),
                new RuleInput(MON, LocalTime.of(11, 0), LocalTime.of(13, 0))), List.of())),
            "rules");

        SaveResult crossMidnight = windows.save(new SaveCommand("UNIT", unitId, true, null,
            List.of(new RuleInput(MON, TWENTY_TWO, TWO)), List.of()));
        assertThat(crossMidnight.window().scope()).isEqualTo("UNIT");
        assertThat(crossMidnight.window().rules()).hasSize(1);
    }

    @Test
    void a_unit_override_requires_an_existing_deployment_unit() {
        assertParamInvalid(() -> windows.save(new SaveCommand("UNIT", 999_999L, true, null,
            List.of(), List.of())), "unitId");
        assertParamInvalid(() -> windows.save(new SaveCommand("UNIT", null, true, null,
            List.of(), List.of())), "unitId");
    }

    @Test
    void a_global_row_is_rejected_by_the_schema_guard() {
        long subsystemId = givenSubsystem("WU-GLOBAL");
        long unitId = givenUnit(subsystemId, "wu-global-unit");
        // V36 makes GLOBAL unrepresentable: even a manual insert cannot recreate the retired
        // fallback. The resolution layer additionally never queries scope='GLOBAL'.
        assertThatThrownBy(() -> jdbc.update(
            "INSERT INTO release_window (scope, scope_id, enabled, timezone, created_at,"
                + " updated_at) VALUES ('GLOBAL', 0, 0, 'Asia/Shanghai', NOW(3), NOW(3))"))
            .isInstanceOf(DataAccessException.class)
            .hasMessageContaining("chk_release_window_scope");

        assertThat(windows.effectiveWindowForUnit(unitId))
            .as("no GLOBAL row can exist, so the unit has no window")
            .isNull();
        assertThat(windows.effectiveWindow(subsystemId)).isNull();
        assertThat(windows.checkForUnit(unitId, instant(MONDAY, 10, 0)).configured()).isFalse();
        assertThat(windows.check(subsystemId, instant(MONDAY, 10, 0)).configured()).isFalse();
    }

    // ------------------------------------------------------------------ write scope

    @Test
    void saving_a_unit_override_requires_the_unit_in_scope() {
        long subsystemId = givenSubsystem("WU-SCOPE-UNIT");
        long unitId = givenUnit(subsystemId, "wu-scope-unit");

        TestUserContext.noUnits("wu-outsider");
        assertForbidden(() -> windows.save(new SaveCommand("UNIT", unitId, true, null,
            List.of(new RuleInput(MON, NINE, TEN)), List.of())), "unitId");
        assertThat(windows.effectiveWindowForUnit(unitId)).isNull();

        TestUserContext.scoped("wu-insider", unitId);
        SaveResult saved = windows.save(new SaveCommand("UNIT", unitId, true, null,
            List.of(new RuleInput(MON, NINE, TEN)), List.of()));

        assertThat(saved.window().scope()).isEqualTo("UNIT");
        assertThat(saved.window().scopeId()).isEqualTo(unitId);
    }

    @Test
    void saving_a_subsystem_window_requires_at_least_one_unit_of_that_subsystem_in_scope() {
        long ownSystem = givenSubsystem("WU-SCOPE-OWN");
        long ownUnit = givenUnit(ownSystem, "wu-scope-own-unit");
        long foreignSystem = givenSubsystem("WU-SCOPE-FOREIGN");
        givenUnit(foreignSystem, "wu-scope-foreign-unit");
        long emptySystem = givenSubsystem("WU-SCOPE-EMPTY");

        TestUserContext.scoped("wu-scope-owner", ownUnit);

        SaveResult saved = windows.save(new SaveCommand("SUBSYSTEM", ownSystem, true, null,
            List.of(new RuleInput(MON, NINE, TEN)), List.of()));
        assertThat(saved.window().scope()).isEqualTo("SUBSYSTEM");
        assertThat(saved.window().scopeId()).isEqualTo(ownSystem);

        assertForbidden(() -> windows.save(new SaveCommand("SUBSYSTEM", foreignSystem, true,
            null, List.of(), List.of())), "subsystemId");
        assertForbidden(() -> windows.save(new SaveCommand("SUBSYSTEM", emptySystem, true,
            null, List.of(), List.of())), "subsystemId");
        // The parameterized guard defaults to the window wording for every existing caller.
        assertThatThrownBy(() -> windows.save(new SaveCommand("SUBSYSTEM", foreignSystem, true,
            null, List.of(), List.of())))
            .isInstanceOfSatisfying(BizException.class,
                ex -> assertThat(ex.getMessage()).contains("发布窗口"));
        assertThat(windows.effectiveWindow(foreignSystem)).isNull();
        assertThat(windows.effectiveWindow(emptySystem)).isNull();
    }

    @Test
    void an_unrestricted_caller_saves_a_subsystem_without_any_unit() {
        long emptySystem = givenSubsystem("WU-SCOPE-ADMIN");
        TestUserContext.allUnits("wu-admin-2");

        SaveResult saved = windows.save(new SaveCommand("SUBSYSTEM", emptySystem, true, null,
            List.of(new RuleInput(MON, NINE, TEN)), List.of()));

        assertThat(saved.window().scopeId()).isEqualTo(emptySystem);
        assertThat(windows.effectiveWindow(emptySystem)).isNotNull();
    }

    @Test
    void window_reads_and_checks_are_not_scope_guarded() {
        long subsystemId = givenSubsystem("WU-SCOPE-READ");
        long unitId = givenUnit(subsystemId, "wu-scope-read-unit");
        windows.save(new SaveCommand("SUBSYSTEM", subsystemId, true, null,
            List.of(new RuleInput(MON, NINE, TEN)), List.of()));

        TestUserContext.noUnits("wu-reader");

        assertThat(windows.effectiveWindow(subsystemId)).isNotNull();
        assertThat(windows.effectiveWindowForUnit(unitId)).isNotNull();
        assertThat(windows.check(subsystemId, instant(MONDAY, 9, 30)).configured()).isTrue();
        assertThat(windows.checkForUnit(unitId, instant(MONDAY, 9, 30)).inWindow()).isTrue();
    }

    @Test
    void clearing_a_unit_override_restores_the_inherited_subsystem_window() {
        long subsystemId = givenSubsystem("WU-CLEAR");
        long unitId = givenUnit(subsystemId, "wu-clear-unit");
        windows.save(new SaveCommand("SUBSYSTEM", subsystemId, true, null,
            List.of(new RuleInput(MON, TWENTY_TWO, TWO)), List.of()));
        windows.save(new SaveCommand("UNIT", unitId, true, null,
            List.of(new RuleInput(TUE, NINE, TEN)),
            List.of(new com.sf.release.application.WindowService.ExceptionInput(TUESDAY, "CLOSED",
                null, null))));
        assertThat(windows.effectiveWindowForUnit(unitId).scope()).isEqualTo("UNIT");

        windows.clearUnitOverride(unitId);

        WindowView inherited = windows.effectiveWindowForUnit(unitId);
        assertThat(inherited).isNotNull();
        assertThat(inherited.scope()).isEqualTo("SUBSYSTEM");
        assertThat(inherited.scopeId()).isEqualTo(subsystemId);
        assertThat(inherited.inherited()).isTrue();
        assertThat(inherited.rules()).extracting(WindowView.RuleView::dayOfWeek)
            .containsExactly(MON);
        assertThat(jdbc.queryForObject(
            "SELECT COUNT(*) FROM release_window WHERE scope = 'UNIT'", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM window_exception", Long.class))
            .isZero();
        assertThat(windows.checkForUnit(unitId, instant(TUESDAY, 9, 30)).inWindow())
            .as("the deleted UNIT rule no longer opens Tuesday morning")
            .isFalse();
    }

    @Test
    void clearing_a_unit_without_an_override_is_a_40000() {
        long subsystemId = givenSubsystem("WU-CLEAR-NONE");
        long unitId = givenUnit(subsystemId, "wu-clear-none-unit");
        windows.save(new SaveCommand("SUBSYSTEM", subsystemId, true, null,
            List.of(new RuleInput(MON, NINE, TEN)), List.of()));

        assertParamInvalid(() -> windows.clearUnitOverride(unitId), "unitId");
        assertThat(windows.effectiveWindowForUnit(unitId).inherited())
            .as("a failed clear leaves the inherited window untouched")
            .isTrue();
    }

    @Test
    void a_unit_override_cannot_be_saved_when_the_system_is_offline() {
        long subsystemId = givenSubsystem("WU-OFFLINE-SAVE");
        long unitId = givenUnit(subsystemId, "wu-offline-save-unit");
        windows.save(new SaveCommand("SUBSYSTEM", subsystemId, true, null,
            List.of(new RuleInput(MON, NINE, TEN)), List.of()));
        int windowsBefore = count("release_window");
        int rulesBefore = count("window_rule");

        jdbc.update("UPDATE subsystem SET status = 'OFFLINE' WHERE id = ?", subsystemId);

        assertForbidden(() -> windows.save(new SaveCommand("UNIT", unitId, true, null,
            List.of(new RuleInput(TUE, NINE, TEN)), List.of())), "subsystemId");

        assertThat(count("release_window")).as("no window row is written").isEqualTo(windowsBefore);
        assertThat(count("window_rule")).as("no rule row is written").isEqualTo(rulesBefore);
        assertThat(windows.effectiveWindowForUnit(unitId).scope())
            .as("the inherited system window is untouched")
            .isEqualTo("SUBSYSTEM");
    }

    @Test
    void a_unit_override_cannot_be_cleared_when_the_system_is_offline() {
        long subsystemId = givenSubsystem("WU-OFFLINE-CLEAR");
        long unitId = givenUnit(subsystemId, "wu-offline-clear-unit");
        windows.save(new SaveCommand("UNIT", unitId, true, null,
            List.of(new RuleInput(MON, NINE, TEN)), List.of()));

        jdbc.update("UPDATE subsystem SET status = 'OFFLINE' WHERE id = ?", subsystemId);

        assertForbidden(() -> windows.clearUnitOverride(unitId), "subsystemId");

        assertThat(windows.effectiveWindowForUnit(unitId).scope())
            .as("a refused clear leaves the override in place")
            .isEqualTo("UNIT");
        assertThat(count("release_window")).isEqualTo(1);
    }

    @Test
    void clearing_an_unknown_unit_is_a_40000() {
        assertParamInvalid(() -> windows.clearUnitOverride(999_999L), "unitId");
        assertParamInvalid(() -> windows.clearUnitOverride(0L), "unitId");
    }

    @Test
    void clearing_a_unit_override_requires_the_unit_in_scope() {
        long subsystemId = givenSubsystem("WU-CLEAR-SCOPE");
        long unitId = givenUnit(subsystemId, "wu-clear-scope-unit");
        windows.save(new SaveCommand("UNIT", unitId, true, null,
            List.of(new RuleInput(MON, NINE, TEN)), List.of()));

        TestUserContext.noUnits("wu-clear-outsider");
        assertForbidden(() -> windows.clearUnitOverride(unitId), "unitId");
        assertThat(windows.effectiveWindowForUnit(unitId).scope())
            .as("a denied clear must not delete the override")
            .isEqualTo("UNIT");

        TestUserContext.scoped("wu-clear-insider", unitId);
        windows.clearUnitOverride(unitId);
        assertThat(windows.effectiveWindowForUnit(unitId)).isNull();
    }

    // ------------------------------------------------------------------ fixtures

    private long givenSubsystem(String name) {
        jdbc.update("INSERT INTO subsystem (name, owner_id, status, created_at, updated_at)"
            + " VALUES (?, 'wu-owner', 'ONLINE', NOW(3), NOW(3))", name);
        Long id = jdbc.queryForObject("SELECT id FROM subsystem WHERE name = ?", Long.class, name);
        return id == null ? 0L : id;
    }

    private long givenUnit(long subsystemId, String name) {
        jdbc.update("INSERT INTO deploy_unit (subsystem_id, name, type, owner_id, status,"
                + " created_at, updated_at) VALUES (?, ?, 'UNIT', 'wu-owner', 'ACTIVE', NOW(3),"
                + " NOW(3))", subsystemId, name);
        Long id = jdbc.queryForObject("SELECT id FROM deploy_unit WHERE name = ?", Long.class,
            name);
        return id == null ? 0L : id;
    }

    private int count(String table) {
        Integer value = jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
        return value == null ? 0 : value;
    }

    private static Instant instant(LocalDate date, int hour, int minute) {
        return date.atTime(hour, minute).atZone(SHANGHAI).toInstant();
    }

    private static void assertForbidden(
            org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String field) {
        assertThatThrownBy(call).isInstanceOfSatisfying(BizException.class, ex -> {
            assertThat(ex.getError()).isEqualTo(BizError.FORBIDDEN);
            assertThat((Map<String, Object>) ex.getPayload())
                .as("the payload names the offending scope")
                .containsKey(field);
        });
    }

    private static void assertParamInvalid(
            org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String field) {
        assertThatThrownBy(call).isInstanceOfSatisfying(BizException.class, ex -> {
            assertThat(ex.getError()).isEqualTo(BizError.PARAM_INVALID);
            assertThat((Map<String, Object>) ex.getPayload())
                .as("the payload names the offending field")
                .containsKey(field);
        });
    }
}

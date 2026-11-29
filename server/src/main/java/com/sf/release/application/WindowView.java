package com.sf.release.application;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

/**
 * Read model of one effective release window (see {@code WindowService.effectiveWindow} and
 * {@code WindowService.effectiveWindowForUnit}).
 *
 * <p>{@code scope} names which level decided the window: {@code UNIT} (the unit has its own
 * override, {@code inherited = false}) or {@code SUBSYSTEM} (a unit without an override falls back
 * to its subsystem's window, {@code inherited = true}). {@code inherited} is therefore true only
 * for a unit read that fell back; a subsystem read never inherits. {@code scopeId} is the id of
 * that level: {@code deploy_unit.id} for {@code UNIT}, {@code subsystem.id} for
 * {@code SUBSYSTEM}. A unit that does not exist is rejected with 40000 (fail-closed), whereas a
 * subsystem without a window is not an error: it answers {@code configured:false}.
 * {@code enabled = false} means the operator switched the constraint off ("always inside"), which
 * is not the same as "no window configured" — the latter makes the resolution return {@code null}
 * and the page renders {@code configured: false}.
 *
 * <p>The nested {@link RuleView}/{@link ExceptionView} records are the flattened domain records:
 * they keep the web layer free of {@code domain} types.
 */
public record WindowView(Long id, String scope, long scopeId, boolean enabled, String timezone,
                         List<RuleView> rules, List<ExceptionView> exceptions, boolean inherited) {

    public WindowView {
        rules = rules == null ? List.of() : List.copyOf(rules);
        exceptions = exceptions == null ? List.of() : List.copyOf(exceptions);
    }

    /** One weekly slot; {@code dayOfWeek} is the ISO weekday (1 = Monday .. 7 = Sunday). */
    public record RuleView(int dayOfWeek, LocalTime start, LocalTime end) {
    }

    /** One date exception; {@code mode} is {@code OPEN} or {@code CLOSED}. */
    public record ExceptionView(LocalDate date, String mode, LocalTime start, LocalTime end) {
    }
}
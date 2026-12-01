package com.sf.release.application;

/**
 * The answer of {@code POST /api/v1/windows/check} (and of every admission window evaluation).
 *
 * <p>The two flags keep the two "allowed anyway" cases apart, exactly as {@code WindowCheck}
 * documents them: {@code configured = false} means no window exists and {@code inWindow} is false
 * (an unconfigured unit or subsystem still needs approval); {@code configured = true,
 * enabled = false} means the constraint was switched off and {@code inWindow} is true without any
 * span. When {@code enabled} is true, {@code span} is the span containing the evaluated instant
 * (null when outside) and {@code next} the following span (null when none opens within seven
 * days).
 *
 * <p>{@code windowId}, {@code timezone}, {@code scope} and {@code inherited} describe <em>which</em>
 * window decided: {@code scope} is {@code UNIT} when the unit has its own override, and
 * {@code SUBSYSTEM} when the unit falls back to its subsystem's window (then {@code inherited} is
 * true). The page can say "沿用所属系统窗口（Asia/Shanghai）" instead of implying the unit has rules
 * of its own. All four are null/false when nothing is configured.
 */
public record WindowCheckView(boolean inWindow, WindowSpanView span, WindowSpanView next,
                              boolean configured, Long windowId, boolean enabled, String timezone,
                              String scope, boolean inherited, boolean advisory) {
}
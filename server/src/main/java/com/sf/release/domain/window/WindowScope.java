package com.sf.release.domain.window;

/**
 * The scope of a {@link ReleaseWindow}: the window of one subsystem (系统), or the override of
 * one deployment unit (部署单元). There is deliberately no platform-wide scope any more: a unit
 * falls back to its subsystem's window, and a subsystem without a window has none. The names are
 * part of the API contract.
 */
public enum WindowScope {
    SUBSYSTEM,
    UNIT
}

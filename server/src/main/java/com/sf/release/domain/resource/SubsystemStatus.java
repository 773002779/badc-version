package com.sf.release.domain.resource;

/**
 * Lifecycle of a subsystem. A newly created subsystem is {@code DRAFT} (not yet online);
 * {@code ONLINE} systems take part in the regular strict release flow, and {@code OFFLINE}
 * is the terminal state for a system that was taken out of service. The stored value is the
 * enum name, matching the database default {@code DRAFT} (V41).
 */
public enum SubsystemStatus {
    DRAFT,
    ONLINE,
    OFFLINE
}

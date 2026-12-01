package com.sf.release.domain.resource;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * A subsystem: the organisational unit that owns code repositories and deployment units.
 *
 * <p>The record is a pure domain value (no framework types). Text fields are normalised on
 * construction: surrounding whitespace is removed and empty strings become {@code null},
 * so the database never stores {@code "  SCC "} or {@code ""}. Required-field validation
 * lives in the application service, which can report {@code PARAM_INVALID} with the right
 * payload; this constructor only guarantees the shape of the value.
 *
 * <p><strong>Attributes (slice 4-2).</strong> {@code deployEnvs} holds the selected
 * {@code DEPLOY_ENV} dictionary codes (an empty list stores {@code null} as CSV in the
 * database), {@code businessLine} is one {@code BUSINESS_LINE} code or {@code null}, and
 * {@code level} is the closed {@code L1/L2/L3} vocabulary with the database default
 * {@code L3} applied in memory as well.
 */
public record Subsystem(
    Long id,
    String name,
    String ownerId,
    String agentId,
    SubsystemStatus status,
    String description,
    String gitUrl,
    String codingProject,
    List<String> deployEnvs,
    String businessLine,
    String level,
    Instant createdAt,
    Instant updatedAt) {

    public Subsystem {
        name = trimToNull(name);
        ownerId = trimToNull(ownerId);
        agentId = trimToNull(agentId);
        description = trimToNull(description);
        gitUrl = trimToNull(gitUrl);
        codingProject = trimToNull(codingProject);
        deployEnvs = normalizeEnvs(deployEnvs);
        businessLine = trimToNull(businessLine);
        level = defaultLevel(level);
        status = status == null ? SubsystemStatus.DRAFT : status;
    }

    /** Whether the system has gone online; a {@code DRAFT} or {@code OFFLINE} one has not. */
    public boolean isOnline() {
        return status == SubsystemStatus.ONLINE;
    }

    private static List<String> normalizeEnvs(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<String> codes = new ArrayList<>();
        for (String code : raw) {
            String trimmed = trimToNull(code);
            if (trimmed != null && !codes.contains(trimmed)) {
                codes.add(trimmed);
            }
        }
        return List.copyOf(codes);
    }

    private static String defaultLevel(String raw) {
        String trimmed = trimToNull(raw);
        return trimmed == null ? "L3" : trimmed;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}

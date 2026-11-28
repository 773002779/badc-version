package com.sf.release.domain.dict;

import java.time.Instant;
import java.util.Set;

/**
 * One dictionary entry of the dictionary domain (slice 4-1): the values a subsystem form picks
 * from, stored in {@code app_dict} and maintained by the ops master without a release.
 *
 * <p>The record is a pure domain value (no framework types). The two governed dictionary types
 * are {@link #TYPE_DEPLOY_ENV} (the multi-select vendor list stored as CSV on
 * {@code subsystem.deploy_envs}) and {@link #TYPE_BUSINESS_LINE} (the single-select stored on
 * {@code subsystem.business_line}); the factory rejects any other type with an
 * {@link IllegalArgumentException}, because a value of an unknown dictionary type can only be a
 * programming error once the application layer has already answered 40000 to the caller.
 * Request validation (which reports {@code PARAM_INVALID} with a payload) lives in
 * {@code DictAppService}; this constructor only guarantees the shape of the value.
 */
public record AppDict(
    long id,
    String dictType,
    String code,
    String label,
    int sort,
    boolean enabled,
    Instant createdAt,
    Instant updatedAt) {

    public static final String TYPE_DEPLOY_ENV = "DEPLOY_ENV";
    public static final String TYPE_BUSINESS_LINE = "BUSINESS_LINE";

    /** The dictionary types the platform governs; also the seed contract of V35. */
    public static final Set<String> DICT_TYPES = Set.of(TYPE_DEPLOY_ENV, TYPE_BUSINESS_LINE);

    public AppDict {
        if (dictType == null || !DICT_TYPES.contains(dictType)) {
            throw new IllegalArgumentException("unknown dict type: " + dictType);
        }
        code = trimToNull(code);
        label = trimToNull(label);
    }

    /** Whether {@code raw} names one of the two governed dictionary types. */
    public static boolean isKnownType(String raw) {
        return raw != null && DICT_TYPES.contains(raw.trim());
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}

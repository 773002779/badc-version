package com.sf.release.infra.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Read-only directory of local users. A subsystem owner, tool authorisation agent or duty-matrix
 * member must be an existing {@code ACTIVE} {@code app_user}; the application layer uses the
 * existence check, the keyword search of the picker ({@code /api/v1/users}) and the id → name map
 * that decorates the duty-matrix rows.
 *
 * <p>The search is deliberately limited to {@code ACTIVE} users and 20 rows: it backs a type-ahead
 * (工号前缀 or 姓名模糊), not a paged directory. A blank keyword returns an empty list instead of the
 * first page, so an omitted query never enumerates the user table.
 */
@Repository
public class AppUserRepository {

    private static final String ACTIVE = "ACTIVE";

    /** Upper bound of a type-ahead answer; the UI needs a short list, not the whole directory. */
    static final int SEARCH_LIMIT = 20;

    private final JdbcTemplate jdbcTemplate;

    public AppUserRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /** One directory entry: the 工号, the display name and the stored status. */
    public record UserBrief(String id, String name, String status) {
    }

    /**
     * Whether the user exists and is {@code ACTIVE}. The 工号 is normalized to lower case and
     * compared with {@code LOWER(id)}, matching the case-insensitive collation of the unique key
     * ({@code uk_matrix}) so validation and the database agree on identity.
     */
    public boolean existsActive(String userId) {
        if (userId == null || userId.isBlank()) {
            return false;
        }
        String normalized = userId.trim().toLowerCase(Locale.ROOT);
        Integer count = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM app_user WHERE LOWER(id) = ? AND status = ?",
            Integer.class, normalized, ACTIVE);
        return count != null && count > 0;
    }

    /**
     * Type-ahead search over active users: {@code id} matches as a prefix (工号前缀), {@code name} as
     * a substring (姓名模糊). The user keyword is escaped, so {@code %}, {@code _} and {@code \} match
     * literally; the answer is ordered by id for a stable list.
     *
     * @param keyword the typed fragment; blank/blank-only returns an empty list
     */
    public List<UserBrief> search(String keyword) {
        String term = trimToNull(keyword);
        if (term == null) {
            return List.of();
        }
        String escaped = escapeLike(term);
        return jdbcTemplate.query(
            "SELECT id, name, status FROM app_user"
                + " WHERE (id LIKE ? ESCAPE '\\\\' OR name LIKE ? ESCAPE '\\\\')"
                + " AND status = ? ORDER BY id LIMIT " + SEARCH_LIMIT,
            (rs, rowNum) -> new UserBrief(rs.getString("id"), rs.getString("name"),
                rs.getString("status")),
            escaped + "%", "%" + escaped + "%", ACTIVE);
    }

    /**
     * The display names of the given users, keyed by id. A missing user is simply absent from the
     * map so the caller can fall back to the stored id (a matrix row may predate a renamed or
     * removed directory entry).
     */
    public Map<String, String> namesByIds(Collection<String> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return Map.of();
        }
        List<String> ids = List.copyOf(userIds);
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        Map<String, String> names = new LinkedHashMap<>();
        jdbcTemplate.query("SELECT id, name FROM app_user WHERE id IN (" + placeholders + ")",
            rs -> {
                names.put(rs.getString("id"), rs.getString("name"));
            }, ids.toArray());
        return names;
    }

    /** Escapes LIKE metacharacters so the keyword matches literally ({@code ESCAPE '\\'}). */
    private static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}

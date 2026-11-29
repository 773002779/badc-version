package com.sf.release.dict;

import com.sf.release.application.DictAppService;
import com.sf.release.application.DictAppService.DictView;
import com.sf.release.application.DictAppService.SaveCmd;
import com.sf.release.common.BizError;
import com.sf.release.common.BizException;
import com.sf.release.common.security.Permissions;
import com.sf.release.infra.security.TestUserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Domain behaviour of the dictionary slice (tech design slice 4-1): the two governed dictionary
 * types (DEPLOY_ENV vendors, BUSINESS_LINE), the {@code (sort, code)} picker order, the
 * per-type uniqueness of {@code code}, and the SETTING_UPDATE audit trail of every mutation.
 *
 * <p>Rows are seeded through {@link JdbcTemplate} exactly like the settings tests: the service
 * under test is the only writer under assertion, and the shared schema is left with the V35
 * seed rows restored so later slices (and repeated runs) still see them.
 */
@SpringBootTest
@ActiveProfiles("test")
public class DictAppServiceTest {

    private static final String ADMIN = "dict-svc-admin";

    @Autowired DictAppService dictService;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        TestUserContext.as(ADMIN, Set.of("ADMIN"), Set.of(Permissions.DICT_MANAGE));
        jdbc.update("DELETE FROM audit_log");
        cleanDicts(jdbc);
    }

    @AfterEach
    void tearDown() {
        TestUserContext.clear();
        jdbc.update("DELETE FROM audit_log");
        resetDicts(jdbc);
    }

    // ------------------------------------------------------------------ list

    @Test
    void list_orders_by_sort_then_code_and_only_within_the_type() {
        insertDict(jdbc, "DEPLOY_ENV", "ZZZ", "z", 2, 1);
        insertDict(jdbc, "DEPLOY_ENV", "AAA", "a", 2, 1);
        insertDict(jdbc, "DEPLOY_ENV", "MMM", "m", 1, 1);
        insertDict(jdbc, "BUSINESS_LINE", "AAA", "a", 0, 1);

        List<DictView> rows = dictService.list("DEPLOY_ENV");

        assertThat(rows).extracting(DictView::code).containsExactly("MMM", "AAA", "ZZZ");
        DictView first = rows.get(0);
        assertThat(first.id()).isGreaterThan(0);
        assertThat(first.dictType()).isEqualTo("DEPLOY_ENV");
        assertThat(first.label()).isEqualTo("m");
        assertThat(first.sort()).isEqualTo(1);
        assertThat(first.enabled()).isTrue();
    }

    @Test
    void list_hides_disabled_entries() {
        insertDict(jdbc, "DEPLOY_ENV", "AWS", "亚马逊云", 4, 0);
        insertDict(jdbc, "DEPLOY_ENV", "ALI", "阿里云", 2, 1);

        List<DictView> rows = dictService.list("DEPLOY_ENV");

        assertThat(rows).extracting(DictView::code).containsExactly("ALI");
    }

    @Test
    void list_with_include_disabled_returns_the_disabled_rows_in_sort_order() {
        insertDict(jdbc, "DEPLOY_ENV", "AWS", "亚马逊云", 4, 0);
        insertDict(jdbc, "DEPLOY_ENV", "ALI", "阿里云", 2, 1);
        insertDict(jdbc, "DEPLOY_ENV", "PRIVATE", "私有云", 6, 0);

        List<DictView> rows = dictService.list("DEPLOY_ENV", true);

        assertThat(rows).extracting(DictView::code).containsExactly("ALI", "AWS", "PRIVATE");
        assertThat(rows).extracting(DictView::enabled).containsExactly(true, false, false);
    }

    @Test
    void list_with_include_disabled_requires_dict_manage() {
        TestUserContext.as("dict-svc-dev", Set.of("DEV"), Set.of());
        insertDict(jdbc, "DEPLOY_ENV", "PRIVATE", "私有云", 6, 0);

        Throwable thrown = catchThrowable(() -> dictService.list("DEPLOY_ENV", true));

        assertThat(thrown).isInstanceOf(BizException.class);
        BizException forbidden = (BizException) thrown;
        assertThat(forbidden.getError()).isEqualTo(BizError.FORBIDDEN);
        assertThat(forbidden.getError().getCode()).isEqualTo(40009);
        // The picker read stays open to the same caller and still hides the disabled row.
        assertThat(dictService.list("DEPLOY_ENV")).isEmpty();
    }

    @Test
    void list_rejects_an_unknown_dict_type() {
        Throwable thrown = catchThrowable(() -> dictService.list("VENDOR"));

        assertThat(thrown).isInstanceOf(BizException.class);
        assertThat(((BizException) thrown).getError()).isEqualTo(BizError.PARAM_INVALID);
    }

    // ------------------------------------------------------------------ save

    @Test
    void save_new_rejects_a_duplicate_code_within_the_type_but_not_across_types() {
        insertDict(jdbc, "DEPLOY_ENV", "AWS", "亚马逊云", 4, 1);

        Throwable thrown = catchThrowable(() -> dictService.save(
            new SaveCmd(null, "DEPLOY_ENV", "AWS", "亚马逊云国际", 5, true)));

        assertThat(thrown).isInstanceOf(BizException.class);
        BizException conflict = (BizException) thrown;
        assertThat(conflict.getError()).isEqualTo(BizError.CONFLICT);
        assertThat(conflict.getError().getCode()).isEqualTo(40002);

        // uk_dict is per (dict_type, code): the same code under another type is a different entry.
        DictView saved = dictService.save(
            new SaveCmd(null, "BUSINESS_LINE", "AWS", "亚马逊云", 1, true));
        assertThat(saved.dictType()).isEqualTo("BUSINESS_LINE");
        assertThat(saved.code()).isEqualTo("AWS");
        assertThat(saved.id()).isGreaterThan(0);
    }

    @Test
    void save_new_rejects_an_unknown_dict_type() {
        Throwable thrown = catchThrowable(() -> dictService.save(
            new SaveCmd(null, "VENDOR", "AWS", "亚马逊云", 1, true)));

        assertThat(thrown).isInstanceOf(BizException.class);
        BizException invalid = (BizException) thrown;
        assertThat(invalid.getError()).isEqualTo(BizError.PARAM_INVALID);
        assertThat(invalid.getError().getCode()).isEqualTo(40000);
    }

    @Test
    void save_update_renames_the_label_and_records_the_setting_update_audit() {
        long id = insertDict(jdbc, "DEPLOY_ENV", "AWS", "亚马逊云", 4, 1);

        DictView view = dictService.save(new SaveCmd(id, "DEPLOY_ENV", "AWS", "亚马逊云国际", 4, true));

        assertThat(view.id()).isEqualTo(id);
        assertThat(view.code()).isEqualTo("AWS");
        assertThat(view.label()).isEqualTo("亚马逊云国际");
        assertThat(view.enabled()).isTrue();
        assertThat(jdbc.queryForObject("SELECT label FROM app_dict WHERE id = ?", String.class, id))
            .isEqualTo("亚马逊云国际");

        Integer audits = jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_log WHERE action = 'SETTING_UPDATE' AND object_id = ?",
            Integer.class, "DEPLOY_ENV:AWS");
        assertThat(audits).isEqualTo(1);
    }

    @Test
    void save_rejects_a_code_containing_a_comma() {
        Throwable thrown = catchThrowable(() -> dictService.save(
            new SaveCmd(null, "DEPLOY_ENV", "ALI,TENCENT", "两家云", 1, true)));

        assertThat(thrown).isInstanceOf(BizException.class);
        BizException invalid = (BizException) thrown;
        assertThat(invalid.getError()).isEqualTo(BizError.PARAM_INVALID);
        assertThat(invalid.getError().getCode()).isEqualTo(40000);
        assertThat(invalid.getMessage()).contains("逗号");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM app_dict WHERE code LIKE 'ALI%'",
            Integer.class)).isZero();
    }

    @Test
    void save_update_rejects_a_dict_type_change_with_40000() {
        long id = insertDict(jdbc, "DEPLOY_ENV", "AWS", "亚马逊云", 4, 1);

        Throwable thrown = catchThrowable(() -> dictService.save(
            new SaveCmd(id, "BUSINESS_LINE", "AWS", "亚马逊云", 4, true)));

        assertThat(thrown).isInstanceOf(BizException.class);
        BizException invalid = (BizException) thrown;
        assertThat(invalid.getError()).isEqualTo(BizError.PARAM_INVALID);
        assertThat(invalid.getError().getCode()).isEqualTo(40000);
        assertThat(invalid.getMessage()).contains("字典类型不可修改");
        assertThat(jdbc.queryForObject("SELECT dict_type FROM app_dict WHERE id = ?", String.class,
            id)).isEqualTo("DEPLOY_ENV");
    }

    @Test
    void save_update_rejects_a_code_change_with_40002() {
        long id = insertDict(jdbc, "DEPLOY_ENV", "AWS", "亚马逊云", 4, 1);

        Throwable thrown = catchThrowable(() -> dictService.save(
            new SaveCmd(id, "DEPLOY_ENV", "AWS2", "亚马逊云", 4, true)));

        assertThat(thrown).isInstanceOf(BizException.class);
        BizException conflict = (BizException) thrown;
        assertThat(conflict.getError()).isEqualTo(BizError.CONFLICT);
        assertThat(conflict.getError().getCode()).isEqualTo(40002);
        assertThat(conflict.getMessage()).contains("字典编码不可修改");
        assertThat(jdbc.queryForObject("SELECT code FROM app_dict WHERE id = ?", String.class, id))
            .isEqualTo("AWS");
    }

    // ------------------------------------------------------------------ delete

    @Test
    void delete_removes_an_existing_row_and_rejects_a_missing_one() {
        long id = insertDict(jdbc, "BUSINESS_LINE", "BANK", "银行", 1, 1);

        dictService.delete(id);
        assertThat(countRows(id)).isZero();

        Throwable thrown = catchThrowable(() -> dictService.delete(987_654_321L));
        assertThat(thrown).isInstanceOf(BizException.class);
        BizException invalid = (BizException) thrown;
        assertThat(invalid.getError()).isEqualTo(BizError.PARAM_INVALID);
        assertThat(invalid.getError().getCode()).isEqualTo(40000);
    }

    // ------------------------------------------------------------------ helpers shared with the controller test

    /** Deletes every dictionary row; the caller is expected to seed its own. */
    static void cleanDicts(JdbcTemplate jdbc) {
        jdbc.update("DELETE FROM app_dict");
    }

    /**
     * Deletes every row and restores the V35 seed set, so the shared test schema keeps the
     * seeded vendor list for the later slices and for repeated runs of the suite.
     */
    public static void resetDicts(JdbcTemplate jdbc) {
        cleanDicts(jdbc);
        jdbc.update("INSERT INTO app_dict (dict_type, code, label, sort, enabled, created_at,"
                + " updated_at) VALUES"
            + " ('DEPLOY_ENV', 'HUAWEI', '华为云', 1, 1, NOW(3), NOW(3)),"
            + " ('DEPLOY_ENV', 'ALI', '阿里云', 2, 1, NOW(3), NOW(3)),"
            + " ('DEPLOY_ENV', 'GOOGLE', '谷歌云', 3, 1, NOW(3), NOW(3)),"
            + " ('DEPLOY_ENV', 'AWS', '亚马逊云', 4, 1, NOW(3), NOW(3)),"
            + " ('DEPLOY_ENV', 'TENCENT', '腾讯云', 5, 1, NOW(3), NOW(3)),"
            + " ('DEPLOY_ENV', 'PRIVATE', '私有云', 6, 1, NOW(3), NOW(3))");
    }

    static long insertDict(JdbcTemplate jdbc, String dictType, String code, String label,
                           int sort, int enabled) {
        jdbc.update("INSERT INTO app_dict (dict_type, code, label, sort, enabled, created_at,"
                + " updated_at) VALUES (?, ?, ?, ?, ?, NOW(3), NOW(3))",
            dictType, code, label, sort, enabled);
        Long id = jdbc.queryForObject(
            "SELECT id FROM app_dict WHERE dict_type = ? AND code = ?", Long.class, dictType, code);
        return id == null ? 0L : id;
    }

    private Integer countRows(long id) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM app_dict WHERE id = ?", Integer.class, id);
    }
}

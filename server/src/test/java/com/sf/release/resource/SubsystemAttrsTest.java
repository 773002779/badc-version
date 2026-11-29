package com.sf.release.resource;

import com.sf.release.application.SubsystemAppService;
import com.sf.release.application.SubsystemAppService.CreateCmd;
import com.sf.release.application.SubsystemAppService.PageQuery;
import com.sf.release.application.SubsystemAppService.SubsystemView;
import com.sf.release.application.SubsystemAppService.UpdateCmd;
import com.sf.release.common.BizError;
import com.sf.release.common.BizException;
import com.sf.release.dict.DictAppServiceTest;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The three subsystem attributes of slice 4-2 ({@code deployEnvs} / {@code businessLine} /
 * {@code level}) against the real test schema: the dictionary whitelist is the only source of
 * valid env and business-line codes, {@code level} is the closed L1/L2/L3 vocabulary, and the
 * pre-V35 call paths keep their defaults (no envs, level {@code L3}).
 *
 * <p>Rows are seeded through {@link JdbcTemplate}; the service under test is the only writer
 * under assertion. The dictionary rows are reseeded per test so the suite never depends on the
 * order other test classes leave {@code app_dict} in.
 */
@SpringBootTest
@ActiveProfiles("test")
class SubsystemAttrsTest {

    private static final String OWNER = "01388007";
    private static final int PARAM_INVALID_CODE = 40000;

    @Autowired SubsystemAppService service;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void resetFixtures() {
        jdbc.update("DELETE FROM subsystem");
        jdbc.update("DELETE FROM app_dict");
        jdbc.update("DELETE FROM app_user WHERE id = ?", OWNER);
        givenUser(OWNER);
        // The whitelist of this slice: two enabled env codes, one disabled entry that must
        // stay invisible to the whitelist, and one business line.
        givenDict("DEPLOY_ENV", "ALI", "阿里云", 1, 1);
        givenDict("DEPLOY_ENV", "PRIVATE", "私有云", 2, 1);
        givenDict("DEPLOY_ENV", "GOOGLE", "谷歌云", 3, 0);
        givenDict("BUSINESS_LINE", "ALI", "阿里", 1, 1);
        // Creation records the caller as PRIMARY_OPS, so a service-level test installs an
        // active caller; the HTTP seam normally authenticates one.
        TestUserContext.as(OWNER, Set.of(), Set.of());
    }

    @AfterEach
    void restoreV35Seed() {
        // The caller installed in @BeforeEach is thread-local; clear it so no later test inherits
        // this class's identity.
        TestUserContext.clear();
        // Leave the shared schema with the V35 seed rows, exactly like DictControllerTest: other
        // classes and repeated runs must not depend on this class's private dictionary fixture.
        DictAppServiceTest.resetDicts(jdbc);
    }

    @Test
    void create_with_the_three_attrs_round_trips() {
        long id = service.create(new CreateCmd("SCC-ATTRS", OWNER, null, null, null, null,
            List.of("ALI", "PRIVATE"), "ALI", "L2"));

        SubsystemView view = service.get(id);
        assertThat(view.deployEnvs()).containsExactly("ALI", "PRIVATE");
        assertThat(view.businessLine()).isEqualTo("ALI");
        assertThat(view.level()).isEqualTo("L2");
    }

    @Test
    void create_rejects_an_unknown_deploy_env_code() {
        Throwable thrown = catchThrowable(() -> service.create(new CreateCmd(
            "SCC-ATTRS", OWNER, null, null, null, null, List.of("ALI", "XX"), null, null)));

        assertThat(thrown).isInstanceOf(BizException.class);
        assertThat(((BizException) thrown).getError()).isEqualTo(BizError.PARAM_INVALID);
        assertThat(((BizException) thrown).getError().getCode()).isEqualTo(PARAM_INVALID_CODE);
        assertThat(thrown).hasMessageContaining("部署环境");

        // A disabled dictionary entry is invisible to the whitelist as well.
        assertThatThrownBy(() -> service.create(new CreateCmd(
            "SCC-ATTRS", OWNER, null, null, null, null, List.of("GOOGLE"), null, null)))
            .isInstanceOf(BizException.class)
            .extracting("error").isEqualTo(BizError.PARAM_INVALID);
    }

    @Test
    void create_rejects_a_business_line_outside_the_dictionary() {
        assertThatThrownBy(() -> service.create(new CreateCmd(
            "SCC-ATTRS", OWNER, null, null, null, null, null, "RETAIL", null)))
            .isInstanceOf(BizException.class)
            .extracting("error").isEqualTo(BizError.PARAM_INVALID)
            .satisfies(error -> assertThat(((BizError) error).getCode())
                .isEqualTo(PARAM_INVALID_CODE));
    }

    @Test
    void create_rejects_an_unknown_level_and_defaults_to_l3() {
        assertThatThrownBy(() -> service.create(new CreateCmd(
            "SCC-ATTRS", OWNER, null, null, null, null, null, null, "L4")))
            .isInstanceOf(BizException.class)
            .extracting("error").isEqualTo(BizError.PARAM_INVALID);

        long id = service.create(new CreateCmd("SCC-ATTRS", OWNER, null));
        assertThat(service.get(id).level()).isEqualTo("L3");
        assertThat(jdbc.queryForObject(
            "SELECT level FROM subsystem WHERE id = ?", String.class, id)).isEqualTo("L3");
    }

    @Test
    void update_fully_replaces_the_base_info_attrs_and_keeps_the_level() {
        long id = service.create(new CreateCmd("SCC-ATTRS", OWNER, null, null, null, null,
            List.of("ALI", "PRIVATE"), "ALI", "L2"));

        service.update(id, new UpdateCmd("SCC-ATTRS", OWNER, null, null, null, null, null,
            List.of("ALI"), null));

        SubsystemView view = service.get(id);
        assertThat(view.deployEnvs()).containsExactly("ALI");
        assertThat(view.businessLine()).isNull();
        assertThat(view.level())
            .as("level belongs to updateLevel, so a base-info save never moves it")
            .isEqualTo("L2");
    }

    @Test
    void the_legacy_create_path_keeps_the_defaults() {
        long id = service.create(new CreateCmd("SCC-ATTRS", OWNER, null));

        SubsystemView view = service.get(id);
        assertThat(view.deployEnvs()).isNotNull().isEmpty();
        assertThat(view.businessLine()).isNull();
        assertThat(view.level()).isEqualTo("L3");
    }

    @Test
    void the_list_filters_narrow_by_env_business_line_and_level() {
        long ali = service.create(new CreateCmd("SCC-ALI", OWNER, null, null, null, null,
            List.of("ALI"), "ALI", "L1"));
        long privateCloud = service.create(new CreateCmd("SCC-PRIVATE", OWNER, null, null, null,
            null, List.of("PRIVATE"), null, null));

        assertThat(service.page(new PageQuery(1, 10, null, "ALI", null, null)).total()).isEqualTo(1);
        assertThat(service.page(new PageQuery(1, 10, null, "ALI", null, null)).records())
            .extracting(SubsystemView::name).containsExactly("SCC-ALI");
        // Containment: a row listing only PRIVATE does not match the env code ALI.
        assertThat(service.page(new PageQuery(1, 10, null, "PRIVATE", null, null)).total())
            .isEqualTo(1);
        assertThat(service.page(new PageQuery(1, 10, null, "ALI", "ALI", null)).total())
            .isEqualTo(1);
        assertThat(service.page(new PageQuery(1, 10, null, null, null, "L1")).total()).isEqualTo(1);
        assertThat(service.page(new PageQuery(1, 10, null, null, null, "L3")).total()).isEqualTo(1);
        assertThat(service.page(new PageQuery(1, 10, null, null, null, null)).total()).isEqualTo(2);
        // The unfiltered keyword path still behaves (the three-arg ctor delegates).
        assertThat(service.page(new PageQuery(1, 10, null)).total()).isEqualTo(2);
    }

    @Test
    void the_list_filters_are_codes_only_and_reject_wildcards() {
        service.create(new CreateCmd("SCC-ALI", OWNER, null, null, null, null,
            List.of("ALI"), "ALI", "L1"));

        // LIKE metacharacters are escaped, so `%` and `_` are literal characters: such a code
        // is a valid filter that simply matches no row (no 40000, no wildcard scan).
        assertThat(service.page(new PageQuery(1, 10, null, "%", null, null)).total()).isZero();
        assertThat(service.page(new PageQuery(1, 10, null, "ALI_", null, null)).total()).isZero();

        // The level filter is still the closed vocabulary, normalised to upper case.
        assertThat(service.page(new PageQuery(1, 10, null, null, null, "l1")).total()).isEqualTo(1);
        for (String bad : List.of("L4", "l1x")) {
            assertThatThrownBy(() -> service.page(new PageQuery(1, 10, null, null, null, bad)))
                .isInstanceOf(BizException.class)
                .extracting("error").isEqualTo(BizError.PARAM_INVALID)
                .satisfies(error -> assertThat(((BizError) error).getCode())
                    .isEqualTo(PARAM_INVALID_CODE));
        }
    }

    private void givenUser(String userId) {
        jdbc.update("INSERT INTO app_user (id, name, status, created_at) VALUES (?, ?, 'ACTIVE', NOW(3))",
            userId, "用户" + userId);
    }

    private void givenDict(String dictType, String code, String label, int sort, int enabled) {
        jdbc.update("INSERT INTO app_dict (dict_type, code, label, sort, enabled, created_at,"
                + " updated_at) VALUES (?, ?, ?, ?, ?, NOW(3), NOW(3))",
            dictType, code, label, sort, enabled);
    }
}

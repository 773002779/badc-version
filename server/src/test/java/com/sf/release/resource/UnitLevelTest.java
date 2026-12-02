package com.sf.release.resource;

import com.sf.release.application.SubsystemAppService;
import com.sf.release.application.UnitAppService;
import com.sf.release.application.UnitAppService.CreateCmd;
import com.sf.release.application.UnitAppService.UnitView;
import com.sf.release.application.UnitAppService.UpdateCmd;
import com.sf.release.common.BizError;
import com.sf.release.common.BizException;
import com.sf.release.infra.security.TestUserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The unit-level attribute of slice 4-2 against the real test schema: {@code level} is the
 * closed L1/L2/L3 vocabulary on the edit command, and {@code effectiveLevel} falls back to the
 * owning subsystem's level when the unit itself carries none.
 */
@SpringBootTest
@ActiveProfiles("test")
class UnitLevelTest {

    private static final String OWNER = "01388007";

    @Autowired UnitAppService unitService;
    @Autowired SubsystemAppService subsystemService;
    @Autowired JdbcTemplate jdbc;

    private long subsystemId;
    private long unitId;

    @BeforeEach
    void resetFixtures() {
        // The subsystem is created through the service, which records the caller as its
        // PRIMARY_OPS: unit writes are authorised by that matrix row, and the caller keeps
        // unrestricted unit scope for the reads.
        TestUserContext.as(OWNER, Set.of(), Set.of());
        jdbc.update("DELETE FROM env_de");
        jdbc.update("DELETE FROM coding_task_binding");
        jdbc.update("DELETE FROM deploy_unit");
        jdbc.update("DELETE FROM subsystem_role");
        jdbc.update("DELETE FROM subsystem");
        jdbc.update("DELETE FROM app_user WHERE id = ?", OWNER);
        givenUser(OWNER);
        // The subsystem carries L2, so a unit with no own level inherits it.
        subsystemId = subsystemService.create(new SubsystemAppService.CreateCmd(
            "SCC-LEVEL", OWNER, null, null, null, null, null, null, "L2"));
        unitId = unitService.create(new CreateCmd(subsystemId, "quota-api", OWNER));
    }

    @AfterEach
    void clearUserContext() {
        TestUserContext.clear();
    }

    @Test
    void an_own_level_is_returned_as_both_level_and_effective_level() {
        unitService.update(unitId, new UpdateCmd(
            "quota-api", null, null, OWNER, null, null, null, null, null, null, null, null,
            null, null, null, null, "L1"));

        UnitView view = unitService.get(unitId);
        assertThat(view.level()).isEqualTo("L1");
        assertThat(view.effectiveLevel()).isEqualTo("L1");
    }

    @Test
    void a_null_level_inherits_the_subsystem_level() {
        assertThat(unitService.get(unitId).level()).isNull();
        assertThat(unitService.get(unitId).effectiveLevel()).isEqualTo("L2");

        // An explicit null on update keeps the inheritance.
        unitService.update(unitId, new UpdateCmd("quota-api", OWNER));
        assertThat(unitService.get(unitId).level()).isNull();
        assertThat(unitService.get(unitId).effectiveLevel()).isEqualTo("L2");
    }

    @Test
    void an_invalid_level_is_rejected() {
        assertThatThrownBy(() -> unitService.update(unitId, new UpdateCmd(
            "quota-api", null, null, OWNER, null, null, null, null, null, null, null, null,
            null, null, null, null, "L9")))
            .isInstanceOf(BizException.class)
            .extracting("error").isEqualTo(BizError.PARAM_INVALID)
            .satisfies(error -> assertThat(((BizError) error).getCode()).isEqualTo(40000));
    }

    private void givenUser(String userId) {
        jdbc.update("INSERT INTO app_user (id, name, status, created_at) VALUES (?, ?, 'ACTIVE', NOW(3))",
            userId, "用户" + userId);
    }
}

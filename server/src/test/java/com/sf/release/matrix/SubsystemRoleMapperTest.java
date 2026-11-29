package com.sf.release.matrix;

import com.sf.release.common.BizError;
import com.sf.release.common.BizException;
import com.sf.release.domain.matrix.SubsystemRole;
import com.sf.release.infra.repo.SubsystemRoleMapper;
import com.sf.release.infra.repo.po.SubsystemRolePO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Set;

import static com.sf.release.common.security.Permissions.CONTROL_EXECUTE_PROD;
import static com.sf.release.common.security.Permissions.CONTROL_FREEZE;
import static com.sf.release.common.security.Permissions.CONTROL_SUBMIT_PROD;
import static com.sf.release.common.security.Permissions.CONTROL_UNFREEZE;
import static com.sf.release.common.security.Permissions.DICT_MANAGE;
import static com.sf.release.common.security.Permissions.GATE_TEST_PASS;
import static com.sf.release.common.security.Permissions.GATE_TEST_REVOKE;
import static com.sf.release.common.security.Permissions.GATE_WAIVE;
import static com.sf.release.common.security.Permissions.ITEM_CREATE;
import static com.sf.release.common.security.Permissions.LOCK_FORCE_RELEASE;
import static com.sf.release.common.security.Permissions.RELEASE_DAILY;
import static com.sf.release.common.security.Permissions.RELEASE_PUBLISH;
import static com.sf.release.common.security.Permissions.ROLLBACK_CREATE;
import static com.sf.release.common.security.Permissions.ROLLBACK_EXECUTE;
import static com.sf.release.common.security.Permissions.TASK_CREATE;
import static com.sf.release.common.security.Permissions.WINDOW_MANAGE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The duty matrix data layer (slice ③): the {@code subsystem_role} table, its mapper and the
 * nine-role {@link SubsystemRole} mapping.
 *
 * <p>A matrix row is one user holding one role on one subsystem. The unique key
 * {@code (subsystem_id, user_id, role)} is the only structural limit here — "one PRIMARY_OPS per
 * subsystem" and "every role is staffed" are service-layer rules, deliberately not table
 * constraints. Every test seeds its own rows: the schema is cleaned when the Spring context is
 * created, not between methods.
 */
@SpringBootTest
@ActiveProfiles("test")
class SubsystemRoleMapperTest {

    @Autowired SubsystemRoleMapper roles;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void cleanFixtures() {
        jdbc.update("DELETE FROM subsystem_role");
        jdbc.update("DELETE FROM subsystem");
    }

    // ------------------------------------------------------------------ mapper

    @Test
    void insert_then_select_by_subsystem_round_trips_the_rows() {
        long alpha = givenSubsystem("M-ALPHA");
        long beta = givenSubsystem("M-BETA");

        assertThat(roles.insert(SubsystemRolePO.of(alpha, "u-pm", SubsystemRole.PM))).isOne();
        assertThat(roles.insert(SubsystemRolePO.of(alpha, "u-dev", SubsystemRole.DEV))).isOne();
        assertThat(roles.insert(SubsystemRolePO.of(beta, "u-pm", SubsystemRole.PM))).isOne();

        List<SubsystemRolePO> rows = roles.selectBySubsystem(alpha);

        assertThat(rows).extracting(SubsystemRolePO::getUserId)
            .as("only the rows of the requested subsystem, in spec role order")
            .containsExactly("u-pm", "u-dev");
        assertThat(rows).extracting(SubsystemRolePO::getRole)
            .as("ORDER BY FIELD(role, ...) puts PM before DEV")
            .containsExactly("PM", "DEV");
        assertThat(rows).extracting(SubsystemRolePO::getSubsystemId)
            .containsOnly(alpha);
        assertThat(rows.get(0).getId()).isNotNull();
        assertThat(rows.get(0).getCreatedAt()).isNotNull();
    }

    @Test
    void select_by_subsystem_orders_by_the_nine_role_spec_then_user() {
        long alpha = givenSubsystem("M-ALPHA");

        roles.insert(SubsystemRolePO.of(alpha, "u-z", SubsystemRole.TEST));
        roles.insert(SubsystemRolePO.of(alpha, "u-b", SubsystemRole.DEV));
        roles.insert(SubsystemRolePO.of(alpha, "u-a", SubsystemRole.DEV));
        roles.insert(SubsystemRolePO.of(alpha, "u-c", SubsystemRole.OPS_MASTER));
        roles.insert(SubsystemRolePO.of(alpha, "u-p", SubsystemRole.PM));

        assertThat(roles.selectBySubsystem(alpha))
            .extracting(SubsystemRolePO::getRole, SubsystemRolePO::getUserId)
            .containsExactly(
                org.assertj.core.groups.Tuple.tuple("PM", "u-p"),
                org.assertj.core.groups.Tuple.tuple("DEV", "u-a"),
                org.assertj.core.groups.Tuple.tuple("DEV", "u-b"),
                org.assertj.core.groups.Tuple.tuple("TEST", "u-z"),
                org.assertj.core.groups.Tuple.tuple("OPS_MASTER", "u-c"));
    }

    @Test
    void select_by_user_returns_every_system_the_user_serves_on() {
        long alpha = givenSubsystem("M-ALPHA");
        long beta = givenSubsystem("M-BETA");

        roles.insert(SubsystemRolePO.of(alpha, "u-shared", SubsystemRole.DEV_LEAD));
        roles.insert(SubsystemRolePO.of(beta, "u-shared", SubsystemRole.OPS_MASTER));
        roles.insert(SubsystemRolePO.of(alpha, "u-other", SubsystemRole.TEST));

        List<SubsystemRolePO> rows = roles.selectByUser("u-shared");

        assertThat(rows).extracting(SubsystemRolePO::getSubsystemId)
            .containsExactly(alpha, beta);
        assertThat(rows).extracting(SubsystemRolePO::getRole)
            .containsExactly("DEV_LEAD", "OPS_MASTER");
        assertThat(roles.selectByUser("u-nobody")).isEmpty();
    }

    @Test
    void an_unknown_subsystem_has_an_empty_matrix() {
        assertThat(roles.selectBySubsystem(424242L)).isEmpty();
    }

    @Test
    void the_same_user_may_hold_several_roles_on_one_subsystem() {
        long alpha = givenSubsystem("M-ALPHA");

        roles.insert(SubsystemRolePO.of(alpha, "u-both", SubsystemRole.DEV));
        roles.insert(SubsystemRolePO.of(alpha, "u-both", SubsystemRole.TEST));

        assertThat(roles.selectByUser("u-both")).hasSize(2);
    }

    @Test
    void a_duplicate_row_is_rejected_by_the_unique_key() {
        long alpha = givenSubsystem("M-ALPHA");

        roles.insert(SubsystemRolePO.of(alpha, "u-pm", SubsystemRole.PM));

        assertThatThrownBy(() -> roles.insert(SubsystemRolePO.of(alpha, "u-pm", SubsystemRole.PM)))
            .as("UNIQUE (subsystem_id, user_id, role) makes a second identical row impossible;"
                + " the service layer turns this into a 40000/40002 answer")
            .isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void the_same_role_on_another_subsystem_is_not_a_duplicate() {
        long alpha = givenSubsystem("M-ALPHA");
        long beta = givenSubsystem("M-BETA");

        roles.insert(SubsystemRolePO.of(alpha, "u-pm", SubsystemRole.PM));
        roles.insert(SubsystemRolePO.of(beta, "u-pm", SubsystemRole.PM));

        assertThat(roles.selectByUser("u-pm")).hasSize(2);
    }

    @Test
    void delete_removes_only_the_selected_row() {
        long alpha = givenSubsystem("M-ALPHA");
        SubsystemRolePO pm = SubsystemRolePO.of(alpha, "u-pm", SubsystemRole.PM);
        roles.insert(pm);
        roles.insert(SubsystemRolePO.of(alpha, "u-dev", SubsystemRole.DEV));

        assertThat(roles.deleteById(pm.getId())).isOne();

        assertThat(roles.selectBySubsystem(alpha)).extracting(SubsystemRolePO::getUserId)
            .containsExactly("u-dev");
    }

    // ------------------------------------------------------------------ enum

    @Test
    void the_nine_roles_carry_the_documented_labels_and_permissions() {
        assertThat(SubsystemRole.values()).hasSize(9);

        assertThat(SubsystemRole.PM.label()).isEqualTo("项管");
        assertThat(SubsystemRole.PRODUCT.label()).isEqualTo("产品");
        assertThat(SubsystemRole.DEV_LEAD.label()).isEqualTo("研发负责人");
        assertThat(SubsystemRole.DEV.label()).isEqualTo("研发");
        assertThat(SubsystemRole.TEST.label()).isEqualTo("测试");
        assertThat(SubsystemRole.OPS_LEAD.label()).isEqualTo("运维部门经理");
        assertThat(SubsystemRole.OPS_MASTER.label()).isEqualTo("运维组长");
        assertThat(SubsystemRole.PRIMARY_OPS.label()).isEqualTo("主运维");
        assertThat(SubsystemRole.BACKUP_OPS.label()).isEqualTo("备运维");

        assertThat(SubsystemRole.PM.perms()).isEmpty();
        assertThat(SubsystemRole.PRODUCT.perms()).isEmpty();
        assertThat(SubsystemRole.DEV.perms()).isEmpty();

        assertThat(SubsystemRole.DEV_LEAD.perms()).containsExactlyInAnyOrder(
            TASK_CREATE, ITEM_CREATE, RELEASE_PUBLISH, RELEASE_DAILY, CONTROL_SUBMIT_PROD);
        assertThat(SubsystemRole.TEST.perms())
            .containsExactlyInAnyOrder(GATE_TEST_PASS, GATE_TEST_REVOKE);

        Set<String> ops = Set.of(CONTROL_EXECUTE_PROD, ROLLBACK_CREATE, ROLLBACK_EXECUTE);
        // OPS_LEAD (运维部门经理) owns the production control domain: execution, rollback and the
        // freeze/waiver/force-release decisions; OPS_MASTER (运维组长) executes but does not decide.
        assertThat(SubsystemRole.OPS_LEAD.perms()).containsExactlyInAnyOrder(
            CONTROL_EXECUTE_PROD, ROLLBACK_CREATE, ROLLBACK_EXECUTE,
            CONTROL_FREEZE, CONTROL_UNFREEZE, GATE_WAIVE, LOCK_FORCE_RELEASE);
        assertThat(SubsystemRole.PRIMARY_OPS.perms()).containsExactlyInAnyOrderElementsOf(ops);
        assertThat(SubsystemRole.BACKUP_OPS.perms()).containsExactlyInAnyOrderElementsOf(ops);
        assertThat(SubsystemRole.OPS_MASTER.perms()).containsExactlyInAnyOrder(
            CONTROL_EXECUTE_PROD, ROLLBACK_CREATE, ROLLBACK_EXECUTE, DICT_MANAGE, WINDOW_MANAGE);
        assertThat(SubsystemRole.OPS_MASTER.perms())
            .as("运维组长 never declares a freeze or approves a waiver")
            .doesNotContain(CONTROL_FREEZE, CONTROL_UNFREEZE, GATE_WAIVE, LOCK_FORCE_RELEASE);
    }

    @Test
    void parse_and_labelOf_resolve_a_persisted_role_name() {
        assertThat(SubsystemRole.parse("TEST").perms())
            .containsExactlyInAnyOrder(GATE_TEST_PASS, GATE_TEST_REVOKE);
        assertThat(SubsystemRole.parse("OPS_MASTER").perms()).contains(DICT_MANAGE, WINDOW_MANAGE);
        assertThat(SubsystemRole.labelOf("DEV_LEAD")).isEqualTo("研发负责人");
        assertThat(SubsystemRole.labelOf(" pm ")).as("names are trimmed and case-insensitive")
            .isEqualTo("项管");
    }

    @Test
    void parse_and_labelOf_raise_40000_for_an_unknown_or_blank_role() {
        assertThatThrownBy(() -> SubsystemRole.parse("NOT_A_ROLE"))
            .isInstanceOfSatisfying(BizException.class,
                ex -> assertThat(ex.getError()).isEqualTo(BizError.PARAM_INVALID));
        assertThatThrownBy(() -> SubsystemRole.parse(null))
            .isInstanceOf(BizException.class);
        assertThatThrownBy(() -> SubsystemRole.parse("  "))
            .isInstanceOf(BizException.class);
        assertThatThrownBy(() -> SubsystemRole.labelOf("  "))
            .isInstanceOf(BizException.class);
    }

    // ------------------------------------------------------------------ fixtures

    private long givenSubsystem(String name) {
        jdbc.update("INSERT INTO subsystem (name, owner_id, status, created_at, updated_at)"
            + " VALUES (?, 'm-owner', 'ACTIVE', NOW(3), NOW(3))", name);
        Long id = jdbc.queryForObject("SELECT id FROM subsystem WHERE name = ?", Long.class, name);
        return id == null ? 0L : id;
    }
}

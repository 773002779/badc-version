package com.sf.release.infra.repo.po;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.sf.release.domain.matrix.SubsystemRole;

import java.time.Instant;

/**
 * Persistence object for {@code subsystem_role} (V37): one user holding one role on one
 * subsystem. Column names are derived from the camel-case fields (map-underscore-to-camel-case
 * is enabled globally); {@code role} stores the {@link SubsystemRole} name.
 */
@TableName("subsystem_role")
public class SubsystemRolePO {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    private Long subsystemId;
    private String userId;
    private String role;
    private Instant createdAt;

    /** A new assignment row; {@code created_at} is stamped at insert time. */
    public static SubsystemRolePO of(long subsystemId, String userId, SubsystemRole role) {
        SubsystemRolePO po = new SubsystemRolePO();
        po.subsystemId = subsystemId;
        po.userId = userId;
        po.role = role.name();
        po.createdAt = Instant.now();
        return po;
    }

    /** The role as the domain enum; an unknown persisted word is a 40000 (fail closed). */
    public SubsystemRole roleEnum() {
        return SubsystemRole.parse(role);
    }

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getSubsystemId() {
        return subsystemId;
    }

    public void setSubsystemId(Long subsystemId) {
        this.subsystemId = subsystemId;
    }

    public String getUserId() {
        return userId;
    }

    public void setUserId(String userId) {
        this.userId = userId;
    }

    public String getRole() {
        return role;
    }

    public void setRole(String role) {
        this.role = role;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }
}

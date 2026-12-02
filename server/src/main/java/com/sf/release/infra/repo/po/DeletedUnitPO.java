package com.sf.release.infra.repo.po;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.Instant;

/**
 * Persistence object for {@code deleted_unit} (V41): the tombstone of a hard-deleted deployment
 * unit.
 *
 * <p>The tombstone id is the deleted unit's own id ({@link IdType#INPUT}): unit ids are never
 * reused, so the historical {@code release_item.unit_id}/{@code pipeline_instance.unit_id}
 * references keep resolving a name and a subsystem through a plain primary-key join, and no
 * surrogate key is needed. The table has no auto-increment column.
 *
 * <p>{@code deleted_by} is the authenticated caller of the delete use case; a unit is only
 * deleted through an authorised duty-matrix role, so the column is {@code NOT NULL}.
 */
@TableName("deleted_unit")
public class DeletedUnitPO {

    @TableId(value = "id", type = IdType.INPUT)
    private Long id;

    private Long subsystemId;
    private String name;
    private String type;
    private String deletedBy;
    private Instant deletedAt;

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

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    /** {@code UNIT} / {@code LIB}, stored as the enum name like {@code deploy_unit.type}. */
    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    public String getDeletedBy() {
        return deletedBy;
    }

    public void setDeletedBy(String deletedBy) {
        this.deletedBy = deletedBy;
    }

    public Instant getDeletedAt() {
        return deletedAt;
    }

    public void setDeletedAt(Instant deletedAt) {
        this.deletedAt = deletedAt;
    }
}

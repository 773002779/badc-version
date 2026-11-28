package com.sf.release.infra.repo.po;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.sf.release.domain.dict.AppDict;

import java.time.Instant;

/**
 * Persistence object for {@code app_dict} (V35). Column names are derived from the camel-case
 * fields (map-underscore-to-camel-case is enabled globally); {@code enabled} maps the
 * {@code TINYINT(1)} "hidden from pickers" flag.
 */
@TableName("app_dict")
public class DictPO {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    private String dictType;
    private String code;
    private String label;
    private Integer sort;
    private Boolean enabled;
    private Instant createdAt;
    private Instant updatedAt;

    /**
     * The persistence shape of one dictionary entry. A domain {@code id} of {@code 0} means
     * "not stored yet", so it is left {@code null} and the database generates the key.
     */
    public static DictPO of(AppDict dict) {
        DictPO po = new DictPO();
        if (dict.id() != 0) {
            po.id = dict.id();
        }
        po.dictType = dict.dictType();
        po.code = dict.code();
        po.label = dict.label();
        po.sort = dict.sort();
        po.enabled = dict.enabled();
        po.createdAt = dict.createdAt();
        po.updatedAt = dict.updatedAt();
        return po;
    }

    public AppDict toDomain() {
        return new AppDict(id == null ? 0L : id, dictType, code, label,
            sort == null ? 0 : sort, enabled == null || enabled, createdAt, updatedAt);
    }

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getDictType() {
        return dictType;
    }

    public void setDictType(String dictType) {
        this.dictType = dictType;
    }

    public String getCode() {
        return code;
    }

    public void setCode(String code) {
        this.code = code;
    }

    public String getLabel() {
        return label;
    }

    public void setLabel(String label) {
        this.label = label;
    }

    public Integer getSort() {
        return sort;
    }

    public void setSort(Integer sort) {
        this.sort = sort;
    }

    public Boolean getEnabled() {
        return enabled;
    }

    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }
}

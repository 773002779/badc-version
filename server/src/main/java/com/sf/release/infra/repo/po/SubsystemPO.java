package com.sf.release.infra.repo.po;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.sf.release.domain.resource.Subsystem;
import com.sf.release.domain.resource.SubsystemStatus;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Persistence object for {@code subsystem}. Column names are derived from the camel-case
 * fields (map-underscore-to-camel-case is enabled globally); {@code status} is stored as
 * the uppercase enum name. {@code deploy_envs} is the CSV of the selected DEPLOY_ENV
 * dictionary codes ({@code null} when the list is empty), {@code business_line} one
 * BUSINESS_LINE code, and {@code level} the closed {@code L1/L2/L3} vocabulary.
 */
@TableName("subsystem")
public class SubsystemPO {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    private String name;
    private String ownerId;
    private String agentId;
    private String status;
    private String description;
    private String gitUrl;
    private String codingProject;
    private String deployEnvs;
    private String businessLine;
    private String level;
    private Instant createdAt;
    private Instant updatedAt;

    public static SubsystemPO of(Subsystem subsystem) {
        SubsystemPO po = new SubsystemPO();
        po.id = subsystem.id();
        po.name = subsystem.name();
        po.ownerId = subsystem.ownerId();
        po.agentId = subsystem.agentId();
        po.status = subsystem.status().name();
        po.description = subsystem.description();
        po.gitUrl = subsystem.gitUrl();
        po.codingProject = subsystem.codingProject();
        po.deployEnvs = joinCsv(subsystem.deployEnvs());
        po.businessLine = subsystem.businessLine();
        po.level = subsystem.level();
        po.createdAt = subsystem.createdAt();
        po.updatedAt = subsystem.updatedAt();
        return po;
    }

    public Subsystem toDomain() {
        return new Subsystem(id, name, ownerId, agentId, status(), description, gitUrl,
            codingProject, splitCsv(deployEnvs), businessLine, level, createdAt, updatedAt);
    }

    /** The CSV column never stores an empty string: an empty list becomes {@code null}. */
    private static String joinCsv(List<String> codes) {
        return codes == null || codes.isEmpty() ? null : String.join(",", codes);
    }

    private static List<String> splitCsv(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        List<String> codes = new ArrayList<>();
        for (String code : csv.split(",")) {
            String trimmed = code.trim();
            if (!trimmed.isEmpty()) {
                codes.add(trimmed);
            }
        }
        return List.copyOf(codes);
    }

    private SubsystemStatus status() {
        return status == null || status.isBlank()
            ? SubsystemStatus.ACTIVE
            : SubsystemStatus.valueOf(status);
    }

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getOwnerId() {
        return ownerId;
    }

    public void setOwnerId(String ownerId) {
        this.ownerId = ownerId;
    }

    public String getAgentId() {
        return agentId;
    }

    public void setAgentId(String agentId) {
        this.agentId = agentId;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public String getGitUrl() {
        return gitUrl;
    }

    public void setGitUrl(String gitUrl) {
        this.gitUrl = gitUrl;
    }

    public String getCodingProject() {
        return codingProject;
    }

    public void setCodingProject(String codingProject) {
        this.codingProject = codingProject;
    }

    /** CSV of the selected DEPLOY_ENV dictionary codes; {@code null} when none is selected. */
    public String getDeployEnvs() {
        return deployEnvs;
    }

    public void setDeployEnvs(String deployEnvs) {
        this.deployEnvs = deployEnvs;
    }

    /** One BUSINESS_LINE dictionary code, or {@code null} when unset. */
    public String getBusinessLine() {
        return businessLine;
    }

    public void setBusinessLine(String businessLine) {
        this.businessLine = businessLine;
    }

    /** The closed {@code L1/L2/L3} vocabulary; never {@code null} (the column defaults to L3). */
    public String getLevel() {
        return level;
    }

    public void setLevel(String level) {
        this.level = level;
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
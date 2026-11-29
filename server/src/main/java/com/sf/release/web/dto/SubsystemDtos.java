package com.sf.release.web.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * Request bodies of {@code /subsystems}. Responses reuse
 * {@link com.sf.release.application.SubsystemAppService.SubsystemView} so the web layer
 * never depends on domain entities. The three attribute fields (slice 4-2) are validated
 * against the dictionary whitelist / the L1-L3 vocabulary in the application service, so
 * the DTO layer only guards the sizes.
 */
public final class SubsystemDtos {

    private SubsystemDtos() {
    }

    /** Create form: name and owner are required, the rest is optional detail. */
    public record CreateSubsystemRequest(
        @NotBlank(message = "名称不能为空")
        @Size(max = 128, message = "名称长度不能超过 128")
        String name,

        @NotBlank(message = "负责人不能为空")
        @Size(max = 32, message = "负责人长度不能超过 32")
        String ownerId,

        @Size(max = 32, message = "工具授权代理长度不能超过 32")
        String agentId,

        @Size(max = 512, message = "描述长度不能超过 512")
        String description,

        @Size(max = 512, message = "Git 仓库地址长度不能超过 512")
        String gitUrl,

        @Size(max = 128, message = "CODING 项目长度不能超过 128")
        String codingProject,

        @Size(max = 16, message = "部署环境编码列表长度不能超过 16")
        List<String> deployEnvs,

        @Size(max = 64, message = "业务线长度不能超过 64")
        String businessLine,

        @Size(max = 8, message = "系统等级长度不能超过 8")
        String level,

        @Size(max = 16, message = "初始角色数量不能超过 16")
        List<InitialRoleRequest> initialRoles) {
    }

    /** One optional initial duty-matrix assignment of the create form. */
    public record InitialRoleRequest(
        @Size(max = 32, message = "初始角色长度不能超过 32")
        String role,

        @Size(max = 32, message = "初始角色成员长度不能超过 32")
        String userId) {
    }

    /** Edit form: the same fields plus the lifecycle status. The level has its own endpoint. */
    public record UpdateSubsystemRequest(
        @NotBlank(message = "名称不能为空")
        @Size(max = 128, message = "名称长度不能超过 128")
        String name,

        @NotBlank(message = "负责人不能为空")
        @Size(max = 32, message = "负责人长度不能超过 32")
        String ownerId,

        @Size(max = 32, message = "工具授权代理长度不能超过 32")
        String agentId,

        @Size(max = 16, message = "状态长度不能超过 16")
        String status,

        @Size(max = 512, message = "描述长度不能超过 512")
        String description,

        @Size(max = 512, message = "Git 仓库地址长度不能超过 512")
        String gitUrl,

        @Size(max = 128, message = "CODING 项目长度不能超过 128")
        String codingProject,

        @Size(max = 16, message = "部署环境编码列表长度不能超过 16")
        List<String> deployEnvs,

        @Size(max = 64, message = "业务线长度不能超过 64")
        String businessLine) {
    }

    /** Level form ({@code PUT /subsystems/{id}/level}): the closed L1/L2/L3 vocabulary. */
    public record UpdateLevelRequest(
        @NotBlank(message = "系统等级不能为空")
        @Size(max = 8, message = "系统等级长度不能超过 8")
        String level) {
    }
}
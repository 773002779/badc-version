package com.sf.release.web.controller;

import com.sf.release.application.SubsystemAppService;
import com.sf.release.application.SubsystemAppService.CreateCmd;
import com.sf.release.application.SubsystemAppService.InitialRole;
import com.sf.release.application.SubsystemAppService.PageQuery;
import com.sf.release.application.SubsystemAppService.PageResult;
import com.sf.release.application.SubsystemAppService.SubsystemView;
import com.sf.release.application.SubsystemAppService.UpdateCmd;
import com.sf.release.application.SubsystemAuthority;
import com.sf.release.application.SubsystemAuthority.CapabilitiesView;
import com.sf.release.application.SubsystemLifecycleService;
import com.sf.release.common.ApiResponse;
import com.sf.release.common.security.Permissions;
import com.sf.release.common.security.RequirePerm;
import com.sf.release.web.dto.SubsystemDtos.CreateSubsystemRequest;
import com.sf.release.web.dto.SubsystemDtos.InitialRoleRequest;
import com.sf.release.web.dto.SubsystemDtos.UpdateLevelRequest;
import com.sf.release.web.dto.SubsystemDtos.UpdateSubsystemRequest;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 系统管理 endpoints. Every handler is authenticated by {@code PermissionInterceptor};
 * creation requires {@code system:create} (V40: OPS / OPS_LEAD) because the creator becomes the
 * new system's {@code PRIMARY_OPS}, while editing base info is guarded by the per-subsystem
 * matrix ({@link SubsystemAuthority#assertCanEditBaseInfo}) instead of a platform permission.
 * Changing the level has its own endpoint and its own guard
 * ({@link SubsystemAuthority#assertCanEditLevel}). Read endpoints are open to any authenticated
 * employee. The workspace's {@code /subsystems/{id}/capabilities} endpoint is open to every
 * authenticated caller as well: an unrelated employee simply sees an all-read, all-false answer.
 */
@RestController
@RequestMapping("/subsystems")
public class SubsystemController {

    private final SubsystemAppService subsystemAppService;
    private final SubsystemAuthority authority;
    private final SubsystemLifecycleService lifecycle;

    public SubsystemController(SubsystemAppService subsystemAppService,
                               SubsystemAuthority authority,
                               SubsystemLifecycleService lifecycle) {
        this.subsystemAppService = subsystemAppService;
        this.authority = authority;
        this.lifecycle = lifecycle;
    }

    @GetMapping
    public ApiResponse<PageResult<SubsystemView>> page(
            @RequestParam(defaultValue = "1") int pageNo,
            @RequestParam(defaultValue = "10") int pageSize,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String env,
            @RequestParam(required = false) String businessLine,
            @RequestParam(required = false) String level,
            @RequestParam(required = false) String status) {
        return ApiResponse.ok(subsystemAppService.page(
            new PageQuery(pageNo, pageSize, keyword, env, businessLine, level, status)));
    }

    @GetMapping("/{id}")
    public ApiResponse<SubsystemView> get(@PathVariable long id) {
        return ApiResponse.ok(subsystemAppService.get(id));
    }

    @GetMapping("/{id}/capabilities")
    public ApiResponse<CapabilitiesView> capabilities(@PathVariable long id) {
        return ApiResponse.ok(authority.capabilities(id));
    }

    @RequirePerm(Permissions.SYSTEM_CREATE)
    @PostMapping
    public ApiResponse<Long> create(@Valid @RequestBody CreateSubsystemRequest request) {
        return ApiResponse.ok(subsystemAppService.create(new CreateCmd(
            request.name(),
            request.ownerId(),
            request.agentId(),
            request.description(),
            request.gitUrl(),
            request.codingProject(),
            request.deployEnvs(),
            request.businessLine(),
            request.level(),
            initialRoles(request.initialRoles()))));
    }

    private static List<InitialRole> initialRoles(List<InitialRoleRequest> requests) {
        return requests == null ? null
            : requests.stream()
                // A null element is mapped through so the application layer rejects it with the
                // shared 40000 职责行不能为空 instead of an NPE turning into a 50000.
                .map(r -> r == null ? null : new InitialRole(r.role(), r.userId()))
                .toList();
    }

    @PutMapping("/{id}")
    public ApiResponse<Void> update(@PathVariable long id,
                                    @Valid @RequestBody UpdateSubsystemRequest request) {
        authority.assertCanEditBaseInfo(id);
        subsystemAppService.update(id, new UpdateCmd(
            request.name(),
            request.ownerId(),
            request.agentId(),
            request.description(),
            request.gitUrl(),
            request.codingProject(),
            request.deployEnvs(),
            request.businessLine()));
        return ApiResponse.ok(null);
    }

    @PutMapping("/{id}/level")
    public ApiResponse<Void> updateLevel(@PathVariable long id,
                                         @Valid @RequestBody UpdateLevelRequest request) {
        authority.assertCanEditLevel(id);
        subsystemAppService.updateLevel(id, request.level());
        return ApiResponse.ok(null);
    }

    /**
     * Takes a {@code DRAFT} system online. The authority is the system's {@code PRIMARY_OPS}, not a
     * platform permission, so the service applies the state gate first (40001) and the role second
     * (40009); the caller must be authenticated, which the interceptor guarantees.
     */
    @PostMapping("/{id}/online")
    public ApiResponse<Void> online(@PathVariable long id) {
        lifecycle.online(id);
        return ApiResponse.ok(null);
    }

    /** Takes an {@code ONLINE} system offline (terminal); guarded by {@code OPS_MASTER} and 40002. */
    @PostMapping("/{id}/offline")
    public ApiResponse<Void> offline(@PathVariable long id) {
        lifecycle.offline(id);
        return ApiResponse.ok(null);
    }
}
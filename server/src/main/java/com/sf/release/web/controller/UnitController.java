package com.sf.release.web.controller;

import com.sf.release.application.CodingJobQueryService;
import com.sf.release.application.UnitAppService;
import com.sf.release.application.UnitAppService.BindingCmd;
import com.sf.release.application.UnitAppService.CreateCmd;
import com.sf.release.application.UnitAppService.EnvDeCmd;
import com.sf.release.application.UnitAppService.EnvDeView;
import com.sf.release.application.UnitAppService.PageQuery;
import com.sf.release.application.UnitAppService.PageResult;
import com.sf.release.application.UnitAppService.UnitView;
import com.sf.release.application.UnitAppService.UpdateCmd;
import com.sf.release.application.UnitReleaseSummaryService;
import com.sf.release.application.WindowService;
import com.sf.release.common.ApiResponse;
import com.sf.release.common.BizError;
import com.sf.release.common.BizException;
import com.sf.release.common.security.DataScope;
import com.sf.release.web.dto.UnitDtos.AddEnvDeRequest;
import com.sf.release.web.dto.UnitDtos.BindCodingTasksRequest;
import com.sf.release.web.dto.UnitDtos.BindingRequest;
import com.sf.release.web.dto.UnitDtos.CreateUnitRequest;
import com.sf.release.web.dto.UnitDtos.UnitReleaseSummaryResponse;
import com.sf.release.web.dto.UnitDtos.UnitWindowRequest;
import com.sf.release.web.dto.UnitDtos.UnitWindowRuleRequest;
import com.sf.release.web.dto.UnitDtos.UpdateUnitRequest;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalTime;
import java.util.List;
import java.util.Map;

/**
 * 部署单元管理 endpoints. Every handler is authenticated by {@code PermissionInterceptor}.
 * Mutations (unit config, CODING task bindings, DE config) are authorised inside
 * {@code UnitAppService} by the system's duty matrix: its four operations roles may write, and an
 * {@code OFFLINE} system is read-only (both 40009). There is no platform {@code setting:manage}
 * gate here.
 *
 * <p>{@link DataScope} marks the handlers that touch unit-scoped data. Phase 1 enforces
 * the scope explicitly: {@code UnitAppService.page} filters with
 * {@code id IN (scopeUnitIds)} and the unit-scoped methods call
 * {@code ScopeGuard.assertUnitInScope}.
 */
@RestController
@RequestMapping("/units")
public class UnitController {

    private final UnitAppService unitAppService;
    private final CodingJobQueryService codingJobQueryService;
    private final UnitReleaseSummaryService releaseSummaryService;

    public UnitController(UnitAppService unitAppService,
                          CodingJobQueryService codingJobQueryService,
                          UnitReleaseSummaryService releaseSummaryService) {
        this.unitAppService = unitAppService;
        this.codingJobQueryService = codingJobQueryService;
        this.releaseSummaryService = releaseSummaryService;
    }

    @DataScope
    @GetMapping
    public ApiResponse<PageResult<UnitView>> page(
            @RequestParam(defaultValue = "1") int pageNo,
            @RequestParam(defaultValue = "10") int pageSize,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) Long subsystemId,
            @RequestParam(required = false) String type,
            @RequestParam(required = false) String module,
            @RequestParam(required = false) String tag) {
        return ApiResponse.ok(unitAppService.page(
            new PageQuery(pageNo, pageSize, keyword, subsystemId, type, module, tag)));
    }

    @DataScope
    @GetMapping("/{id}")
    public ApiResponse<UnitView> get(@PathVariable long id) {
        return ApiResponse.ok(unitAppService.get(id));
    }

    @PostMapping
    public ApiResponse<Long> create(@Valid @RequestBody CreateUnitRequest request) {
        return ApiResponse.ok(unitAppService.create(new CreateCmd(
            request.subsystemId(),
            request.name(),
            request.type(),
            request.du(),
            request.ownerId(),
            request.frameworkTemplate(),
            request.branchMode(),
            request.description(),
            request.modulePath(),
            request.deployType(),
            request.imageType(),
            request.imageName(),
            request.module(),
            request.tag(),
            request.artifactGroupId(),
            request.artifactArtifactId(),
            unitWindow(request.window()))));
    }

    @DataScope
    @PutMapping("/{id}")
    public ApiResponse<Void> update(@PathVariable long id,
                                    @Valid @RequestBody UpdateUnitRequest request) {
        unitAppService.update(id, new UpdateCmd(
            request.name(),
            request.type(),
            request.du(),
            request.ownerId(),
            request.frameworkTemplate(),
            request.branchMode(),
            request.status(),
            request.description(),
            request.modulePath(),
            request.deployType(),
            request.imageType(),
            request.imageName(),
            request.module(),
            request.tag(),
            request.artifactGroupId(),
            request.artifactArtifactId(),
            request.level()));
        return ApiResponse.ok(null);
    }

    /**
     * Hard-deletes a deployment unit with no in-flight work. The cascade and guard order live in
     * {@link UnitAppService#delete(long)}; authorisation is the owning system's duty matrix, not a
     * platform permission.
     */
    @DataScope
    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(@PathVariable long id) {
        unitAppService.delete(id);
        return ApiResponse.ok(null);
    }

    @DataScope
    @PutMapping("/{id}/coding-tasks")
    public ApiResponse<Void> bindCodingTasks(@PathVariable long id,
                                             @Valid @RequestBody BindCodingTasksRequest request) {
        List<BindingCmd> bindings = request.bindings().stream()
            .map(UnitController::toCommand)
            .toList();
        unitAppService.bindCodingTasks(id, bindings);
        return ApiResponse.ok(null);
    }

    @DataScope
    @GetMapping("/{id}/coding-tasks")
    public ApiResponse<List<UnitAppService.CodingTaskView>> listCodingTasks(@PathVariable long id) {
        return ApiResponse.ok(unitAppService.listCodingTasks(id));
    }

    /**
     * Candidate CODING jobs for one binding kind, read from the system's CODING project. The
     * form uses this instead of asking the user to type a task id.
     */
    @DataScope
    @GetMapping("/{id}/coding-jobs")
    public ApiResponse<List<CodingJobQueryService.CodingJobView>> listCodingJobs(
            @PathVariable long id,
            @RequestParam String taskKind) {
        return ApiResponse.ok(codingJobQueryService.list(id, taskKind));
    }

    @DataScope
    @GetMapping("/{id}/env-des")
    public ApiResponse<List<EnvDeView>> listEnvDe(@PathVariable long id) {
        return ApiResponse.ok(unitAppService.listEnvDe(id));
    }

    /**
     * PART-01 design §1/§2: the unit list's three summary columns (最近发布版本 / 时间 / 占用锁)
     * in one read. Read-only and unit-scoped; the page calls it per row of the current page
     * (best-effort), no batch endpoint.
     */
    @DataScope
    @GetMapping("/{id}/release-summary")
    public ApiResponse<UnitReleaseSummaryResponse> releaseSummary(@PathVariable long id) {
        return ApiResponse.ok(com.sf.release.web.dto.UnitDtos.ofReleaseSummary(
            releaseSummaryService.summary(id)));
    }

    @DataScope
    @PostMapping("/{id}/env-des")
    public ApiResponse<Long> addEnvDe(@PathVariable long id,
                                      @Valid @RequestBody AddEnvDeRequest request) {
        return ApiResponse.ok(unitAppService.addEnvDe(id, new EnvDeCmd(
            request.envKind(),
            request.envTag(),
            request.deName(),
            request.resourceName(),
            request.codingDeployTarget(),
            request.deployBatchNo() == null ? 0 : request.deployBatchNo())));
    }

    /** Maps the optional create-form window; an absent block means "no UNIT override". */
    private static UnitAppService.UnitWindow unitWindow(UnitWindowRequest request) {
        if (request == null) {
            return null;
        }
        return new UnitAppService.UnitWindow(
            request.enabled(), request.timezone(), windowRules(request.rules()));
    }

    private static List<WindowService.RuleInput> windowRules(
            List<UnitWindowRuleRequest> rules) {
        if (rules == null) {
            return List.of();
        }
        return rules.stream()
            .map(rule -> rule == null ? null
                : new WindowService.RuleInput(
                    rule.dayOfWeek() == null ? 0 : rule.dayOfWeek(),
                    parseWindowTime(rule.start(), "start"),
                    parseWindowTime(rule.end(), "end")))
            .toList();
    }

    /**
     * Parses the create form's {@code HH:mm} strings into the service's {@link LocalTime}. A bad
     * value is a 40000 with the offending field, not a generic 500.
     */
    private static LocalTime parseWindowTime(String raw, String field) {
        try {
            return LocalTime.parse(raw);
        } catch (RuntimeException ex) {
            throw new BizException(BizError.PARAM_INVALID, "时间格式不合法：" + raw,
                Map.of(field, raw == null ? "" : raw));
        }
    }

    private static BindingCmd toCommand(BindingRequest request) {
        return new BindingCmd(request.taskKind(), request.taskId(), request.paramsJson());
    }
}
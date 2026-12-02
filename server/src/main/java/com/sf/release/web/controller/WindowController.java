package com.sf.release.web.controller;

import com.sf.release.application.WindowCheckView;
import com.sf.release.application.WindowService;
import com.sf.release.application.WindowView;
import com.sf.release.common.ApiResponse;
import com.sf.release.common.security.Permissions;
import com.sf.release.common.security.RequirePerm;
import com.sf.release.web.dto.WindowDtos.CheckWindowRequest;
import com.sf.release.web.dto.WindowDtos.ExceptionRequest;
import com.sf.release.web.dto.WindowDtos.RuleRequest;
import com.sf.release.web.dto.WindowDtos.SaveUnitWindowRequest;
import com.sf.release.web.dto.WindowDtos.SaveWindowRequest;
import com.sf.release.web.dto.WindowDtos.WindowCheckResponse;
import com.sf.release.web.dto.WindowDtos.WindowResponse;
import org.springframework.web.bind.annotation.DeleteMapping;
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
 * 发布窗口 endpoints (tech design 4.8), two-level since slice ①: a deployment unit's own override
 * falls back to its subsystem's window; there is no platform-wide window any more.
 *
 * <ul>
 *   <li>{@code GET  /api/v1/windows?subsystemId=} — the window configured on that subsystem;
 *       a subsystem without a window answers {@code configured:false} (never an error);</li>
 *   <li>{@code GET  /api/v1/windows/unit/{unitId}} — the effective window of a unit (its own
 *       override, else its subsystem's window marked {@code inherited}); a unit that does not
 *       exist is rejected with 40000 (fail-closed: answering "no window" would be indistinguishable
 *       from a deleted unit and could hide a broken id);</li>
 *   <li>{@code GET  /api/v1/windows/subsystem/{subsystemId}/units} — the effective window of
 *       every unit of a subsystem for the duty matrix (task 7); any logged-in user, no data scope:
 *       a matrix member must see the units of their system even when those units are outside their
 *       unit scope;</li>
 *   <li>{@code PUT  /api/v1/windows} — save the subsystem window ({@code window:manage});</li>
 *   <li>{@code PUT  /api/v1/windows/unit/{unitId}} — save the unit's UNIT override
 *       ({@code window:manage});</li>
 *   <li>{@code DELETE /api/v1/windows/unit/{unitId}} — remove the unit's UNIT override so the
 *       subsystem window applies again ({@code window:manage}); a unit without an override is
 *       40000, an out-of-scope unit 40009;</li>
 *   <li>{@code POST /api/v1/windows/check} — is a planned instant inside? Any logged-in user,
 *       because the submit dialog asks before it sends anything; {@code unitId} selects the
 *       two-level resolution (and a missing unit is 40000, fail-closed), {@code subsystemId} the
 *       subsystem window.</li>
 * </ul>
 *
 * <p>{@code inherited} is true only when a unit read/check fell back to its subsystem window; a
 * subsystem read can never be inherited, and a unit with its own override always reports
 * {@code inherited:false}. "Nothing configured" is reported as {@code configured:false} and
 * {@code inWindow:false} — never "always exempt".
 *
 * <p>A save also passes the write-side data scope in {@link WindowService}: holding
 * {@code window:manage} is not enough when the target unit (or every unit of the target subsystem)
 * is outside the caller's scope — that is 40009. Reads and {@code check} never test the scope.
 *
 * <p>The controller only maps web DTOs to application commands; every rule (overlaps, start ==
 * end, subsystem/unit existence) is enforced by {@link WindowService} so the same validation
 * applies to the admission flow that does not come through HTTP.
 */
@RestController
@RequestMapping("/api/v1/windows")
public class WindowController {

    private final WindowService windowService;

    public WindowController(WindowService windowService) {
        this.windowService = windowService;
    }

    @GetMapping
    public ApiResponse<WindowResponse> get(
            @RequestParam(name = "subsystemId", required = false) Long subsystemId) {
        WindowView view = windowService.effectiveWindow(
            subsystemId == null ? 0L : subsystemId);
        return ApiResponse.ok(view == null ? WindowResponse.absent()
            : WindowResponse.of(view, List.of()));
    }

    @GetMapping("/unit/{unitId}")
    public ApiResponse<WindowResponse> getUnit(@PathVariable("unitId") long unitId) {
        WindowView view = windowService.effectiveWindowForUnit(unitId);
        return ApiResponse.ok(view == null ? WindowResponse.absent()
            : WindowResponse.of(view, List.of()));
    }

    /**
     * The duty matrix's unit window list (task 7). Deliberately not {@code @DataScope}: the panel
     * lists every unit of the system, including units outside the caller's unit scope, and the
     * response is a read of window configuration only.
     */
    @GetMapping("/subsystem/{subsystemId}/units")
    public ApiResponse<List<WindowService.UnitWindowView>> listUnitWindows(
            @PathVariable("subsystemId") long subsystemId) {
        return ApiResponse.ok(windowService.listUnitWindows(subsystemId));
    }

    @RequirePerm(Permissions.WINDOW_MANAGE)
    @PutMapping
    public ApiResponse<WindowResponse> save(
            @RequestBody(required = false) SaveWindowRequest request) {
        WindowService.SaveResult result = windowService.save(toCommand(request));
        return ApiResponse.ok(WindowResponse.of(result.window(), result.warnings()));
    }

    @RequirePerm(Permissions.WINDOW_MANAGE)
    @PutMapping("/unit/{unitId}")
    public ApiResponse<WindowResponse> saveUnit(
            @PathVariable("unitId") long unitId,
            @RequestBody(required = false) SaveUnitWindowRequest request) {
        WindowService.SaveResult result = windowService.save(toCommand(unitId, request));
        return ApiResponse.ok(WindowResponse.of(result.window(), result.warnings()));
    }

    @RequirePerm(Permissions.WINDOW_MANAGE)
    @DeleteMapping("/unit/{unitId}")
    public ApiResponse<Void> clearUnitOverride(@PathVariable("unitId") long unitId) {
        windowService.clearUnitOverride(unitId);
        return ApiResponse.ok(null);
    }

    @PostMapping("/check")
    public ApiResponse<WindowCheckResponse> check(
            @RequestBody(required = false) CheckWindowRequest request) {
        CheckWindowRequest body = request == null ? new CheckWindowRequest(null, null, null)
            : request;
        WindowCheckView view = body.unitId() != null
            ? windowService.checkForUnit(body.unitId(), body.at())
            : windowService.check(body.subsystemId() == null ? 0L : body.subsystemId(),
                body.at());
        return ApiResponse.ok(WindowCheckResponse.of(view));
    }

    private static WindowService.SaveCommand toCommand(SaveWindowRequest request) {
        if (request == null) {
            return null;
        }
        return new WindowService.SaveCommand(
            request.scope(),
            request.scopeId(),
            request.enabled(),
            request.timezone(),
            rulesOf(request.rules() == null ? List.of() : request.rules()),
            exceptionsOf(request.exceptions() == null ? List.of() : request.exceptions()));
    }

    private static WindowService.SaveCommand toCommand(long unitId, SaveUnitWindowRequest request) {
        if (request == null) {
            return null;
        }
        return new WindowService.SaveCommand(
            "UNIT",
            unitId,
            request.enabled(),
            request.timezone(),
            rulesOf(request.rules() == null ? List.of() : request.rules()),
            exceptionsOf(request.exceptions() == null ? List.of() : request.exceptions()));
    }

    private static List<WindowService.RuleInput> rulesOf(List<RuleRequest> rules) {
        return rules.stream()
            .map(rule -> rule == null ? null
                : new WindowService.RuleInput(rule.dayOfWeek(), rule.start(), rule.end()))
            .toList();
    }

    private static List<WindowService.ExceptionInput> exceptionsOf(
            List<ExceptionRequest> exceptions) {
        return exceptions.stream()
            .map(exception -> exception == null ? null
                : new WindowService.ExceptionInput(exception.date(), exception.mode(),
                    exception.start(), exception.end()))
            .toList();
    }
}

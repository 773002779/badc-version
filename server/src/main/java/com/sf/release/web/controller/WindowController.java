package com.sf.release.web.controller;

import com.sf.release.application.WindowCheckView;
import com.sf.release.application.WindowService;
import com.sf.release.application.WindowView;
import com.sf.release.common.ApiResponse;
import com.sf.release.common.security.Permissions;
import com.sf.release.common.security.RequirePerm;
import com.sf.release.web.dto.WindowDtos.CheckWindowRequest;
import com.sf.release.web.dto.WindowDtos.SaveUnitWindowRequest;
import com.sf.release.web.dto.WindowDtos.SaveWindowRequest;
import com.sf.release.web.dto.WindowDtos.WindowCheckResponse;
import com.sf.release.web.dto.WindowDtos.WindowResponse;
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
 *   <li>{@code GET  /api/v1/windows?subsystemId=} — the window configured on that subsystem;</li>
 *   <li>{@code GET  /api/v1/windows/unit/{unitId}} — the effective window of a unit (its own
 *       override, else its subsystem's window marked {@code inherited});</li>
 *   <li>{@code PUT  /api/v1/windows} — save the subsystem window; {@code setting:manage} until
 *       slice ① switches maintenance to {@code window:manage};</li>
 *   <li>{@code PUT  /api/v1/windows/unit/{unitId}} — save the unit's UNIT override;</li>
 *   <li>{@code POST /api/v1/windows/check} — is a planned instant inside? Any logged-in user,
 *       because the submit dialog asks before it sends anything; {@code unitId} selects the
 *       two-level resolution, {@code subsystemId} the subsystem window.</li>
 * </ul>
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

    @RequirePerm(Permissions.SETTING_MANAGE)
    @PutMapping
    public ApiResponse<WindowResponse> save(
            @RequestBody(required = false) SaveWindowRequest request) {
        WindowService.SaveResult result = windowService.save(toCommand(request));
        return ApiResponse.ok(WindowResponse.of(result.window(), result.warnings()));
    }

    @RequirePerm(Permissions.SETTING_MANAGE)
    @PutMapping("/unit/{unitId}")
    public ApiResponse<WindowResponse> saveUnit(
            @PathVariable("unitId") long unitId,
            @RequestBody(required = false) SaveUnitWindowRequest request) {
        WindowService.SaveResult result = windowService.save(toCommand(unitId, request));
        return ApiResponse.ok(WindowResponse.of(result.window(), result.warnings()));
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

    private static List<WindowService.RuleInput> rulesOf(
            List<com.sf.release.web.dto.WindowDtos.RuleRequest> rules) {
        return rules.stream()
            .map(rule -> rule == null ? null
                : new WindowService.RuleInput(rule.dayOfWeek(), rule.start(), rule.end()))
            .toList();
    }

    private static List<WindowService.ExceptionInput> exceptionsOf(
            List<com.sf.release.web.dto.WindowDtos.ExceptionRequest> exceptions) {
        return exceptions.stream()
            .map(exception -> exception == null ? null
                : new WindowService.ExceptionInput(exception.date(), exception.mode(),
                    exception.start(), exception.end()))
            .toList();
    }
}

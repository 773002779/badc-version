package com.sf.release.web.controller;

import com.sf.release.application.SubsystemMatrixService;
import com.sf.release.application.SubsystemMatrixService.MatrixRow;
import com.sf.release.application.SubsystemMatrixService.Row;
import com.sf.release.application.SubsystemMatrixService.UserMatrixRow;
import com.sf.release.common.ApiResponse;
import com.sf.release.common.BizError;
import com.sf.release.common.BizException;
import com.sf.release.common.security.Permissions;
import com.sf.release.common.security.RequirePerm;
import com.sf.release.web.dto.MatrixDtos.RowRequest;
import com.sf.release.web.dto.MatrixDtos.SaveMatrixRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 职责矩阵 endpoints (slice ③, requirement §「职责矩阵」).
 *
 * <ul>
 *   <li>{@code GET  /api/v1/matrix?subsystemId=} — the subsystem's matrix in the nine-role spec
 *       order; any logged-in caller inside the subsystem's data scope (40009 otherwise);</li>
 *   <li>{@code PUT  /api/v1/matrix?subsystemId=} — whole replacement of the matrix
 *       ({@code setting:manage}); an omitted body or {@code rows: null} is 40000, only an explicit
 *       {@code rows: []} clears; {@code PRIMARY_OPS} at most one (40002), unknown role/user or a
 *       duplicate pair 40000; writes one {@code RESOURCE_UPDATE} audit row;</li>
 *   <li>{@code GET  /api/v1/matrix/by-user?keyword=&role=} — the systems one person serves on,
 *       工号前缀/姓名模糊 plus an optional role filter; open to every logged-in caller.</li>
 * </ul>
 *
 * <p>The controller only maps web DTOs to application records; the scope guard, validation and
 * audit live in {@link SubsystemMatrixService} so the same rules apply to non-HTTP callers.
 */
@RestController
@RequestMapping("/api/v1/matrix")
public class MatrixController {

    private final SubsystemMatrixService matrixService;

    public MatrixController(SubsystemMatrixService matrixService) {
        this.matrixService = matrixService;
    }

    @GetMapping
    public ApiResponse<List<MatrixRow>> view(@RequestParam("subsystemId") long subsystemId) {
        return ApiResponse.ok(matrixService.view(subsystemId));
    }

    @RequirePerm(Permissions.SETTING_MANAGE)
    @PutMapping
    public ApiResponse<List<MatrixRow>> save(
            @RequestParam("subsystemId") long subsystemId,
            @RequestBody(required = false) SaveMatrixRequest request) {
        return ApiResponse.ok(matrixService.save(subsystemId, toRows(request)));
    }

    @GetMapping("/by-user")
    public ApiResponse<List<UserMatrixRow>> byUser(
            @RequestParam(name = "keyword", required = false) String keyword,
            @RequestParam(name = "role", required = false) String role) {
        return ApiResponse.ok(matrixService.byUser(keyword, role));
    }

    private static List<Row> toRows(SaveMatrixRequest request) {
        if (request == null) {
            throw new BizException(BizError.PARAM_INVALID, "请求体不能为空");
        }
        if (request.rows() == null) {
            // Only an explicit empty array clears the matrix; an omitted field must not wipe data.
            throw new BizException(BizError.PARAM_INVALID, "rows 不能为空；如需清空请传空数组");
        }
        return request.rows().stream()
            .map(row -> row == null ? null : new Row(row.role(), row.userId()))
            .toList();
    }
}

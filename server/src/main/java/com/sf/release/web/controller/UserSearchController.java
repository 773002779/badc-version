package com.sf.release.web.controller;

import com.sf.release.application.SubsystemMatrixService;
import com.sf.release.application.SubsystemMatrixService.UserBriefView;
import com.sf.release.common.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 成员检索 endpoint: the type-ahead of the duty-matrix member picker.
 *
 * <p>{@code GET /api/v1/users?keyword=} answers the active users whose 工号 starts with the keyword
 * or whose 姓名 contains it, at most 20 rows, ordered by 工号. Any logged-in caller may search (the
 * interceptor authenticates); a blank keyword answers an empty list, so the directory is never
 * enumerated by an omitted parameter.
 */
@RestController
@RequestMapping("/api/v1/users")
public class UserSearchController {

    private final SubsystemMatrixService matrixService;

    public UserSearchController(SubsystemMatrixService matrixService) {
        this.matrixService = matrixService;
    }

    @GetMapping
    public ApiResponse<List<UserBriefView>> search(
            @RequestParam(name = "keyword", required = false) String keyword) {
        return ApiResponse.ok(matrixService.users(keyword));
    }
}

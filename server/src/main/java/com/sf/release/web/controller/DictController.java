package com.sf.release.web.controller;

import com.sf.release.application.DictAppService;
import com.sf.release.application.DictAppService.DictView;
import com.sf.release.application.DictAppService.SaveCmd;
import com.sf.release.common.ApiResponse;
import com.sf.release.common.security.Permissions;
import com.sf.release.common.security.RequirePerm;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 字典 endpoints (tech design slice 4-1).
 *
 * <ul>
 *   <li>{@code GET     /api/v1/dicts?type=} — the enabled picker entries, any logged-in
 *       employee, because every developer needs the vendor options to fill a subsystem form
 *       before any permission question. {@code includeDisabled=true} additionally returns the
 *       disabled rows for the settings page and is therefore {@code dict:manage}-only;</li>
 *   <li>{@code PUT     /api/v1/dicts} — save one entry (null id = insert); {@code dict:manage};</li>
 *   <li>{@code DELETE  /api/v1/dicts/{id}} — remove one entry; {@code dict:manage}.</li>
 * </ul>
 *
 * <p>The controller only maps HTTP onto the application service; every rule (the two governed
 * types, the per-type uniqueness, the audit row) lives in {@link DictAppService} so the same
 * validation applies to the subsystem save flow that consumes {@code list} without HTTP.
 */
@RestController
@RequestMapping("/api/v1/dicts")
public class DictController {

    private final DictAppService dictAppService;

    public DictController(DictAppService dictAppService) {
        this.dictAppService = dictAppService;
    }

    @GetMapping
    public ApiResponse<List<DictView>> list(
            @RequestParam(name = "type") String type,
            @RequestParam(name = "includeDisabled", defaultValue = "false") boolean includeDisabled) {
        return ApiResponse.ok(dictAppService.list(type, includeDisabled));
    }

    @RequirePerm(Permissions.DICT_MANAGE)
    @PutMapping
    public ApiResponse<DictView> save(@RequestBody(required = false) SaveCmd cmd) {
        return ApiResponse.ok(dictAppService.save(cmd));
    }

    @RequirePerm(Permissions.DICT_MANAGE)
    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(@PathVariable long id) {
        dictAppService.delete(id);
        return ApiResponse.ok(null);
    }
}

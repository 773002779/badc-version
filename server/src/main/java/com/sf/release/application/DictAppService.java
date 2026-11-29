package com.sf.release.application;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sf.release.application.audit.AuditCommand;
import com.sf.release.application.audit.AuditService;
import com.sf.release.common.BizError;
import com.sf.release.common.BizException;
import com.sf.release.common.security.Permissions;
import com.sf.release.domain.audit.AuditAction;
import com.sf.release.domain.dict.AppDict;
import com.sf.release.infra.repo.DictMapper;
import com.sf.release.infra.repo.po.DictPO;
import com.sf.release.infra.security.CurrentUser;
import com.sf.release.infra.security.UserContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The dictionary domain (slice 4-1): the picker lists the subsystem form reads and the ops
 * master maintains. {@code app_dict} (V35) holds the entries of the two governed types —
 * {@code DEPLOY_ENV} (the multi-select vendor list, stored as CSV on
 * {@code subsystem.deploy_envs}) and {@code BUSINESS_LINE} (the single-select on
 * {@code subsystem.business_line}) — so the vendor list grows without a release.
 *
 * <p><strong>The picker read is the whitelist.</strong> {@link #list(String)} returns only
 * {@code enabled = 1} entries ordered by {@code (sort, code)}, and the subsystem save
 * validation of the later slices consumes exactly this method, so a disabled entry is
 * invisible to the pickers <em>and</em> rejected on submit at the same moment. The maintenance
 * overload {@link #list(String, boolean)} additionally returns the disabled rows (for the
 * settings page) and therefore requires {@code dict:manage}.
 *
 * <p><strong>One code per type.</strong> {@code uk_dict} makes {@code (dict_type, code)}
 * unique; a duplicate answers 40002 (CONFLICT) — the same code under another type is a
 * different entry. {@code save} is an upsert: a null {@code id} inserts, otherwise the row
 * must exist (40000), its {@code dict_type} cannot change (40000) and its {@code code} cannot
 * change (40002) because both are the stored identity/value inside every subsystem that already
 * references it. A code may not contain a comma: {@code subsystem.deploy_envs} stores the selected
 * codes as a CSV list, so such a code could never be read back as one element. Every mutation
 * records one {@code SETTING_UPDATE} audit row, the platform-level setting action, with
 * {@code object_id = dict_type:code} and the changed fields only.
 */
@Service
public class DictAppService {

    private static final Logger log = LoggerFactory.getLogger(DictAppService.class);

    /** Column widths of V35. */
    static final int CODE_MAX_LENGTH = 64;
    static final int LABEL_MAX_LENGTH = 128;

    private final DictMapper dictMapper;
    private final AuditService audit;

    public DictAppService(DictMapper dictMapper, AuditService audit) {
        this.dictMapper = dictMapper;
        this.audit = audit;
    }

    // ------------------------------------------------------------------ reads

    /**
     * The enabled entries of one dictionary type, ordered by {@code (sort, code)} — the order
     * the pickers show. This is also the whitelist the subsystem save validation consumes.
     *
     * @throws BizException 40000 an unknown dictionary type
     */
    public List<DictView> list(String dictType) {
        return list(dictType, false);
    }

    /**
     * One dictionary type ordered by {@code (sort, code)}. The picker read
     * ({@code includeDisabled = false}) returns only the enabled entries — the same whitelist
     * the subsystem save consumes. The maintenance read ({@code includeDisabled = true}) also
     * returns the disabled rows so the settings page can re-enable or delete them; because that
     * view is management-only, it requires {@code dict:manage}.
     *
     * @throws BizException 40000 an unknown dictionary type; 40009
     *                      {@code includeDisabled} without {@code dict:manage}
     */
    public List<DictView> list(String dictType, boolean includeDisabled) {
        String type = requireKnownType(dictType);
        if (includeDisabled) {
            requireDictManage();
        }
        return dictMapper.selectList(Wrappers.<DictPO>lambdaQuery()
                .eq(DictPO::getDictType, type)
                .eq(!includeDisabled, DictPO::getEnabled, true)
                .orderByAsc(DictPO::getSort)
                .orderByAsc(DictPO::getCode))
            .stream()
            .map(po -> DictView.of(po.toDomain()))
            .toList();
    }

    // ------------------------------------------------------------------ writes

    /**
     * Saves one dictionary entry. A null {@code id} inserts (after the per-type uniqueness
     * check); otherwise the row must exist, its {@code dict_type} and {@code code} must be
     * unchanged, and the label/sort/enabled are replaced.
     *
     * @throws BizException 40000 an unknown type, a blank/oversized code, a code containing a
     *                      comma, a missing {@code id}, or an edit that moves the type; 40002 an
     *                      edit that changes the stored code or a duplicate code within the type
     */
    public DictView save(SaveCmd cmd) {
        if (cmd == null) {
            throw new BizException(BizError.PARAM_INVALID, "保存参数不能为空");
        }
        String type = requireKnownType(cmd.dictType());
        String code = requireCode(cmd.code());
        String label = requireLabel(cmd.label());
        int sort = cmd.sort() == null ? 0 : cmd.sort();
        boolean enabled = cmd.enabled() == null || cmd.enabled();

        if (cmd.id() == null) {
            return insert(type, code, label, sort, enabled);
        }
        return update(cmd.id(), type, code, label, sort, enabled);
    }

    private DictView insert(String type, String code, String label, int sort, boolean enabled) {
        requireCodeAvailable(type, code);
        Instant now = Instant.now();
        DictPO po = DictPO.of(new AppDict(0, type, code, label, sort, enabled, now, now));
        try {
            dictMapper.insert(po);
        } catch (DuplicateKeyException ex) {
            // A concurrent first save won the uk_dict race.
            throw conflict(type, code);
        }
        AppDict saved = po.toDomain();
        audit.record(AuditCommand.of(AuditAction.SETTING_UPDATE, objectId(type, code), label,
                "新增字典项「" + label + "」（" + type + "）")
            .after(auditValues(saved))
            .build());
        log.info("dict entry saved: type={}, code={}, label={}, id={}", type, code, label,
            saved.id());
        return DictView.of(saved);
    }

    private DictView update(long id, String type, String code, String label, int sort,
                           boolean enabled) {
        DictPO stored = dictMapper.selectById(id);
        if (stored == null) {
            throw new BizException(BizError.PARAM_INVALID, "字典项不存在：" + id,
                Map.of("id", id));
        }
        AppDict before = stored.toDomain();
        if (!before.dictType().equals(type)) {
            // The type identifies the dictionary a row belongs to; moving it would re-interpret the
            // stored value (DEPLOY_ENV is a CSV element, BUSINESS_LINE a single value).
            throw new BizException(BizError.PARAM_INVALID, "字典类型不可修改，请新增一项",
                Map.of("dictType", type, "storedDictType", before.dictType()));
        }
        if (!before.code().equals(code)) {
            // The code is the stored value inside subsystem.deploy_envs / business_line: changing it
            // would silently orphan every system that already references the old one.
            throw new BizException(BizError.CONFLICT, "字典编码不可修改，请新增一项",
                Map.of("code", code, "storedCode", before.code()));
        }
        Instant now = Instant.now();
        AppDict after = new AppDict(before.id(), type, code, label, sort, enabled,
            before.createdAt(), now);
        try {
            dictMapper.updateById(DictPO.of(after));
        } catch (DuplicateKeyException ex) {
            throw conflict(type, code);
        }
        audit.record(AuditCommand.of(AuditAction.SETTING_UPDATE, objectId(type, code), label,
                "更新字典项「" + before.label() + "」→「" + label + "」（" + type + "）")
            .before(auditValues(before))
            .after(auditValues(after))
            .build());
        log.info("dict entry updated: type={}, code={}, id={}", type, code, id);
        return DictView.of(after);
    }

    /**
     * Removes one dictionary entry. Subsystems that still reference the code keep their stored
     * value; the pickers and the submit whitelist stop offering it.
     *
     * @throws BizException 40000 no entry with this {@code id}
     */
    public void delete(long id) {
        DictPO stored = dictMapper.selectById(id);
        if (stored == null) {
            throw new BizException(BizError.PARAM_INVALID, "字典项不存在：" + id,
                Map.of("id", id));
        }
        AppDict removed = stored.toDomain();
        dictMapper.deleteById(id);
        audit.record(AuditCommand.of(AuditAction.SETTING_UPDATE,
                objectId(removed.dictType(), removed.code()), removed.label(),
                "删除字典项「" + removed.label() + "」（" + removed.dictType() + "）")
            .before(auditValues(removed))
            .build());
        log.info("dict entry deleted: type={}, code={}, id={}", removed.dictType(),
            removed.code(), id);
    }

    // ------------------------------------------------------------------ validation

    /** The maintenance read is management-only; the picker read is open to every employee. */
    private static void requireDictManage() {
        CurrentUser user = UserContext.current();
        if (!user.hasPerm(Permissions.DICT_MANAGE)) {
            throw new BizException(BizError.FORBIDDEN, "无权执行该操作：" + Permissions.DICT_MANAGE,
                Map.of("perm", Permissions.DICT_MANAGE));
        }
    }

    private static String requireKnownType(String raw) {
        String type = raw == null ? null : raw.trim();
        if (type == null || !AppDict.DICT_TYPES.contains(type)) {
            throw new BizException(BizError.PARAM_INVALID, "字典类型只能是 DEPLOY_ENV 或 BUSINESS_LINE",
                Map.of("dictType", raw == null ? "" : raw));
        }
        return type;
    }

    private static String requireCode(String raw) {
        String code = trimToNull(raw);
        if (code == null) {
            throw new BizException(BizError.PARAM_INVALID, "字典 code 不能为空",
                Map.of("code", "不能为空"));
        }
        if (code.indexOf(',') >= 0) {
            // subsystem.deploy_envs stores the selected codes as a comma-separated list, so a code
            // containing a comma could never be read back as one element.
            throw new BizException(BizError.PARAM_INVALID,
                "字典 code 不能包含逗号（系统部署环境以逗号分隔存储）", Map.of("code", code));
        }
        if (code.length() > CODE_MAX_LENGTH) {
            throw new BizException(BizError.PARAM_INVALID,
                "字典 code 长度不能超过 " + CODE_MAX_LENGTH, Map.of("code", code));
        }
        return code;
    }

    private static String requireLabel(String raw) {
        String label = trimToNull(raw);
        if (label == null) {
            throw new BizException(BizError.PARAM_INVALID, "字典名称不能为空",
                Map.of("label", "不能为空"));
        }
        if (label.length() > LABEL_MAX_LENGTH) {
            throw new BizException(BizError.PARAM_INVALID,
                "字典名称长度不能超过 " + LABEL_MAX_LENGTH, Map.of("label", label));
        }
        return label;
    }

    private void requireCodeAvailable(String type, String code) {
        Long existing = dictMapper.selectCount(Wrappers.<DictPO>lambdaQuery()
            .eq(DictPO::getDictType, type)
            .eq(DictPO::getCode, code));
        if (existing != null && existing > 0) {
            throw conflict(type, code);
        }
    }

    private static BizException conflict(String type, String code) {
        return new BizException(BizError.CONFLICT, "字典 code 已存在：" + type + "/" + code,
            Map.of("code", code));
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String objectId(String type, String code) {
        return type + ":" + code;
    }

    private static Map<String, Object> auditValues(AppDict dict) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("dictType", dict.dictType());
        values.put("code", dict.code());
        values.put("label", dict.label());
        values.put("sort", dict.sort());
        values.put("enabled", dict.enabled());
        return values;
    }

    // ------------------------------------------------------------------ views

    /** One picker entry: the id, the stored code, the displayed label and the order. */
    public record DictView(long id, String dictType, String code, String label, int sort,
                           boolean enabled) {

        static DictView of(AppDict dict) {
            return new DictView(dict.id(), dict.dictType(), dict.code(), dict.label(),
                dict.sort(), dict.enabled());
        }
    }

    /**
     * The save command of {@link #save}: a null {@code id} inserts, otherwise the row is
     * updated. {@code sort} defaults to 0 and {@code enabled} to {@code true} when null.
     */
    public record SaveCmd(Long id, String dictType, String code, String label, Integer sort,
                          Boolean enabled) {
    }
}

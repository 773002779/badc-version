package com.sf.release.application;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.sf.release.application.audit.AuditCommand;
import com.sf.release.application.audit.AuditService;
import com.sf.release.common.BizError;
import com.sf.release.common.BizException;
import com.sf.release.domain.audit.AuditAction;
import com.sf.release.domain.dict.AppDict;
import com.sf.release.domain.matrix.SubsystemRole;
import com.sf.release.domain.resource.Subsystem;
import com.sf.release.domain.resource.SubsystemStatus;
import com.sf.release.infra.repo.AppUserRepository;
import com.sf.release.infra.repo.SubsystemMapper;
import com.sf.release.infra.repo.SubsystemRoleMapper;
import com.sf.release.infra.repo.po.SubsystemPO;
import com.sf.release.infra.security.UserContext;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Subsystem management use cases: create, update, detail and keyword paging.
 *
 * <p>Employee lookup only accepts existing {@code ACTIVE} users (owner, optional tool
 * authorisation agent). Name uniqueness is checked before the employee lookup: a
 * resubmitted existing name is reported as {@link BizError#DUPLICATE_NAME} even when the
 * owner 工号 is stale, which is the more actionable error. The database unique key
 * {@code uk_name} remains the final guard for concurrent creates.
 *
 * <p>Commands and views are nested here so the web layer depends on {@code application}
 * only (ArchUnit forbids {@code web -> domain}).
 */
@Service
public class SubsystemAppService {

    private static final int NAME_MAX_LENGTH = 128;
    private static final int DESCRIPTION_MAX_LENGTH = 512;
    private static final int GIT_URL_MAX_LENGTH = 512;
    private static final int CODING_PROJECT_MAX_LENGTH = 128;
    private static final int MAX_PAGE_SIZE = 100;

    /** Column width of {@code subsystem.deploy_envs} (V35) — the CSV the list joins into. */
    private static final int DEPLOY_ENVS_MAX_LENGTH = 256;

    /** The closed subsystem level vocabulary (slice 4-2); {@code null} input means the default. */
    private static final List<String> LEVELS = List.of("L1", "L2", "L3");
    private static final String DEFAULT_LEVEL = "L3";

    /**
     * The roles a creator may staff up front. The creator already holds {@code PRIMARY_OPS}, the
     * other operations/development roles are maintained later by their matrix superiors, and
     * {@code PRODUCT}/{@code DEV}/{@code TEST} are not creation-time roles.
     */
    private static final Set<SubsystemRole> INITIAL_ROLES = Set.of(
        SubsystemRole.PM, SubsystemRole.DEV_LEAD,
        SubsystemRole.OPS_LEAD, SubsystemRole.OPS_MASTER);

    /**
     * Roles the creator may not take at creation time. Matrix permissions merge globally in
     * {@code JdbcAuthProvider}, so a creator who is already {@code PRIMARY_OPS} must not also be
     * given {@code OPS_LEAD} (global freeze/waive/lock-force) or {@code OPS_MASTER} (global
     * dictionary/window management) on the same creation request. An existing holder would need a
     * handover instead, which creation cannot express; the guard applies to the creator only.
     */
    private static final Set<SubsystemRole> CREATOR_NOT_SELF_APPOINTABLE = Set.of(
        SubsystemRole.OPS_LEAD, SubsystemRole.OPS_MASTER);

    private final SubsystemMapper subsystemMapper;
    private final SubsystemRoleMapper roleMapper;
    private final AppUserRepository appUserRepository;
    private final DictAppService dictService;
    private final AuditService audit;
    private final SubsystemLifecycleService lifecycle;

    public SubsystemAppService(SubsystemMapper subsystemMapper, SubsystemRoleMapper roleMapper,
                               AppUserRepository appUserRepository, DictAppService dictService,
                               AuditService audit, SubsystemLifecycleService lifecycle) {
        this.subsystemMapper = subsystemMapper;
        this.roleMapper = roleMapper;
        this.appUserRepository = appUserRepository;
        this.dictService = dictService;
        this.audit = audit;
        this.lifecycle = lifecycle;
    }

    /** Creates a {@code DRAFT} subsystem (not yet online) and returns its id. */
    @Transactional
    public long create(CreateCmd cmd) {
        if (cmd == null) {
            throw new BizException(BizError.PARAM_INVALID, "创建参数不能为空");
        }
        String name = requireName(cmd.name());
        requireNameAvailable(name, null);
        String ownerId = requireActiveEmployee(cmd.ownerId(), "ownerId", "负责人");
        String agentId = optionalActiveEmployee(cmd.agentId(), "agentId", "工具授权代理");

        String description = requireMaxLength(cmd.description(), DESCRIPTION_MAX_LENGTH, "description", "描述");
        String gitUrl = requireMaxLength(cmd.gitUrl(), GIT_URL_MAX_LENGTH, "gitUrl", "Git 仓库地址");
        String codingProject = requireMaxLength(
            cmd.codingProject(), CODING_PROJECT_MAX_LENGTH, "codingProject", "CODING 项目");
        Attrs attrs = validateAttrs(cmd.deployEnvs(), cmd.businessLine());
        String level = normalizeLevel(cmd.level());

        Instant now = Instant.now();
        Subsystem subsystem = new Subsystem(null, name, ownerId, agentId, SubsystemStatus.DRAFT,
            description, gitUrl, codingProject, attrs.deployEnvs(), attrs.businessLine(),
            level, now, now);
        SubsystemPO po = SubsystemPO.of(subsystem);
        try {
            subsystemMapper.insert(po);
        } catch (DuplicateKeyException ex) {
            // Concurrent create won the unique-key race after our pre-check.
            throw duplicateName(name);
        }

        // The creator becomes PRIMARY_OPS, then the optional initial roles are validated by the
        // same rules a matrix save uses. All of it shares this transaction: a rejected initial
        // role leaves neither the subsystem nor a partial matrix.
        String creatorId = UserContext.current().userId();
        List<InitialRole> initialRoles = cmd.initialRoles() == null
            ? List.of()
            : cmd.initialRoles();
        List<MatrixRules.Assignment> assignments = new ArrayList<>();
        assignments.add(new MatrixRules.Assignment(SubsystemRole.PRIMARY_OPS, creatorId));
        for (InitialRole initialRole : initialRoles) {
            if (initialRole == null) {
                throw new BizException(BizError.PARAM_INVALID, "职责行不能为空",
                    Map.of("subsystemId", po.getId()));
            }
            SubsystemRole role = SubsystemRole.parse(initialRole.role());
            if (!INITIAL_ROLES.contains(role)) {
                throw new BizException(BizError.PARAM_INVALID, "创建时不能设置该角色：" + role.label());
            }
            if (CREATOR_NOT_SELF_APPOINTABLE.contains(role)
                    && initialRole.userId() != null
                    && creatorId.equalsIgnoreCase(initialRole.userId().trim())) {
                throw new BizException(BizError.PARAM_INVALID,
                    "创建人不能把自己设为" + role.label() + "；本人只能走移交",
                    Map.of("role", role.name(), "userId", initialRole.userId()));
            }
            assignments.add(new MatrixRules.Assignment(role, initialRole.userId()));
        }
        MatrixRules.validate(po.getId(), assignments, appUserRepository)
            .forEach(roleMapper::insert);

        Map<String, Object> after = new LinkedHashMap<>();
        after.put("name", name);
        after.put("ownerId", ownerId);
        after.put("agentId", agentId);
        after.put("status", SubsystemStatus.DRAFT.name());
        after.put("initialRoles", initialRoles.stream()
            .map(role -> Map.of("role", role.role(), "userId", role.userId()))
            .toList());
        audit.record(AuditCommand.of(AuditAction.RESOURCE_UPDATE, String.valueOf(po.getId()), name,
                "新增系统：" + name)
            .after(after)
            .scopeSubsystemId(po.getId())
            .build());
        return po.getId();
    }

    /**
     * Full replacement of the editable base-info fields. The lifecycle status is deliberately
     * <em>not</em> editable here (online/offline have their own paths), so the stored value is
     * preserved; the nullable text fields are replaced, so a null clears them. The level is
     * deliberately <em>not</em> editable here either: it has its own endpoint and guard
     * ({@link #updateLevel(long, String)}), so a base-info save can never move it.
     */
    @Transactional
    public void update(long id, UpdateCmd cmd) {
        if (cmd == null) {
            throw new BizException(BizError.PARAM_INVALID, "更新参数不能为空");
        }
        Subsystem existing = load(id);
        lifecycle.assertSystemEditable(id);
        String name = requireName(cmd.name());
        requireNameAvailable(name, id);
        String ownerId = requireActiveEmployee(cmd.ownerId(), "ownerId", "负责人");
        String agentId = optionalActiveEmployee(cmd.agentId(), "agentId", "工具授权代理");

        String description = requireMaxLength(cmd.description(), DESCRIPTION_MAX_LENGTH, "description", "描述");
        String gitUrl = requireMaxLength(cmd.gitUrl(), GIT_URL_MAX_LENGTH, "gitUrl", "Git 仓库地址");
        String codingProject = requireMaxLength(
            cmd.codingProject(), CODING_PROJECT_MAX_LENGTH, "codingProject", "CODING 项目");
        Attrs attrs = validateAttrs(cmd.deployEnvs(), cmd.businessLine());

        int rows;
        try {
            rows = subsystemMapper.update(null, Wrappers.<SubsystemPO>lambdaUpdate()
                .eq(SubsystemPO::getId, id)
                .set(SubsystemPO::getName, name)
                .set(SubsystemPO::getOwnerId, ownerId)
                .set(SubsystemPO::getAgentId, agentId)
                .set(SubsystemPO::getDescription, description)
                .set(SubsystemPO::getGitUrl, gitUrl)
                .set(SubsystemPO::getCodingProject, codingProject)
                .set(SubsystemPO::getDeployEnvs, csv(attrs.deployEnvs()))
                .set(SubsystemPO::getBusinessLine, attrs.businessLine())
                .set(SubsystemPO::getUpdatedAt, Instant.now()));
        } catch (DuplicateKeyException ex) {
            // Concurrent rename won the unique-key race after our pre-check.
            throw duplicateName(name);
        }
        if (rows == 0) {
            throw notFound(id);
        }
        Map<String, Object> before = new LinkedHashMap<>();
        before.put("name", existing.name());
        before.put("ownerId", existing.ownerId());
        before.put("agentId", existing.agentId());
        before.put("deployEnvs", existing.deployEnvs());
        before.put("businessLine", existing.businessLine());
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("name", name);
        after.put("ownerId", ownerId);
        after.put("agentId", agentId);
        after.put("deployEnvs", attrs.deployEnvs());
        after.put("businessLine", attrs.businessLine());
        audit.record(AuditCommand.of(AuditAction.RESOURCE_UPDATE, String.valueOf(id), name,
                "修改系统：" + name)
            .before(before)
            .after(after)
            .scopeSubsystemId(id)
            .build());
    }

    /**
     * Changes one subsystem's level (L1/L2/L3). This is the only write path of the field, so the
     * base-info update cannot touch it. Setting the current level is a no-op: no update statement,
     * no audit row. An actual change writes a before/after {@code RESOURCE_UPDATE} row.
     *
     * @throws BizException 40000 for a blank or unknown level, 40000 when the subsystem is missing
     */
    @Transactional
    public void updateLevel(long id, String level) {
        Subsystem existing = load(id);
        lifecycle.assertSystemEditable(id);
        String normalized = requireLevel(level);
        if (normalized.equals(existing.level())) {
            return;
        }
        subsystemMapper.update(null, Wrappers.<SubsystemPO>lambdaUpdate()
            .eq(SubsystemPO::getId, id)
            .set(SubsystemPO::getLevel, normalized)
            .set(SubsystemPO::getUpdatedAt, Instant.now()));
        Map<String, Object> before = new LinkedHashMap<>();
        before.put("level", existing.level());
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("level", normalized);
        audit.record(AuditCommand.of(AuditAction.RESOURCE_UPDATE, String.valueOf(id),
                existing.name(), "修改系统级别：" + existing.name())
            .before(before)
            .after(after)
            .scopeSubsystemId(id)
            .build());
    }

    public SubsystemView get(long id) {
        return toView(load(id));
    }

    /** Keyword search over the name, ordered by name; blank keyword means no filter. */
    public PageResult<SubsystemView> page(PageQuery query) {
        if (query == null) {
            throw new BizException(BizError.PARAM_INVALID, "分页参数不能为空");
        }
        if (query.pageNo() < 1) {
            throw new BizException(BizError.PARAM_INVALID, "页码必须大于 0",
                Map.of("pageNo", query.pageNo()));
        }
        if (query.pageSize() < 1 || query.pageSize() > MAX_PAGE_SIZE) {
            throw new BizException(BizError.PARAM_INVALID,
                "每页条数必须在 1 到 " + MAX_PAGE_SIZE + " 之间", Map.of("pageSize", query.pageSize()));
        }
        String keyword = trimToNull(query.keyword());
        // env/businessLine are dictionary codes (trimmed, not pattern-validated): the env CSV
        // containment escapes LIKE metacharacters so `%`/`_` match literally, and the business
        // line is an exact code match. level stays the closed L1/L2/L3 vocabulary.
        String env = trimToNull(query.env());
        String envPattern = env == null ? null : escapeLike(env);
        String businessLine = trimToNull(query.businessLine());
        String level = normalizeLevelFilter(query.level());
        String status = normalizeStatusFilter(query.status());
        LambdaQueryWrapper<SubsystemPO> wrapper = Wrappers.<SubsystemPO>lambdaQuery()
            .like(keyword != null, SubsystemPO::getName, keyword)
            .apply(env != null, "deploy_envs LIKE CONCAT('%', {0}, '%') ESCAPE '\\\\'", envPattern)
            .eq(businessLine != null, SubsystemPO::getBusinessLine, businessLine)
            .eq(level != null, SubsystemPO::getLevel, level)
            .eq(status != null, SubsystemPO::getStatus, status)
            .orderByAsc(SubsystemPO::getName)
            .orderByAsc(SubsystemPO::getId);

        Page<SubsystemPO> page = subsystemMapper.selectPage(
            new Page<>(query.pageNo(), query.pageSize()), wrapper);
        List<SubsystemView> records = page.getRecords().stream()
            .map(po -> toView(po.toDomain()))
            .toList();
        return new PageResult<>(page.getTotal(), page.getCurrent(), page.getSize(), records);
    }

    private Subsystem load(long id) {
        SubsystemPO po = subsystemMapper.selectById(id);
        if (po == null) {
            throw notFound(id);
        }
        return po.toDomain();
    }

    private static BizException notFound(long id) {
        return new BizException(BizError.PARAM_INVALID, "系统不存在", Map.of("id", id));
    }

    private void requireNameAvailable(String name, Long excludingId) {
        LambdaQueryWrapper<SubsystemPO> query = Wrappers.<SubsystemPO>lambdaQuery()
            .eq(SubsystemPO::getName, name);
        if (excludingId != null) {
            query.ne(SubsystemPO::getId, excludingId);
        }
        Long existing = subsystemMapper.selectCount(query);
        if (existing != null && existing > 0) {
            throw duplicateName(name);
        }
    }

    private static BizException duplicateName(String name) {
        return new BizException(BizError.DUPLICATE_NAME, "系统名称已存在：" + name,
            Map.of("name", name));
    }

    private static String requireName(String raw) {
        String name = trimToNull(raw);
        if (name == null) {
            throw new BizException(BizError.PARAM_INVALID, "系统名称不能为空",
                Map.of("name", "名称不能为空"));
        }
        if (name.length() > NAME_MAX_LENGTH) {
            throw new BizException(BizError.PARAM_INVALID,
                "系统名称长度不能超过 " + NAME_MAX_LENGTH, Map.of("name", name));
        }
        return name;
    }

    private String requireActiveEmployee(String raw, String field, String label) {
        String userId = trimToNull(raw);
        if (userId == null) {
            throw new BizException(BizError.PARAM_INVALID, label + "不能为空",
                Map.of(field, label + "不能为空"));
        }
        if (!appUserRepository.existsActive(userId)) {
            throw new BizException(BizError.PARAM_INVALID, label + "不存在或已停用：" + userId,
                Map.of(field, userId));
        }
        return userId;
    }

    private String optionalActiveEmployee(String raw, String field, String label) {
        String userId = trimToNull(raw);
        if (userId == null) {
            return null;
        }
        if (!appUserRepository.existsActive(userId)) {
            throw new BizException(BizError.PARAM_INVALID, label + "不存在或已停用：" + userId,
                Map.of(field, userId));
        }
        return userId;
    }

    private static String requireMaxLength(String raw, int maxLength, String field, String label) {
        String value = trimToNull(raw);
        if (value != null && value.length() > maxLength) {
            throw new BizException(BizError.PARAM_INVALID,
                label + "长度不能超过 " + maxLength, Map.of(field, value));
        }
        return value;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static SubsystemView toView(Subsystem subsystem) {
        return new SubsystemView(
            subsystem.id(),
            subsystem.name(),
            subsystem.ownerId(),
            subsystem.agentId(),
            subsystem.status().name(),
            subsystem.description(),
            subsystem.gitUrl(),
            subsystem.codingProject(),
            subsystem.deployEnvs(),
            subsystem.businessLine(),
            subsystem.level(),
            subsystem.createdAt(),
            subsystem.updatedAt());
    }

    /**
     * Validates the two base-info attributes (slice 4-2). {@code level} is not part of a
     * base-info save any more: creation defaults it and {@link #updateLevel(long, String)} owns
     * it. {@code deployEnvs} and {@code businessLine} are checked code by code against the
     * enabled entries of the dictionary domain ({@link DictAppService#list} is the whitelist, so
     * a disabled entry is rejected at the same moment it disappears from the picker). An empty
     * env list is stored as {@code null} CSV.
     */
    private Attrs validateAttrs(List<String> deployEnvs, String businessLine) {
        List<String> envs = validateDeployEnvs(deployEnvs);
        String line = trimToNull(businessLine);
        if (line != null && !dictCodes(AppDict.TYPE_BUSINESS_LINE).contains(line)) {
            throw new BizException(BizError.PARAM_INVALID, "业务线不在字典中：" + line,
                Map.of("businessLine", line));
        }
        return new Attrs(envs, line);
    }

    private List<String> validateDeployEnvs(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        Set<String> whitelist = dictCodes(AppDict.TYPE_DEPLOY_ENV);
        List<String> codes = new ArrayList<>();
        for (String code : raw) {
            String trimmed = trimToNull(code);
            if (trimmed == null) {
                continue;
            }
            if (!whitelist.contains(trimmed)) {
                throw new BizException(BizError.PARAM_INVALID, "部署环境不在字典中：" + trimmed,
                    Map.of("deployEnvs", trimmed));
            }
            if (!codes.contains(trimmed)) {
                codes.add(trimmed);
            }
        }
        // The CSV column is VARCHAR(256); reject an oversized list up front with 40000 instead
        // of letting the insert fail with a database error.
        int csvLength = codes.stream().mapToInt(String::length).sum() + Math.max(0, codes.size() - 1);
        if (csvLength > DEPLOY_ENVS_MAX_LENGTH) {
            throw new BizException(BizError.PARAM_INVALID,
                "部署环境过多：拼接后长度不能超过 " + DEPLOY_ENVS_MAX_LENGTH,
                Map.of("deployEnvs", String.join(",", codes)));
        }
        return List.copyOf(codes);
    }

    /** The creation default of the level when the request leaves it blank. */
    private static String normalizeLevel(String raw) {
        String level = trimToNull(raw);
        if (level == null) {
            return DEFAULT_LEVEL;
        }
        return requireLevel(level);
    }

    /** The closed level vocabulary of a level change; blank is a parameter error, not a default. */
    private static String requireLevel(String raw) {
        String level = trimToNull(raw);
        String normalized = level == null ? null : level.toUpperCase(Locale.ROOT);
        if (normalized == null || !LEVELS.contains(normalized)) {
            throw new BizException(BizError.PARAM_INVALID, "系统等级只能是 L1/L2/L3：" + raw,
                Map.of("level", raw == null ? "" : raw));
        }
        return normalized;
    }

    /**
     * Escapes the LIKE metacharacters of a user-supplied code so the containment query matches
     * them literally: backslash first, then {@code %} and {@code _}. The SQL uses
     * {@code ESCAPE '\\'}, i.e. a single backslash under the default MySQL sql_mode.
     */
    private static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    /** A blank level filter means "no filter"; otherwise it must be exactly L1/L2/L3. */
    private static String normalizeLevelFilter(String raw) {
        String value = trimToNull(raw);
        if (value == null) {
            return null;
        }
        String normalized = value.toUpperCase(Locale.ROOT);
        if (!LEVELS.contains(normalized)) {
            throw new BizException(BizError.PARAM_INVALID, "级别筛选只能是 L1/L2/L3：" + value,
                Map.of("level", value));
        }
        return normalized;
    }

    /** A blank status filter means "no filter"; otherwise it must be DRAFT/ONLINE/OFFLINE. */
    private static String normalizeStatusFilter(String raw) {
        String value = trimToNull(raw);
        if (value == null) {
            return null;
        }
        String normalized = value.toUpperCase(Locale.ROOT);
        try {
            return SubsystemStatus.valueOf(normalized).name();
        } catch (IllegalArgumentException ex) {
            throw new BizException(BizError.PARAM_INVALID,
                "状态筛选只能是 DRAFT/ONLINE/OFFLINE：" + value, Map.of("status", value));
        }
    }

    /** The enabled dictionary codes of one type — exactly what the pickers show. */
    private Set<String> dictCodes(String dictType) {
        return dictService.list(dictType).stream()
            .map(DictAppService.DictView::code)
            .collect(Collectors.toUnmodifiableSet());
    }

    /** The CSV column never stores an empty string: an empty list becomes {@code null}. */
    private static String csv(List<String> codes) {
        return codes == null || codes.isEmpty() ? null : String.join(",", codes);
    }

    /** The validated attribute pair shared by create and update. */
    private record Attrs(List<String> deployEnvs, String businessLine) {
    }

    /**
     * Create command. The three-argument shorthand leaves the detail fields empty; the
     * pre-V35 six-argument form leaves the new attribute fields empty (level defaults
     * to {@code L3} on save). {@code initialRoles} is optional and, like the creator's
     * {@code PRIMARY_OPS} row, is validated by {@link MatrixRules}.
     */
    public record CreateCmd(
        String name,
        String ownerId,
        String agentId,
        String description,
        String gitUrl,
        String codingProject,
        List<String> deployEnvs,
        String businessLine,
        String level,
        List<InitialRole> initialRoles) {

        /** The pre-initial-roles form, kept so existing callers need no change. */
        public CreateCmd(String name, String ownerId, String agentId, String description,
                         String gitUrl, String codingProject, List<String> deployEnvs,
                         String businessLine, String level) {
            this(name, ownerId, agentId, description, gitUrl, codingProject, deployEnvs,
                businessLine, level, null);
        }

        public CreateCmd(String name, String ownerId, String agentId) {
            this(name, ownerId, agentId, null, null, null, null, null, null);
        }

        /** The pre-V35 form: no subsystem attributes. */
        public CreateCmd(String name, String ownerId, String agentId, String description,
                         String gitUrl, String codingProject) {
            this(name, ownerId, agentId, description, gitUrl, codingProject, null, null, null);
        }
    }

    /** One optional initial duty-matrix assignment of a creation request. */
    public record InitialRole(String role, String userId) {
    }

    /**
     * Update command: full replacement of the editable base-info fields. A null nullable text
     * field clears it; the two attributes are replaced as a whole (a null {@code businessLine}
     * clears it). The lifecycle status and the level are absent on purpose: online/offline and
     * {@link #updateLevel(long, String)} are their only write paths.
     */
    public record UpdateCmd(
        String name,
        String ownerId,
        String agentId,
        String description,
        String gitUrl,
        String codingProject,
        List<String> deployEnvs,
        String businessLine) {

        public UpdateCmd(String name, String ownerId, String agentId) {
            this(name, ownerId, agentId, null, null, null, null, null);
        }

        /** The pre-V35 form: the two attributes are left empty. */
        public UpdateCmd(String name, String ownerId, String agentId, String description,
                         String gitUrl, String codingProject) {
            this(name, ownerId, agentId, description, gitUrl, codingProject, null, null);
        }
    }

    /**
     * Page request; {@code keyword} filters on the subsystem name, and the slice-4
     * attributes narrow the same page: one env code (a CSV {@code LIKE} containment — a
     * unit's own list is never filtered through the subsystem page), one business-line
     * code, and the exact level. {@code status} is the exact lifecycle state
     * (DRAFT/ONLINE/OFFLINE). Blank values mean no filter.
     */
    public record PageQuery(int pageNo, int pageSize, String keyword,
                            String env, String businessLine, String level, String status) {

        public PageQuery(int pageNo, int pageSize, String keyword) {
            this(pageNo, pageSize, keyword, null, null, null, null);
        }

        /** The pre-lifecycle-filter form: every status is returned. */
        public PageQuery(int pageNo, int pageSize, String keyword, String env,
                         String businessLine, String level) {
            this(pageNo, pageSize, keyword, env, businessLine, level, null);
        }
    }

    /** Page response shared shape: total + the requested page. */
    public record PageResult<T>(long total, long pageNo, long pageSize, List<T> records) {

        public PageResult {
            records = records == null ? List.of() : List.copyOf(records);
        }
    }

    /** Read model exposed to the web layer. */
    public record SubsystemView(
        long id,
        String name,
        String ownerId,
        String agentId,
        String status,
        String description,
        String gitUrl,
        String codingProject,
        List<String> deployEnvs,
        String businessLine,
        String level,
        Instant createdAt,
        Instant updatedAt) {
    }
}
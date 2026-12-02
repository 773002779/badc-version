package com.sf.release.application;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sf.release.application.audit.AuditCommand;
import com.sf.release.application.audit.AuditService;
import com.sf.release.common.BizError;
import com.sf.release.common.BizException;
import com.sf.release.domain.audit.AuditAction;
import com.sf.release.domain.audit.AuditObjectType;
import com.sf.release.domain.resource.BranchMode;
import com.sf.release.domain.resource.CodingTaskBinding;
import com.sf.release.domain.resource.DeployUnit;
import com.sf.release.domain.resource.EnvDe;
import com.sf.release.domain.resource.EnvKind;
import com.sf.release.domain.resource.TaskKind;
import com.sf.release.domain.resource.UnitStatus;
import com.sf.release.domain.resource.UnitType;
import com.sf.release.domain.window.WindowScope;
import com.sf.release.infra.repo.AppUserRepository;
import com.sf.release.infra.repo.CodingTaskBindingMapper;
import com.sf.release.infra.repo.DeletedUnitMapper;
import com.sf.release.infra.repo.DeployUnitLockMapper;
import com.sf.release.infra.repo.DeployUnitMapper;
import com.sf.release.infra.repo.EnvDeMapper;
import com.sf.release.infra.repo.PipelineInstanceMapper;
import com.sf.release.infra.repo.ReleaseItemMapper;
import com.sf.release.infra.repo.SubsystemMapper;
import com.sf.release.infra.repo.po.CodingTaskBindingPO;
import com.sf.release.infra.repo.po.DeletedUnitPO;
import com.sf.release.infra.repo.po.DeployUnitPO;
import com.sf.release.infra.repo.po.EnvDePO;
import com.sf.release.infra.repo.po.SubsystemPO;
import com.sf.release.infra.security.ScopeGuard;
import com.sf.release.infra.security.UserContext;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Deployment unit management: units (and second-party libraries), their CODING task
 * bindings and their environment DEs.
 *
 * <p><strong>Data scope.</strong> The unit list is filtered explicitly with
 * {@code id IN (scopeUnitIds)} for a caller with {@link com.sf.release.infra.security.CurrentUser#allUnits()}
 * {@code = false}; a caller with an empty scope sees an empty page. Unit-scoped reads and
 * writes call {@link ScopeGuard} and fail closed with {@code FORBIDDEN}. There is no
 * generic SQL rewriter in phase 1.
 *
 * <p><strong>CODING task binding.</strong> Bindings are keyed by
 * {@code (unitId, taskKind)}. {@link #bindCodingTasks} upserts the given kinds and leaves
 * the other kinds untouched, so a unit can be configured incrementally. The requirements are
 * staged: {@link #assertPublishable} needs {@code BUILD} + {@code TEST_DEPLOY}, and
 * {@link #assertProductionConfigured} needs {@code PROD_DEPLOY} + a production-family DE.
 * {@code DAILY_DEPLOY} is optional and daily releases fall back to the test deployment
 * task.
 *
 * <p><strong>Environment DE.</strong> {@code deploy_batch_no} orders DEs; the list is
 * always sorted by it so the orchestrator can deploy batches serially and stop on the
 * first failure (C14).
 */
@Service
public class UnitAppService {

    private static final int NAME_MAX_LENGTH = 128;
    private static final int DU_MAX_LENGTH = 128;
    private static final int FRAMEWORK_TEMPLATE_MAX_LENGTH = 64;
    private static final int DESCRIPTION_MAX_LENGTH = 512;
    private static final int MODULE_PATH_MAX_LENGTH = 255;
    private static final int DEPLOY_TYPE_MAX_LENGTH = 32;
    private static final int IMAGE_TYPE_MAX_LENGTH = 32;
    private static final int IMAGE_NAME_MAX_LENGTH = 255;
    private static final int MODULE_LABEL_MAX_LENGTH = 64;
    private static final int TAG_MAX_LENGTH = 64;
    private static final int TASK_ID_MAX_LENGTH = 64;
    private static final int ENV_TAG_MAX_LENGTH = 64;
    private static final int DE_NAME_MAX_LENGTH = 128;
    private static final int RESOURCE_NAME_MAX_LENGTH = 128;
    private static final int CODING_DEPLOY_TARGET_MAX_LENGTH = 128;
    private static final int ARTIFACT_COORDINATE_MAX_LENGTH = 128;
    private static final int MAX_PAGE_SIZE = 100;

    /** The documented artifact coordinate format of a LIB unit (P6-A design §4). */
    private static final Pattern ARTIFACT_COORDINATE =
        Pattern.compile("^[A-Za-z0-9._-]{1,128}$");

    /** 发起上线 only needs the build and test stages; production is checked at submit time. */
    private static final List<TaskKind> PUBLISH_REQUIRED =
        List.of(TaskKind.BUILD, TaskKind.TEST_DEPLOY);

    /** The closed unit level vocabulary (slice 4-2); null input means "inherit the subsystem". */
    private static final List<String> LEVELS = List.of("L1", "L2", "L3");

    private final DeployUnitMapper unitMapper;
    private final EnvDeMapper envDeMapper;
    private final CodingTaskBindingMapper bindingMapper;
    private final SubsystemMapper subsystemMapper;
    private final AppUserRepository appUserRepository;
    private final ObjectMapper objectMapper;
    private final AuditService audit;
    private final SubsystemAuthority authority;
    private final SubsystemLifecycleService lifecycle;
    private final WindowService windowService;
    private final PipelineInstanceMapper pipelineInstanceMapper;
    private final ReleaseItemMapper releaseItemMapper;
    private final DeployUnitLockMapper unitLockMapper;
    private final DeletedUnitMapper deletedUnitMapper;

    public UnitAppService(DeployUnitMapper unitMapper,
                          EnvDeMapper envDeMapper,
                          CodingTaskBindingMapper bindingMapper,
                          SubsystemMapper subsystemMapper,
                          AppUserRepository appUserRepository,
                          ObjectMapper objectMapper,
                          AuditService audit,
                          SubsystemAuthority authority,
                          SubsystemLifecycleService lifecycle,
                          WindowService windowService,
                          PipelineInstanceMapper pipelineInstanceMapper,
                          ReleaseItemMapper releaseItemMapper,
                          DeployUnitLockMapper unitLockMapper,
                          DeletedUnitMapper deletedUnitMapper) {
        this.unitMapper = unitMapper;
        this.envDeMapper = envDeMapper;
        this.bindingMapper = bindingMapper;
        this.subsystemMapper = subsystemMapper;
        this.appUserRepository = appUserRepository;
        this.objectMapper = objectMapper;
        this.audit = audit;
        this.authority = authority;
        this.lifecycle = lifecycle;
        this.windowService = windowService;
        this.pipelineInstanceMapper = pipelineInstanceMapper;
        this.releaseItemMapper = releaseItemMapper;
        this.unitLockMapper = unitLockMapper;
        this.deletedUnitMapper = deletedUnitMapper;
    }

    /** Creates a unit under an existing subsystem and returns its id. */
    @Transactional
    public long create(CreateCmd cmd) {
        if (cmd == null) {
            throw new BizException(BizError.PARAM_INVALID, "创建参数不能为空");
        }
        if (cmd.subsystemId() == null) {
            throw new BizException(BizError.PARAM_INVALID, "所属系统不能为空",
                Map.of("subsystemId", "不能为空"));
        }
        // Authority first: a caller who cannot manage the named system must not be able to tell an
        // existing system (40009) from a missing one (40000). Only a caller that would hold an
        // operations role — impossible unless stale matrix rows survive a deletion — reaches the
        // explicit not-found answer below.
        authority.assertCanManageUnits(cmd.subsystemId());
        SubsystemPO subsystem = subsystemMapper.selectById(cmd.subsystemId());
        if (subsystem == null) {
            throw new BizException(BizError.PARAM_INVALID, "所属系统不存在",
                Map.of("subsystemId", cmd.subsystemId()));
        }
        lifecycle.assertUnitsWritable(cmd.subsystemId());
        String name = requireName(cmd.name());
        requireNameAvailable(cmd.subsystemId(), name, null);
        UnitType type = parseEnum(UnitType.class, cmd.type(), UnitType.UNIT, "type", "类型");
        String du = optionalMaxLength(cmd.du(), DU_MAX_LENGTH, "du", "DU");
        String ownerId = requireActiveEmployee(cmd.ownerId(), "ownerId", "负责人");
        String frameworkTemplate = optionalMaxLength(
            cmd.frameworkTemplate(), FRAMEWORK_TEMPLATE_MAX_LENGTH, "frameworkTemplate", "框架模板");
        BranchMode branchMode = parseEnum(
            BranchMode.class, cmd.branchMode(), BranchMode.STANDARD, "branchMode", "分支模式");
        String description = optionalMaxLength(
            cmd.description(), DESCRIPTION_MAX_LENGTH, "description", "描述");
        String modulePath = optionalMaxLength(
            cmd.modulePath(), MODULE_PATH_MAX_LENGTH, "modulePath", "模块路径");
        String deployType = optionalMaxLength(
            cmd.deployType(), DEPLOY_TYPE_MAX_LENGTH, "deployType", "部署类型");
        String imageType = optionalMaxLength(
            cmd.imageType(), IMAGE_TYPE_MAX_LENGTH, "imageType", "镜像类型");
        String imageName = optionalMaxLength(
            cmd.imageName(), IMAGE_NAME_MAX_LENGTH, "imageName", "镜像名称");
        String module = optionalMaxLength(
            cmd.module(), MODULE_LABEL_MAX_LENGTH, "module", "模块");
        String tag = optionalMaxLength(cmd.tag(), TAG_MAX_LENGTH, "tag", "标签");
        ArtifactCoordinates coordinates = artifactCoordinates(
            type, cmd.artifactGroupId(), cmd.artifactArtifactId());

        Instant now = Instant.now();
        DeployUnit unit = new DeployUnit(null, cmd.subsystemId(), name, type, du, ownerId,
            frameworkTemplate, branchMode, UnitStatus.ACTIVE, description, modulePath,
            deployType, imageType, imageName, module, tag, coordinates.groupId(),
            coordinates.artifactId(), null, now, now);
        DeployUnitPO po = DeployUnitPO.of(unit);
        try {
            unitMapper.insert(po);
        } catch (DuplicateKeyException ex) {
            // Concurrent create won the unique-key race after our pre-check.
            throw duplicateName(name);
        }
        // The window is part of the same transaction: invalid rules/timezone roll the unit back.
        // The loaded row is passed directly, so the window write does not reload the unit.
        if (cmd.window() != null) {
            windowService.createForUnit(po, new WindowService.SaveCommand(
                WindowScope.UNIT.name(), po.getId(), cmd.window().enabled(),
                cmd.window().timezone(), cmd.window().rules(), List.of()));
        }
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("name", name);
        after.put("subsystemId", cmd.subsystemId());
        after.put("type", type.name());
        after.put("ownerId", ownerId);
        after.put("status", UnitStatus.ACTIVE.name());
        if (type == UnitType.LIB) {
            after.put("artifactGroupId", coordinates.groupId());
            after.put("artifactArtifactId", coordinates.artifactId());
        }
        audit.record(AuditCommand.of(AuditAction.RESOURCE_UPDATE, String.valueOf(po.getId()), name,
                "新增部署单元：" + name)
            .objectType(AuditObjectType.UNIT)
            .after(after)
            .scopeUnitId(po.getId())
            .scopeSubsystemId(cmd.subsystemId())
            .build());
        return po.getId();
    }

    /**
     * Full replacement of the editable fields. The subsystem link is immutable; a blank
     * status keeps the current lifecycle value.
     */
    @Transactional
    public void update(long id, UpdateCmd cmd) {
        if (cmd == null) {
            throw new BizException(BizError.PARAM_INVALID, "更新参数不能为空");
        }
        DeployUnit existing = loadScoped(id);
        requireUnitWritable(existing);
        String name = requireName(cmd.name());
        requireNameAvailable(existing.subsystemId(), name, id);
        UnitType type = parseEnum(UnitType.class, cmd.type(), existing.type(), "type", "类型");
        String du = optionalMaxLength(cmd.du(), DU_MAX_LENGTH, "du", "DU");
        String ownerId = requireActiveEmployee(cmd.ownerId(), "ownerId", "负责人");
        String frameworkTemplate = optionalMaxLength(
            cmd.frameworkTemplate(), FRAMEWORK_TEMPLATE_MAX_LENGTH, "frameworkTemplate", "框架模板");
        BranchMode branchMode = parseEnum(
            BranchMode.class, cmd.branchMode(), existing.branchMode(), "branchMode", "分支模式");
        UnitStatus status = parseEnum(
            UnitStatus.class, cmd.status(), existing.status(), "status", "状态");
        String description = optionalMaxLength(
            cmd.description(), DESCRIPTION_MAX_LENGTH, "description", "描述");
        String modulePath = optionalMaxLength(
            cmd.modulePath(), MODULE_PATH_MAX_LENGTH, "modulePath", "模块路径");
        String deployType = optionalMaxLength(
            cmd.deployType(), DEPLOY_TYPE_MAX_LENGTH, "deployType", "部署类型");
        String imageType = optionalMaxLength(
            cmd.imageType(), IMAGE_TYPE_MAX_LENGTH, "imageType", "镜像类型");
        String imageName = optionalMaxLength(
            cmd.imageName(), IMAGE_NAME_MAX_LENGTH, "imageName", "镜像名称");
        String module = optionalMaxLength(
            cmd.module(), MODULE_LABEL_MAX_LENGTH, "module", "模块");
        String tag = optionalMaxLength(cmd.tag(), TAG_MAX_LENGTH, "tag", "标签");
        ArtifactCoordinates coordinates = artifactCoordinates(
            type, cmd.artifactGroupId(), cmd.artifactArtifactId());
        String level = normalizeLevel(cmd.level());

        int rows;
        try {
            rows = unitMapper.update(null, Wrappers.<DeployUnitPO>lambdaUpdate()
                .eq(DeployUnitPO::getId, id)
                .set(DeployUnitPO::getName, name)
                .set(DeployUnitPO::getType, type.name())
                .set(DeployUnitPO::getDu, du)
                .set(DeployUnitPO::getOwnerId, ownerId)
                .set(DeployUnitPO::getFrameworkTemplate, frameworkTemplate)
                .set(DeployUnitPO::getBranchMode, branchMode.name())
                .set(DeployUnitPO::getStatus, status.name())
                .set(DeployUnitPO::getDescription, description)
                .set(DeployUnitPO::getModulePath, modulePath)
                .set(DeployUnitPO::getDeployType, deployType)
                .set(DeployUnitPO::getImageType, imageType)
                .set(DeployUnitPO::getImageName, imageName)
                .set(DeployUnitPO::getModule, module)
                .set(DeployUnitPO::getTag, tag)
                .set(DeployUnitPO::getArtifactGroupId, coordinates.groupId())
                .set(DeployUnitPO::getArtifactArtifactId, coordinates.artifactId())
                .set(DeployUnitPO::getLevel, level)
                .set(DeployUnitPO::getUpdatedAt, Instant.now()));
        } catch (DuplicateKeyException ex) {
            throw duplicateName(name);
        }
        if (rows == 0) {
            throw notFound(id);
        }
        Map<String, Object> before = new LinkedHashMap<>();
        before.put("name", existing.name());
        before.put("type", existing.type().name());
        before.put("ownerId", existing.ownerId());
        before.put("status", existing.status().name());
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("name", name);
        after.put("type", type.name());
        after.put("ownerId", ownerId);
        after.put("status", status.name());
        if (type == UnitType.LIB) {
            after.put("artifactGroupId", coordinates.groupId());
            after.put("artifactArtifactId", coordinates.artifactId());
        }
        audit.record(AuditCommand.of(AuditAction.RESOURCE_UPDATE, String.valueOf(id), name,
                "修改部署单元：" + name)
            .objectType(AuditObjectType.UNIT)
            .before(before)
            .after(after)
            .scopeUnitId(id)
            .scopeSubsystemId(existing.subsystemId())
            .build());
    }

    /**
     * Hard-deletes a deployment unit and writes its {@code deleted_unit} tombstone.
     *
     * <p><strong>Guards before the first delete.</strong> The whole sequence is one transaction and
     * every guard runs before anything is written, so a rejection leaves the unit and all of its
     * children untouched: data scope ({@link #loadScoped}), the system's four operations roles plus
     * the lifecycle state ({@link #requireUnitWritable}), then no in-flight pipeline instance, no
     * blocking 变更项 and no held unit lock (each {@link BizError#CONFLICT} 40002).
     *
     * <p><strong>Cascade.</strong> The unit's {@code env_de}, {@code coding_task_binding} and
     * {@code UNIT} release window (with its rules and exceptions) go first, then the unit row
     * itself. Release orders, items and pipeline instances are history: they are deliberately kept,
     * and the tombstone makes their {@code unit_id} keep resolving a name and a subsystem.
     *
     * <p><strong>Tombstone.</strong> Its id is the deleted unit id ({@code IdType.INPUT}); unit ids
     * are never reused, so a plain insert is correct. A concurrent delete that lost the tombstone
     * primary-key race maps to {@link BizError#CONFLICT} 40002 instead of surfacing a raw 500: the
     * transaction rolls back and nothing of the loser is written. The audit row is
     * {@code RESOURCE_DELETE} on {@code UNIT}, carrying the deleted unit's snapshot and both scope
     * columns.
     */
    @Transactional
    public void delete(long id) {
        DeployUnit unit = loadScoped(id);
        requireUnitWritable(unit);
        if (!pipelineInstanceMapper.selectActiveByUnit(id).isEmpty()) {
            throw new BizException(BizError.CONFLICT,
                "该单元有发布中的流水线，请完成或取消后再删除", Map.of("unitId", id));
        }
        if (!releaseItemMapper.selectBlockingByUnit(id).isEmpty()) {
            throw new BizException(BizError.CONFLICT,
                "该单元有未结束的变更项，请完成或取消后再删除", Map.of("unitId", id));
        }
        if (unitLockMapper.selectById(id) != null) {
            throw new BizException(BizError.CONFLICT,
                "该单元仍被发布占用，请释放后再删除", Map.of("unitId", id));
        }

        DeletedUnitPO tombstone = new DeletedUnitPO();
        tombstone.setId(id);
        tombstone.setSubsystemId(unit.subsystemId());
        tombstone.setName(unit.name());
        tombstone.setType(unit.type().name());
        tombstone.setDeletedBy(UserContext.current().userId());
        tombstone.setDeletedAt(Instant.now());
        try {
            deletedUnitMapper.insert(tombstone);
        } catch (DuplicateKeyException ex) {
            // A concurrent delete of the same unit won the race after both callers passed the
            // guards: the tombstone primary key is the unit id. Report the conflict instead of a
            // raw 500; the transaction rolls back, so this caller writes nothing.
            throw new BizException(BizError.CONFLICT, "该部署单元已被删除，请刷新后重试",
                Map.of("unitId", id));
        }

        envDeMapper.delete(Wrappers.<EnvDePO>lambdaQuery().eq(EnvDePO::getUnitId, id));
        bindingMapper.delete(Wrappers.<CodingTaskBindingPO>lambdaQuery()
            .eq(CodingTaskBindingPO::getUnitId, id));
        windowService.deleteUnitOverrideQuietly(id);
        unitMapper.deleteById(id);

        audit.record(AuditCommand.of(AuditAction.RESOURCE_DELETE, String.valueOf(id), unit.name(),
                "删除部署单元：" + unit.name())
            .objectType(AuditObjectType.UNIT)
            .before(Map.of("unitId", id, "name", unit.name(),
                "subsystemId", unit.subsystemId(), "type", unit.type().name()))
            .scopeUnitId(id)
            .scopeSubsystemId(unit.subsystemId())
            .build());
    }

    public UnitView get(long id) {
        DeployUnit unit = loadScoped(id);
        return toView(unit, subsystemLevel(unit.subsystemId()));
    }

    /**
     * Unit list. The scope filter is applied as {@code id IN (scopeUnitIds)}; an empty
     * scope yields an empty page instead of an unrestricted query (fail-closed).
     */
    public PageResult<UnitView> page(PageQuery query) {
        requirePageQuery(query, MAX_PAGE_SIZE);
        String keyword = trimToNull(query.keyword());
        // module/tag are exact-match label filters, unlike the keyword which matches the name.
        String module = trimToNull(query.module());
        String tag = trimToNull(query.tag());
        UnitType type = query.type() == null || query.type().isBlank()
            ? null
            : parseEnum(UnitType.class, query.type(), null, "type", "类型");

        var user = UserContext.current();
        if (!user.allUnits() && user.scopeUnitIds().isEmpty()) {
            return new PageResult<>(0, query.pageNo(), query.pageSize(), List.of());
        }

        LambdaQueryWrapper<DeployUnitPO> wrapper = Wrappers.<DeployUnitPO>lambdaQuery()
            .in(!user.allUnits(), DeployUnitPO::getId, user.scopeUnitIds())
            .eq(query.subsystemId() != null, DeployUnitPO::getSubsystemId, query.subsystemId())
            .eq(type != null, DeployUnitPO::getType, type == null ? null : type.name())
            .eq(module != null, DeployUnitPO::getModule, module)
            .eq(tag != null, DeployUnitPO::getTag, tag)
            .like(keyword != null, DeployUnitPO::getName, keyword)
            .orderByAsc(DeployUnitPO::getName)
            .orderByAsc(DeployUnitPO::getId);

        Page<DeployUnitPO> page = unitMapper.selectPage(
            new Page<>(query.pageNo(), query.pageSize()), wrapper);
        Map<Long, String> subsystemLevels = subsystemLevels(page.getRecords());
        List<UnitView> records = page.getRecords().stream()
            .map(po -> toView(po.toDomain(), subsystemLevels.get(po.getSubsystemId())))
            .toList();
        return new PageResult<>(page.getTotal(), page.getCurrent(), page.getSize(), records);
    }

    /**
     * Upserts the given CODING task bindings. Kinds absent from {@code bindings} stay
     * untouched, so callers may configure a unit over several requests (as the publish
     * tests do). Repeating a kind inside one request is rejected as {@code PARAM_INVALID}.
     */
    @Transactional
    public void bindCodingTasks(long unitId, List<BindingCmd> bindings) {
        // Authority first, matching create/addEnvDe: a caller without unit-maintenance rights is
        // refused 40009 even when the request body is empty.
        DeployUnit existing = loadScoped(unitId);
        requireUnitWritable(existing);

        if (bindings == null || bindings.isEmpty()) {
            throw new BizException(BizError.PARAM_INVALID, "CODING 任务绑定不能为空",
                Map.of("bindings", "不能为空"));
        }

        Map<TaskKind, BindingCmd> byKind = new EnumMap<>(TaskKind.class);
        for (BindingCmd binding : bindings) {
            if (binding == null) {
                throw new BizException(BizError.PARAM_INVALID, "CODING 任务绑定不能为空");
            }
            TaskKind kind = parseEnum(TaskKind.class, binding.taskKind(), null, "taskKind", "任务类型");
            if (kind == null) {
                throw new BizException(BizError.PARAM_INVALID, "任务类型不能为空",
                    Map.of("taskKind", "不能为空"));
            }
            String taskId = requireMaxLength(
                binding.taskId(), TASK_ID_MAX_LENGTH, "taskId", "CODING 任务 ID");
            requireValidJson(binding.paramsJson(), "paramsJson");
            if (byKind.put(kind, binding) != null) {
                throw new BizException(BizError.PARAM_INVALID, "任务类型重复绑定：" + kind,
                    Map.of("taskKind", kind.name()));
            }
        }

        for (Map.Entry<TaskKind, BindingCmd> entry : byKind.entrySet()) {
            upsertBinding(unitId, entry.getKey(), entry.getValue());
        }
    }

    /**
     * No-op when the two test-stage task kinds are bound and enabled.
     *
     * <p>Only {@code BUILD} + {@code TEST_DEPLOY} are required here: a team may exercise the
     * dev/test path before production is configured. The production half is checked by
     * {@link #assertProductionConfigured} when the release is submitted for production.
     */
    public void assertPublishable(long unitId) {
        loadScoped(unitId);
        Set<TaskKind> configured = enabledTaskKinds(unitId);
        List<String> missing = PUBLISH_REQUIRED.stream()
            .filter(kind -> !configured.contains(kind))
            .map(Enum::name)
            .toList();
        if (!missing.isEmpty()) {
            throw new BizException(BizError.UNIT_NOT_CONFIGURED,
                "部署单元未配置完整，缺少 CODING 任务：" + String.join("、", missing),
                Map.of("unitId", unitId, "missing", missing));
        }
    }

    /**
     * 提交生产 needs the production stage: the {@code PROD_DEPLOY} binding and at least one
     * production-family ({@code PROD}/{@code DR}/{@code BLUE}) DE. Missing either is 40011 so the
     * production step — and only it — points at the configuration still to be completed.
     */
    public void assertProductionConfigured(long unitId) {
        loadScoped(unitId);
        Set<TaskKind> configured = enabledTaskKinds(unitId);
        if (!configured.contains(TaskKind.PROD_DEPLOY)) {
            throw new BizException(BizError.UNIT_NOT_CONFIGURED,
                "提交生产前请先配置生产部署任务（PROD_DEPLOY）",
                Map.of("unitId", unitId, "missing", List.of("PROD_DEPLOY")));
        }
        List<EnvDe> envDes = envDeMapper.selectList(Wrappers.<EnvDePO>lambdaQuery()
                .eq(EnvDePO::getUnitId, unitId))
            .stream()
            .map(EnvDePO::toDomain)
            .toList();
        boolean hasProduction = envDes.stream()
            .anyMatch(de -> de.envKind() == EnvKind.PROD
                || de.envKind() == EnvKind.DR || de.envKind() == EnvKind.BLUE);
        if (!hasProduction) {
            throw new BizException(BizError.UNIT_NOT_CONFIGURED,
                "提交生产前请先配置生产族 DE（PROD/DR/BLUE）",
                Map.of("unitId", unitId, "missing", List.of("PROD_DE")));
        }
    }

    /**
     * Plan id to use for a daily release: the {@code DAILY_DEPLOY} binding when present,
     * otherwise the {@code TEST_DEPLOY} binding (daily reuses the test deploy task and
     * only switches the target environment). Neither configured is a unit configuration
     * error.
     */
    public String resolveDailyDeployPlan(long unitId) {
        loadScoped(unitId);
        CodingTaskBindingPO daily = findBinding(unitId, TaskKind.DAILY_DEPLOY);
        if (daily != null) {
            return daily.getTaskId();
        }
        CodingTaskBindingPO test = findBinding(unitId, TaskKind.TEST_DEPLOY);
        if (test != null) {
            return test.getTaskId();
        }
        throw new BizException(BizError.UNIT_NOT_CONFIGURED,
            "未配置日常部署任务，且测试部署任务缺失", Map.of("unitId", unitId));
    }

    /** Adds a DE to a unit; the batch number defaults to {@code 0}. */
    @Transactional
    public long addEnvDe(long unitId, EnvDeCmd cmd) {
        DeployUnit unit = loadScoped(unitId);
        requireUnitWritable(unit);
        if (unit.type() == UnitType.LIB) {
            // FR-R-03: a second-party library has no deployment or environment config.
            throw new BizException(BizError.STATE_NOT_ALLOWED, "二方库不配置部署环境",
                Map.of("unitId", unitId, "type", unit.type().name()));
        }
        if (cmd == null) {
            throw new BizException(BizError.PARAM_INVALID, "DE 参数不能为空");
        }
        EnvKind envKind = parseEnum(EnvKind.class, cmd.envKind(), null, "envKind", "环境类型");
        if (envKind == null) {
            throw new BizException(BizError.PARAM_INVALID, "环境类型不能为空",
                Map.of("envKind", "不能为空"));
        }
        String deName = requireMaxLength(
            cmd.deName(), DE_NAME_MAX_LENGTH, "deName", "DE 名称");
        String envTag = optionalMaxLength(cmd.envTag(), ENV_TAG_MAX_LENGTH, "envTag", "环境标签");
        String resourceName = optionalMaxLength(
            cmd.resourceName(), RESOURCE_NAME_MAX_LENGTH, "resourceName", "资源名");
        String codingDeployTarget = optionalMaxLength(cmd.codingDeployTarget(),
            CODING_DEPLOY_TARGET_MAX_LENGTH, "codingDeployTarget", "CODING 部署目标");
        if (cmd.deployBatchNo() < 0) {
            throw new BizException(BizError.PARAM_INVALID, "部署批次号不能为负数",
                Map.of("deployBatchNo", cmd.deployBatchNo()));
        }

        Instant now = Instant.now();
        EnvDe de = new EnvDe(null, unitId, envKind, envTag, deName, resourceName,
            codingDeployTarget, cmd.deployBatchNo(), now, now);
        EnvDePO po = EnvDePO.of(de);
        try {
            envDeMapper.insert(po);
        } catch (DuplicateKeyException ex) {
            throw new BizException(BizError.DUPLICATE_NAME, "DE 名称已存在：" + deName,
                Map.of("deName", deName));
        }
        return po.getId();
    }

    /** Read model of a unit's CODING task bindings, sorted by task kind. */
    public record CodingTaskView(String taskKind, String taskId, String paramsJson, boolean enabled) {
    }

    /**
     * Lists the unit's CODING task bindings so the settings UI can show the current mapping
     * instead of blindly overwriting it. Read-only, but scoped like every other unit read.
     */
    public List<CodingTaskView> listCodingTasks(long unitId) {
        loadScoped(unitId);
        return bindingMapper.selectList(Wrappers.<CodingTaskBindingPO>lambdaQuery()
                .eq(CodingTaskBindingPO::getUnitId, unitId)
                .orderByAsc(CodingTaskBindingPO::getTaskKind))
            .stream()
            .map(b -> new CodingTaskView(b.getTaskKind(), b.getTaskId(), b.getParamsJson(),
                Boolean.TRUE.equals(b.getEnabled())))
            .toList();
    }

    /** DEs of a unit, ordered by {@code deploy_batch_no} (the C14 serial order). */
    public List<EnvDeView> listEnvDe(long unitId) {
        loadScoped(unitId);
        return envDeMapper.selectList(Wrappers.<EnvDePO>lambdaQuery()
                .eq(EnvDePO::getUnitId, unitId)
                .orderByAsc(EnvDePO::getDeployBatchNo)
                .orderByAsc(EnvDePO::getId))
            .stream()
            .map(po -> toView(po.toDomain()))
            .toList();
    }

    private void upsertBinding(long unitId, TaskKind kind, BindingCmd binding) {
        String taskId = requireMaxLength(
            binding.taskId(), TASK_ID_MAX_LENGTH, "taskId", "CODING 任务 ID");
        String paramsJson = trimToNull(binding.paramsJson());
        Instant now = Instant.now();
        int rows = bindingMapper.update(null, Wrappers.<CodingTaskBindingPO>lambdaUpdate()
            .eq(CodingTaskBindingPO::getUnitId, unitId)
            .eq(CodingTaskBindingPO::getTaskKind, kind.name())
            .set(CodingTaskBindingPO::getTaskId, taskId)
            .set(CodingTaskBindingPO::getParamsJson, paramsJson)
            .set(CodingTaskBindingPO::getEnabled, true)
            .set(CodingTaskBindingPO::getUpdatedAt, now));
        if (rows > 0) {
            return;
        }
        CodingTaskBinding entity = new CodingTaskBinding(
            null, unitId, kind, taskId, paramsJson, true, now, now);
        try {
            bindingMapper.insert(CodingTaskBindingPO.of(entity));
        } catch (DuplicateKeyException ex) {
            // Concurrent bind inserted the same kind first; fall back to the update.
            bindingMapper.update(null, Wrappers.<CodingTaskBindingPO>lambdaUpdate()
                .eq(CodingTaskBindingPO::getUnitId, unitId)
                .eq(CodingTaskBindingPO::getTaskKind, kind.name())
                .set(CodingTaskBindingPO::getTaskId, taskId)
                .set(CodingTaskBindingPO::getParamsJson, paramsJson)
                .set(CodingTaskBindingPO::getEnabled, true)
                .set(CodingTaskBindingPO::getUpdatedAt, Instant.now()));
        }
    }

    private Set<TaskKind> enabledTaskKinds(long unitId) {
        List<CodingTaskBindingPO> bindings = bindingMapper.selectList(
            Wrappers.<CodingTaskBindingPO>lambdaQuery()
                .eq(CodingTaskBindingPO::getUnitId, unitId)
                .eq(CodingTaskBindingPO::getEnabled, true));
        Set<TaskKind> kinds = new LinkedHashSet<>();
        for (CodingTaskBindingPO binding : bindings) {
            kinds.add(TaskKind.valueOf(binding.getTaskKind()));
        }
        return kinds;
    }

    private CodingTaskBindingPO findBinding(long unitId, TaskKind kind) {
        return bindingMapper.selectOne(Wrappers.<CodingTaskBindingPO>lambdaQuery()
            .eq(CodingTaskBindingPO::getUnitId, unitId)
            .eq(CodingTaskBindingPO::getTaskKind, kind.name())
            .eq(CodingTaskBindingPO::getEnabled, true));
    }

    private DeployUnit loadScoped(long id) {
        ScopeGuard.assertUnitInScope(id);
        DeployUnitPO po = unitMapper.selectById(id);
        if (po == null) {
            throw notFound(id);
        }
        return po.toDomain();
    }

    /**
     * The write authority of a unit: one of the owning system's four operations roles, then the
     * lifecycle state. The authority check comes first so an {@code OFFLINE} system cannot hide a
     * caller who had no authority to begin with; both refuse with 40009.
     */
    private void requireUnitWritable(DeployUnit unit) {
        authority.assertCanManageUnits(unit.subsystemId());
        lifecycle.assertUnitsWritable(unit.subsystemId());
    }

    private void requireNameAvailable(long subsystemId, String name, Long excludingId) {
        LambdaQueryWrapper<DeployUnitPO> query = Wrappers.<DeployUnitPO>lambdaQuery()
            .eq(DeployUnitPO::getSubsystemId, subsystemId)
            .eq(DeployUnitPO::getName, name);
        if (excludingId != null) {
            query.ne(DeployUnitPO::getId, excludingId);
        }
        Long existing = unitMapper.selectCount(query);
        if (existing != null && existing > 0) {
            throw duplicateName(name);
        }
    }

    /**
     * Validates the artifact coordinates of a unit (P6-A design §4). A {@code LIB} must supply
     * both and each must match {@code ^[A-Za-z0-9._-]{1,128}$}; a {@code UNIT} ignores them and
     * stores {@code null}, so the deployment path is byte-for-byte unchanged.
     */
    private static ArtifactCoordinates artifactCoordinates(UnitType type, String rawGroupId,
                                                           String rawArtifactId) {
        if (type != UnitType.LIB) {
            return new ArtifactCoordinates(null, null);
        }
        return new ArtifactCoordinates(
            requireArtifactCoordinate(rawGroupId, "artifactGroupId", "制品 groupId"),
            requireArtifactCoordinate(rawArtifactId, "artifactArtifactId", "制品 artifactId"));
    }

    private static String requireArtifactCoordinate(String raw, String field, String label) {
        String value = trimToNull(raw);
        if (value == null) {
            throw new BizException(BizError.PARAM_INVALID, label + "不能为空（二方库必填）",
                Map.of(field, "不能为空"));
        }
        if (value.length() > ARTIFACT_COORDINATE_MAX_LENGTH
                || !ARTIFACT_COORDINATE.matcher(value).matches()) {
            throw new BizException(BizError.PARAM_INVALID,
                label + "只能包含字母、数字、点、下划线和连字符，长度 1-"
                    + ARTIFACT_COORDINATE_MAX_LENGTH,
                Map.of(field, value));
        }
        return value;
    }

    /** The two optional coordinates a unit command may carry; both {@code null} for a UNIT. */
    private record ArtifactCoordinates(String groupId, String artifactId) {
    }

    private void requireValidJson(String raw, String field) {
        String json = trimToNull(raw);
        if (json == null) {
            return;
        }
        try {
            objectMapper.readTree(json);
        } catch (JsonProcessingException ex) {
            throw new BizException(BizError.PARAM_INVALID, "参数模板不是合法 JSON",
                Map.of(field, json));
        }
    }

    private static void requirePageQuery(PageQuery query, int maxPageSize) {
        if (query == null) {
            throw new BizException(BizError.PARAM_INVALID, "分页参数不能为空");
        }
        if (query.pageNo() < 1) {
            throw new BizException(BizError.PARAM_INVALID, "页码必须大于 0",
                Map.of("pageNo", query.pageNo()));
        }
        if (query.pageSize() < 1 || query.pageSize() > maxPageSize) {
            throw new BizException(BizError.PARAM_INVALID,
                "每页条数必须在 1 到 " + maxPageSize + " 之间",
                Map.of("pageSize", query.pageSize()));
        }
    }

    private static String requireName(String raw) {
        return requireMaxLength(raw, NAME_MAX_LENGTH, "name", "部署单元名称");
    }

    private static String requireMaxLength(String raw, int maxLength, String field, String label) {
        String value = trimToNull(raw);
        if (value == null) {
            throw new BizException(BizError.PARAM_INVALID, label + "不能为空",
                Map.of(field, "不能为空"));
        }
        if (value.length() > maxLength) {
            throw new BizException(BizError.PARAM_INVALID,
                label + "长度不能超过 " + maxLength, Map.of(field, value));
        }
        return value;
    }

    private static String optionalMaxLength(String raw, int maxLength, String field, String label) {
        String value = trimToNull(raw);
        if (value != null && value.length() > maxLength) {
            throw new BizException(BizError.PARAM_INVALID,
                label + "长度不能超过 " + maxLength, Map.of(field, value));
        }
        return value;
    }

    private String requireActiveEmployee(String raw, String field, String label) {
        String userId = trimToNull(raw);
        if (userId == null) {
            throw new BizException(BizError.PARAM_INVALID, label + "不能为空",
                Map.of(field, "不能为空"));
        }
        if (!appUserRepository.existsActive(userId)) {
            throw new BizException(BizError.PARAM_INVALID, label + "不存在或已停用：" + userId,
                Map.of(field, userId));
        }
        return userId;
    }

    private static <E extends Enum<E>> E parseEnum(
            Class<E> type, String raw, E fallback, String field, String label) {
        String value = trimToNull(raw);
        if (value == null) {
            return fallback;
        }
        try {
            return Enum.valueOf(type, value.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new BizException(BizError.PARAM_INVALID, label + "不合法：" + raw,
                Map.of(field, raw));
        }
    }

    private static BizException duplicateName(String name) {
        return new BizException(BizError.DUPLICATE_NAME, "部署单元名称已存在：" + name,
            Map.of("name", name));
    }

    private static BizException notFound(long id) {
        return new BizException(BizError.PARAM_INVALID, "部署单元不存在", Map.of("id", id));
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * The owning subsystem's level, or {@code null} when the row is gone (a detached unit keeps
     * no effective level). The column is NOT NULL DEFAULT 'L3', so this is a legacy guard only.
     */
    private String subsystemLevel(long subsystemId) {
        SubsystemPO subsystem = subsystemMapper.selectById(subsystemId);
        return subsystem == null ? null : subsystem.getLevel();
    }

    /** The subsystem levels of the page's rows, loaded in one batch instead of per row. */
    private Map<Long, String> subsystemLevels(List<DeployUnitPO> rows) {
        Set<Long> subsystemIds = new LinkedHashSet<>();
        for (DeployUnitPO row : rows) {
            if (row.getSubsystemId() != null) {
                subsystemIds.add(row.getSubsystemId());
            }
        }
        if (subsystemIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, String> levels = new HashMap<>();
        for (SubsystemPO subsystem : subsystemMapper.selectBatchIds(subsystemIds)) {
            levels.put(subsystem.getId(), subsystem.getLevel());
        }
        return levels;
    }

    /**
     * Validates the unit level (slice 4-2): the closed {@code L1/L2/L3} vocabulary, where
     * null/blank means "inherit the owning subsystem's level" and is stored as {@code null}.
     */
    private static String normalizeLevel(String raw) {
        String level = trimToNull(raw);
        if (level == null) {
            return null;
        }
        String normalized = level.toUpperCase(Locale.ROOT);
        if (!LEVELS.contains(normalized)) {
            throw new BizException(BizError.PARAM_INVALID, "部署单元等级只能是 L1/L2/L3：" + level,
                Map.of("level", level));
        }
        return normalized;
    }

    private static UnitView toView(DeployUnit unit, String subsystemLevel) {
        String effectiveLevel = unit.level() != null ? unit.level() : subsystemLevel;
        return new UnitView(
            unit.id(), unit.subsystemId(), unit.name(), unit.type().name(), unit.du(),
            unit.ownerId(), unit.frameworkTemplate(), unit.branchMode().name(),
            unit.status().name(), unit.description(), unit.modulePath(), unit.deployType(),
            unit.imageType(), unit.imageName(), unit.module(), unit.tag(),
            unit.artifactGroupId(), unit.artifactArtifactId(),
            unit.level(), effectiveLevel,
            unit.createdAt(), unit.updatedAt());
    }

    private static EnvDeView toView(EnvDe de) {
        return new EnvDeView(
            de.id(), de.unitId(), de.envKind().name(), de.envTag(), de.deName(),
            de.resourceName(), de.codingDeployTarget(), de.deployBatchNo(),
            de.createdAt(), de.updatedAt());
    }

    /** The optional unit-scope release window carried by a create command (task 7). */
    public record UnitWindow(Boolean enabled, String timezone, List<WindowService.RuleInput> rules) {
    }

    /** Create command. The three-argument shorthand leaves the detail fields empty. */
    public record CreateCmd(
        Long subsystemId,
        String name,
        String type,
        String du,
        String ownerId,
        String frameworkTemplate,
        String branchMode,
        String description,
        String modulePath,
        String deployType,
        String imageType,
        String imageName,
        String module,
        String tag,
        String artifactGroupId,
        String artifactArtifactId,
        UnitWindow window) {

        public CreateCmd(Long subsystemId, String name, String ownerId) {
            this(subsystemId, name, null, null, ownerId, null, null, null, null, null, null,
                null, null, null, null, null, null);
        }

        /** The pre-V29 form: no artifact coordinates (a deployment unit ignores them anyway). */
        public CreateCmd(Long subsystemId, String name, String type, String du, String ownerId,
                         String frameworkTemplate, String branchMode, String description,
                         String modulePath, String deployType, String imageType, String imageName,
                         String module, String tag) {
            this(subsystemId, name, type, du, ownerId, frameworkTemplate, branchMode, description,
                modulePath, deployType, imageType, imageName, module, tag, null, null, null);
        }

        /** The V29 form: artifact coordinates but no window (window creation is task 7). */
        public CreateCmd(Long subsystemId, String name, String type, String du, String ownerId,
                         String frameworkTemplate, String branchMode, String description,
                         String modulePath, String deployType, String imageType, String imageName,
                         String module, String tag, String artifactGroupId,
                         String artifactArtifactId) {
            this(subsystemId, name, type, du, ownerId, frameworkTemplate, branchMode, description,
                modulePath, deployType, imageType, imageName, module, tag, artifactGroupId,
                artifactArtifactId, null);
        }
    }

    /**
     * Update command: full replacement of the editable fields, subsystem is immutable. A
     * null {@code level} clears the own level, so the unit inherits the subsystem's.
     */
    public record UpdateCmd(
        String name,
        String type,
        String du,
        String ownerId,
        String frameworkTemplate,
        String branchMode,
        String status,
        String description,
        String modulePath,
        String deployType,
        String imageType,
        String imageName,
        String module,
        String tag,
        String artifactGroupId,
        String artifactArtifactId,
        String level) {

        public UpdateCmd(String name, String ownerId) {
            this(name, null, null, ownerId, null, null, null, null, null, null, null, null,
                null, null, null, null, null);
        }

        /** The pre-V29 form: no artifact coordinates (a deployment unit ignores them anyway). */
        public UpdateCmd(String name, String type, String du, String ownerId,
                         String frameworkTemplate, String branchMode, String status,
                         String description, String modulePath, String deployType, String imageType,
                         String imageName, String module, String tag) {
            this(name, type, du, ownerId, frameworkTemplate, branchMode, status, description,
                modulePath, deployType, imageType, imageName, module, tag, null, null, null);
        }

        /** The pre-slice-4-2 form: no level (the unit keeps inheriting the subsystem's). */
        public UpdateCmd(String name, String type, String du, String ownerId,
                         String frameworkTemplate, String branchMode, String status,
                         String description, String modulePath, String deployType, String imageType,
                         String imageName, String module, String tag, String artifactGroupId,
                         String artifactArtifactId) {
            this(name, type, du, ownerId, frameworkTemplate, branchMode, status, description,
                modulePath, deployType, imageType, imageName, module, tag, artifactGroupId,
                artifactArtifactId, null);
        }
    }

    /** One CODING task reference; {@code paramsJson} is an optional JSON template. */
    public record BindingCmd(String taskKind, String taskId, String paramsJson) {

        public BindingCmd(String taskKind, String taskId) {
            this(taskKind, taskId, null);
        }
    }

    /** DE create command; {@code deployBatchNo} defaults to {@code 0}. */
    public record EnvDeCmd(
        String envKind,
        String envTag,
        String deName,
        String resourceName,
        String codingDeployTarget,
        int deployBatchNo) {

        public EnvDeCmd(String envKind, String deName) {
            this(envKind, null, deName, null, null, 0);
        }

        public EnvDeCmd(String envKind, String deName, int deployBatchNo) {
            this(envKind, null, deName, null, null, deployBatchNo);
        }
    }

    /**
     * Unit page request. {@code keyword} matches the name partially; {@code subsystemId},
     * {@code type}, {@code module} and {@code tag} are exact filters (the last two are
     * display labels, see {@link DeployUnit}).
     */
    public record PageQuery(int pageNo, int pageSize, String keyword, Long subsystemId,
                            String type, String module, String tag) {

        public PageQuery(int pageNo, int pageSize, String keyword, Long subsystemId, String type) {
            this(pageNo, pageSize, keyword, subsystemId, type, null, null);
        }

        public PageQuery(int pageNo, int pageSize) {
            this(pageNo, pageSize, null, null, null, null, null);
        }

        public PageQuery(int pageNo, int pageSize, String keyword) {
            this(pageNo, pageSize, keyword, null, null, null, null);
        }
    }

    /** Page response shape shared by the resource services. */
    public record PageResult<T>(long total, long pageNo, long pageSize, List<T> records) {

        public PageResult {
            records = records == null ? List.of() : List.copyOf(records);
        }
    }

    /**
     * Read model exposed to the web layer. {@code level} is the unit's own level (null when it
     * carries none); {@code effectiveLevel} is the own level or, when the unit inherits, the
     * owning subsystem's level.
     */
    public record UnitView(
        long id,
        long subsystemId,
        String name,
        String type,
        String du,
        String ownerId,
        String frameworkTemplate,
        String branchMode,
        String status,
        String description,
        String modulePath,
        String deployType,
        String imageType,
        String imageName,
        String module,
        String tag,
        String artifactGroupId,
        String artifactArtifactId,
        String level,
        String effectiveLevel,
        Instant createdAt,
        Instant updatedAt) {
    }

    /** Read model of a DE exposed to the web layer. */
    public record EnvDeView(
        long id,
        long unitId,
        String envKind,
        String envTag,
        String deName,
        String resourceName,
        String codingDeployTarget,
        int deployBatchNo,
        Instant createdAt,
        Instant updatedAt) {
    }
}
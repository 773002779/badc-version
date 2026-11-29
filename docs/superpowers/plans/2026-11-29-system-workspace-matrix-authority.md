# 系统工作台 / 职责矩阵人员权限 实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 把系统详情改造成可切换系统的工作台，把发版窗口/级别配置移入职责矩阵，并落地「主运维创建、分层直管、本人移交、通知不阻塞」的人员变更权限。

**Architecture:** 后端新增 `SubsystemAuthority` 作为按系统的权限判定单一来源（矩阵成员/上级/本人/ADMIN），矩阵写改为单角色整体替换；创建权限走平台权限点 `system:create`（V40）；通知新增 `MATRIX_CHANGED` + `SUBSYSTEM` 对象类型。前端抽出 `MatrixPanel` 组件，供系统工作台与 `/matrix` 复用；系统工作台用页内左侧分区 + 左上系统下拉。

**Tech Stack:** Java 21 / Spring Boot 3.2 / MyBatis-Plus / MySQL 8 / Flyway；Vue 3 + TypeScript + Element Plus；真实 MySQL 测试库 `release_pipeline_test`。

## Global Constraints

- 迁移只追加：本轮只新增 `V40__system_create_permission.sql`，**不得修改 V1–V39**。
- 代码注释用英文、界面文案与错误消息用中文，与现有风格一致。
- 权限拒绝用 `BizError.FORBIDDEN`（40009）；参数/成员/角色错误 40000；主运维超限 40002。
- C20（同一系统同一人不能兼研发与运维）、主运维至多 1 人、生产发布前九角色齐全三条规则不变。
- 不新增审批流/待办类型；人员变更直接生效，通知失败不影响业务。
- 每个任务结束必须：后端 `cd server && mvn -o test` 全绿；前端改动 `cd web && npm run build` 通过；只 `git add` 本任务文件后提交。
- 探针脚本运行时前后端 dev server 必须可用；截图入 `docs/design/shots/` 并 `git add -f`。
- 迁移与测试库：`mvn -o test` 使用 `release_pipeline_test`（clean-then-migrate）；不要用 dev 库跑测试。

---

### Task 1: V40 创建权限 + 创建人自动主运维 + 初始角色

**Files:**
- Create: `server/src/main/resources/db/migration/V40__system_create_permission.sql`
- Create: `server/src/main/java/com/sf/release/application/MatrixRules.java`
- Modify: `server/src/main/java/com/sf/release/common/security/Permissions.java`
- Modify: `server/src/main/java/com/sf/release/web/controller/SubsystemController.java`
- Modify: `server/src/main/java/com/sf/release/web/dto/SubsystemDtos.java`
- Modify: `server/src/main/java/com/sf/release/application/SubsystemAppService.java`
- Modify: `server/src/main/java/com/sf/release/application/SubsystemMatrixService.java`（validate 委托 MatrixRules）
- Test: `server/src/test/java/com/sf/release/resource/SystemCreateTest.java`

**Interfaces:**
- Produces: `Permissions.SYSTEM_CREATE = "system:create"`；`SubsystemAppService.CreateCmd(..., List<InitialRole> initialRoles)`；`record InitialRole(String role, String userId)`；`MatrixRules.validate(long, List<MatrixRules.Assignment>, AppUserRepository) -> List<SubsystemRolePO>`。
- Consumes: `SubsystemRole.parse`、`AppUserRepository.existsActive`、`SubsystemRoleMapper.insert`。

- [ ] **Step 1: 写迁移**

```sql
-- V40: system creation is an ops responsibility. Creation happens before a duty matrix
-- exists, so this is a platform grant, not a matrix-derived operation permission. V38 trimmed
-- only the operation grants; this one is intentionally new.
INSERT IGNORE INTO role_permission (role, perm) VALUES
  ('OPS', 'system:create'),
  ('OPS_LEAD', 'system:create');
```

- [ ] **Step 2: 加权限点**

在 `Permissions` 增加：

```java
public static final String SYSTEM_CREATE = "system:create";
```

并把 `SYSTEM_CREATE` 加入 `Permissions.ALL`。

- [ ] **Step 3: 写失败测试（真实 MySQL）**

`SystemCreateTest` 覆盖：
- OPS / OPS_LEAD 调用 `POST /subsystems` 成功（MockMvc 用 `X-User-Id`），创建人成为 `PRIMARY_OPS`；
- 无 `system:create` 的用户 403；
- 初始角色 `PM`/`DEV_LEAD`/`OPS_LEAD`/`OPS_MASTER` 落库；
- 初始角色含 `PRIMARY_OPS`/`BACKUP_OPS`/`DEV` 等非允许项 → 40000；
- 初始角色含停用/不存在用户 → 40000；
- 创建人同时被设为 `DEV_LEAD` → 40000（C20）；
- 创建人把自己设为 `OPS_LEAD`/`OPS_MASTER` → 40000（矩阵权限全局合并，禁止自我提权）；创建人设为 `PM` 允许；
- `initialRoles:[null]` → 40000「职责行不能为空」，不是 50000；
- 不传初始角色时矩阵只有创建人一行 `PRIMARY_OPS`。

测试造数参照 `SubsystemAttrsTest`（`JdbcTemplate` 清表、`app_user`/`role_permission` 造数），并给测试用户插入 `user_role('OPS_LEAD')` + `user_scope('ALL',0)`。

- [ ] **Step 4: 跑测试确认失败**

Run: `cd server && mvn -o test -Dtest=SystemCreateTest`
Expected: FAIL（接口不存在/权限点未定义）。

- [ ] **Step 5: 实现 MatrixRules**

```java
package com.sf.release.application;

/** Shared validation of a complete duty matrix; creates and role saves use the same rules. */
final class MatrixRules {
    record Assignment(SubsystemRole role, String userId) {}

    static List<SubsystemRolePO> validate(long subsystemId, List<Assignment> rows,
                                          AppUserRepository users) { /* 现有 validate 主体 */ }
}
```

把 `SubsystemMatrixService.validate` 的重复/停用/主运维/C20 逻辑移入；错误消息保持原文（现有测试断言这些消息）。

- [ ] **Step 6: 实现创建**

`CreateCmd` 保留现有 9 参构造，新增第 10 个组件 `List<InitialRole> initialRoles`，并提供 9 参重载（委托 `null`）以免 45 处测试构造调用全部改动。创建人来自 `UserContext.current().userId()`。插入 subsystem 后：

```java
List<MatrixRules.Assignment> assignments = new ArrayList<>();
String creatorId = UserContext.current().userId();
assignments.add(new MatrixRules.Assignment(SubsystemRole.PRIMARY_OPS, creatorId));
for (InitialRole r : cmd.initialRoles() == null ? List.<InitialRole>of() : cmd.initialRoles()) {
    if (r == null) throw new BizException(BizError.PARAM_INVALID, "职责行不能为空");
    SubsystemRole role = SubsystemRole.parse(r.role());
    if (!Set.of(SubsystemRole.PM, SubsystemRole.DEV_LEAD,
                SubsystemRole.OPS_LEAD, SubsystemRole.OPS_MASTER).contains(role)) {
        throw new BizException(BizError.PARAM_INVALID, "创建时不能设置该角色：" + role.label());
    }
    // 创建人已是 PRIMARY_OPS；矩阵权限全局合并，OPS_LEAD/OPS_MASTER 不得由创建人自任。
    if (Set.of(SubsystemRole.OPS_LEAD, SubsystemRole.OPS_MASTER).contains(role)
            && r.userId() != null && creatorId.equalsIgnoreCase(r.userId().trim())) {
        throw new BizException(BizError.PARAM_INVALID, "创建人不能把自己设为" + role.label());
    }
    assignments.add(new MatrixRules.Assignment(role, r.userId()));
}
MatrixRules.validate(po.getId(), assignments, appUserRepository).forEach(roleMapper::insert);
```

`SubsystemAppService` 注入 `SubsystemRoleMapper`。审计 `after` 增加 `initialRoles`。

测试影响：`SubsystemAttrsTest`、`SubsystemServiceTest`、`LibCoordinatesTest`、`CodingJobQueryTest`、`UnitServiceTest`、`UnitLevelTest` 直接在 `@BeforeEach` 里 `TestUserContext.as(OWNER, Set.of(), Set.of())`、`@AfterEach` 里 `TestUserContext.clear()`，否则 `UserContext.current()` 抛 40009。

- [ ] **Step 7: DTO/Controller**

`CreateSubsystemRequest` 增加 `List<InitialRoleRequest> initialRoles`，`InitialRoleRequest(String role, String userId)`；`SubsystemController.create` 增加 `@RequirePerm(Permissions.SYSTEM_CREATE)` 并映射。

- [ ] **Step 8: 跑测试**

Run: `cd server && mvn -o test -Dtest=SystemCreateTest`
Expected: PASS。再跑 `cd server && mvn -o test` 全绿（含改写的旧 create 测试）。

- [ ] **Step 9: 提交**

```bash
git add server/src/main/resources/db/migration/V40__system_create_permission.sql \
  server/src/main/java/com/sf/release/application/MatrixRules.java \
  server/src/main/java/com/sf/release/application/SubsystemAppService.java \
  server/src/main/java/com/sf/release/application/SubsystemMatrixService.java \
  server/src/main/java/com/sf/release/common/security/Permissions.java \
  server/src/main/java/com/sf/release/web/controller/SubsystemController.java \
  server/src/main/java/com/sf/release/web/dto/SubsystemDtos.java \
  server/src/test/java/com/sf/release/resource/SystemCreateTest.java
git commit -m "feat: ops-owned system creation with initial duty roles"
```

---

### Task 2: SubsystemAuthority + capabilities + 无单元系统可读矩阵

**Files:**
- Create: `server/src/main/java/com/sf/release/application/SubsystemAuthority.java`
- Modify: `server/src/main/java/com/sf/release/web/controller/SubsystemController.java`
- Modify: `server/src/main/java/com/sf/release/application/SubsystemMatrixService.java`（view 读取规则）
- Test: `server/src/test/java/com/sf/release/matrix/SubsystemAuthorityTest.java`

**Interfaces:**
- Produces:
  - `enum RoleMode { FULL, SELF, READ }`
  - `record CapabilitiesView(List<String> editableRoles, List<String> selfRoles,
      boolean canEditBaseInfo, boolean canEditLevel, boolean canEditWindow, boolean admin)`
  - `SubsystemAuthority.capabilities(long subsystemId)`
  - `SubsystemAuthority.mode(long subsystemId, SubsystemRole role)`
  - `SubsystemAuthority.assertCanRead(long subsystemId)`
  - `SubsystemAuthority.assertCanEditBaseInfo(long subsystemId)`
  - `SubsystemAuthority.assertCanEditLevel(long subsystemId)`
- Consumes: `SubsystemRoleMapper.selectBySubsystem`、`DeployUnitMapper`、`UserContext.current()`。

- [ ] **Step 1: 写失败测试**

`SubsystemAuthorityTest`（SpringBootTest + JdbcTemplate 造数）：
- 主运维可 `FULL` 改 PM/DEV_LEAD/OPS_LEAD；不可改 DEV/TEST/OPS_MASTER；
- 运维部门经理可 `FULL` 改 OPS_MASTER；运维组长可 `FULL` 改主/备运维；研发负责人可 `FULL` 改产品/研发/测试；
- 本人持有 DEV → `SELF`；非成员 → `READ`；
- ADMIN → 所有角色 `FULL`、`admin=true`；
- 无部署单元的系统：主运维 `assertCanRead` 通过；
- 无关系用户 `assertCanRead` → 40009；
- capabilities 的 `canEditBaseInfo`（主运维/运维组长）、`canEditLevel`（运维组长）、`canEditWindow`（`window:manage`）正确。

- [ ] **Step 2: 跑测试确认失败**

Run: `cd server && mvn -o test -Dtest=SubsystemAuthorityTest`
Expected: FAIL（类不存在）。

- [ ] **Step 3: 实现 SubsystemAuthority**

```java
@Service
public class SubsystemAuthority {
    public enum RoleMode { FULL, SELF, READ }

    private static final Map<SubsystemRole, Set<SubsystemRole>> MANAGERS = Map.of(
        SubsystemRole.PM,          Set.of(SubsystemRole.PRIMARY_OPS),
        SubsystemRole.DEV_LEAD,    Set.of(SubsystemRole.PRIMARY_OPS),
        SubsystemRole.OPS_LEAD,    Set.of(SubsystemRole.PRIMARY_OPS),
        SubsystemRole.OPS_MASTER,  Set.of(SubsystemRole.OPS_LEAD),
        SubsystemRole.PRIMARY_OPS, Set.of(SubsystemRole.OPS_MASTER),
        SubsystemRole.BACKUP_OPS,  Set.of(SubsystemRole.OPS_MASTER),
        SubsystemRole.PRODUCT,     Set.of(SubsystemRole.DEV_LEAD),
        SubsystemRole.DEV,         Set.of(SubsystemRole.DEV_LEAD),
        SubsystemRole.TEST,        Set.of(SubsystemRole.DEV_LEAD));

    public RoleMode mode(long subsystemId, SubsystemRole role) {
        CurrentUser me = UserContext.current();
        Set<SubsystemRole> held = heldRoles(subsystemId, me.userId());
        if (me.hasRole(Roles.ADMIN) || !Collections.disjoint(held, MANAGERS.get(role))) return RoleMode.FULL;
        return held.contains(role) ? RoleMode.SELF : RoleMode.READ;
    }

    public void assertCanRead(long subsystemId) {
        CurrentUser me = UserContext.current();
        if (me.allUnits() || !heldRoles(subsystemId, me.userId()).isEmpty()) return;
        boolean unitInScope = unitMapper.selectList(Wrappers.<DeployUnitPO>lambdaQuery()
                .select(DeployUnitPO::getId)
                .eq(DeployUnitPO::getSubsystemId, subsystemId))
            .stream().anyMatch(unit -> me.scopeUnitIds().contains(unit.getId()));
        if (unitInScope) return;
        throw forbidden("无权访问该系统的职责矩阵", subsystemId);
    }

    public void assertCanEditBaseInfo(long subsystemId) {
        // Spec: ADMIN only backstops matrix personnel; base info is PRIMARY_OPS/OPS_MASTER.
        Set<SubsystemRole> held = heldRoles(subsystemId, UserContext.current().userId());
        if (held.contains(SubsystemRole.PRIMARY_OPS) || held.contains(SubsystemRole.OPS_MASTER)) return;
        throw forbidden("无权编辑该系统的基本信息", subsystemId);
    }

    public void assertCanEditLevel(long subsystemId) { /* OPS_MASTER only */ }

    public CapabilitiesView capabilities(long subsystemId) { /* 按 mode 汇总 */ }
}
```

`heldRoles` 每次 `selectBySubsystem` 后过滤 `user_id`；`assertCanRead` 的单元范围判断直接用 `DeployUnitMapper.selectList(eq subsystemId).stream().anyMatch(unit -> me.scopeUnitIds().contains(id))`。

- [ ] **Step 4: 接 controller**

`SubsystemController` 注入 `SubsystemAuthority`：

```java
@GetMapping("/{id}/capabilities")
public ApiResponse<CapabilitiesView> capabilities(@PathVariable long id) {
    return ApiResponse.ok(authority.capabilities(id));
}
```

`SubsystemMatrixService.view` 把 `assertInScope(subsystemId)` 换成 `authority.assertCanRead(subsystemId)`；`assertInScope` 保留给其它路径或删除。

- [ ] **Step 5: 跑测试**

Run: `cd server && mvn -o test -Dtest=SubsystemAuthorityTest`
Expected: PASS。再跑 `cd server && mvn -o test` 全绿。

- [ ] **Step 6: 提交**

```bash
git add server/src/main/java/com/sf/release/application/SubsystemAuthority.java \
  server/src/main/java/com/sf/release/application/SubsystemMatrixService.java \
  server/src/main/java/com/sf/release/web/controller/SubsystemController.java \
  server/src/test/java/com/sf/release/matrix/SubsystemAuthorityTest.java
git commit -m "feat: per-subsystem matrix authority and capabilities"
```

---

### Task 3: 单角色矩阵保存 + 本人移交 + 通知 + 审计

**Files:**
- Modify: `server/src/main/java/com/sf/release/application/SubsystemMatrixService.java`
- Modify: `server/src/main/java/com/sf/release/web/controller/MatrixController.java`
- Modify: `server/src/main/java/com/sf/release/web/dto/MatrixDtos.java`
- Modify: `server/src/main/java/com/sf/release/domain/notification/NotificationEventKey.java`
- Modify: `server/src/main/java/com/sf/release/domain/notification/NotificationObjectType.java`
- Modify: `server/src/main/java/com/sf/release/application/notification/NotificationAudiences.java`
- Test: `server/src/test/java/com/sf/release/matrix/MatrixRoleSaveTest.java`

**Interfaces:**
- Produces:
  - `SubsystemMatrixService.saveRole(long subsystemId, SubsystemRole role, List<String> userIds)`
  - `PUT /api/v1/matrix/{subsystemId}/roles/{role}` body `{"userIds":[...]}`
  - `NotificationEventKey.MATRIX_CHANGED`、`NotificationObjectType.SUBSYSTEM`、`NotificationAudiences.users(Collection<String>)`
- Consumes: `SubsystemAuthority`（Task 2）、`MatrixRules`（Task 1）、`NotificationService.notify`。

- [ ] **Step 1: 写失败测试**

`MatrixRoleSaveTest`：
- 每个上级对目标角色保存成功，保存后其他角色行不变；
- 无关用户保存 → 40009；
- 本人移交：`[self, other]` 目标角色，提交 `[other, newcomer]` 成功（self 移除、other 保留、newcomer 新增）；
- 本人提交 `[self]`（保留自己）→ 40000；提交 `[newcomer]`（移除了 other）→ 40000；
- FULL 的上级/ADMIN 把自己新增到未持有的角色 → 40000；新增他人仍成功；本人已在角色中时保留自己允许；
- 变更后主运维 >1 → 40002；C20 冲突 → 40000；停用/不存在用户 → 40000；
- 集合未变化：无审计、无通知；
- 变更后 `notification` 表收件人 = `(before ∪ after) - actor`，`event_key=MATRIX_CHANGED`、`object_type=SUBSYSTEM`；
- 审计 before/after 只含该角色。

- [ ] **Step 2: 跑测试确认失败**

Run: `cd server && mvn -o test -Dtest=MatrixRoleSaveTest`
Expected: FAIL（方法/端点不存在）。

- [ ] **Step 3: 实现 saveRole**

```java
@Transactional
public List<MatrixRow> saveRole(long subsystemId, SubsystemRole role, List<String> userIds) {
    SubsystemPO subsystem = requireSubsystem(subsystemId);
    if (userIds == null) throw new BizException(BizError.PARAM_INVALID, "userIds 不能为空；如需清空请传空数组");
    SubsystemAuthority.RoleMode mode = authority.mode(subsystemId, role);
    if (mode == SubsystemAuthority.RoleMode.READ) throw forbiddenRole(subsystemId, role);

    List<SubsystemRolePO> current = roleMapper.selectBySubsystem(subsystemId);
    Set<String> before = userIdsOf(current, role);
    Set<String> requested = normalize(userIds);
    String me = UserContext.current().userId();
    if (mode == SubsystemAuthority.RoleMode.SELF) {
        if (!before.contains(me)) throw forbiddenRole(subsystemId, role);
        Set<String> others = new HashSet<>(before); others.remove(me);
        if (!requested.containsAll(others)) throw new BizException(BizError.PARAM_INVALID,
            "本人移交只能移除自己，不能移除其他现任成员");
        if (requested.contains(me)) throw new BizException(BizError.PARAM_INVALID,
            "本人移交需将自己移出该角色");
    }
    // 矩阵权限在认证层全局合并：FULL 也不能把自己新增到未持有的角色，否则自我提权。
    if (mode == SubsystemAuthority.RoleMode.FULL
            && !before.contains(me) && requested.contains(me)) {
        throw new BizException(BizError.PARAM_INVALID, "不能把自己新增到该角色；本人只能走移交");
    }

    List<MatrixRules.Assignment> next = new ArrayList<>();
    for (SubsystemRolePO po : current) {
        if (!role.name().equalsIgnoreCase(po.getRole())) next.add(new MatrixRules.Assignment(SubsystemRole.parse(po.getRole()), po.getUserId()));
    }
    requested.forEach(userId -> next.add(new MatrixRules.Assignment(role, userId)));
    List<SubsystemRolePO> replacements = MatrixRules.validate(subsystemId, next, users);

    if (before.equals(requested)) return matrixRows(subsystemId); // no-op: no audit/notification

    roleMapper.delete(Wrappers.<SubsystemRolePO>lambdaQuery()
        .eq(SubsystemRolePO::getSubsystemId, subsystemId)
        .eq(SubsystemRolePO::getRole, role.name()));
    replacements.stream().filter(po -> role.name().equalsIgnoreCase(po.getRole())).forEach(roleMapper::insert);

    audit.record(... "更新职责矩阵：" + subsystem.getName() + " / " + role.label()
        .before(Map.of("role", role.name(), "userIds", before))
        .after(Map.of("role", role.name(), "userIds", requested)) ...);
    notifyRoleChange(subsystem, role, before, requested);
    return matrixRows(subsystemId);
}
```

`normalize` 去空白、按小写去重但保留原工号；`notifyRoleChange` 计算 `(before ∪ after) - actor`，调用 `notificationService.notify(new NotificationCommand(MATRIX_CHANGED, String.valueOf(subsystemId), subsystem.getName(), title, body, role + ":" + System.currentTimeMillis(), NotificationAudiences.users(targets)))`。

- [ ] **Step 4: 实现批量保存的通知**

`save`（整体替换）保留 `@RequirePerm(SETTING_MANAGE)` 语义：删除后重插，但审计/通知按每个角色 diff 处理；为每个变化的角色写一条审计和一条通知。

- [ ] **Step 5: 通知枚举/受众**

```java
MATRIX_CHANGED("职责矩阵变更", NotificationObjectType.SUBSYSTEM)
```

`NotificationAudiences` 新增：

```java
public static NotificationAudience users(Collection<String> userIds) {
    List<String> ids = userIds == null ? List.of() : userIds.stream()
        .filter(id -> id != null && !id.isBlank()).distinct().toList();
    return (resolver, baseBody) -> ids.stream().map(id -> new NotificationTarget(id, null)).toList();
}
```

`NotificationObjectType` 增加 `SUBSYSTEM`。

- [ ] **Step 6: Controller/DTO**

`MatrixDtos` 增加 `record SaveRoleRequest(List<String> userIds)`；`MatrixController` 增加：

```java
@PutMapping("/{subsystemId}/roles/{role}")
public ApiResponse<List<MatrixRow>> saveRole(@PathVariable long subsystemId,
                                             @PathVariable String role,
                                             @RequestBody(required = false) SaveRoleRequest request) {
    if (request == null || request.userIds() == null) throw new BizException(BizError.PARAM_INVALID, "userIds 不能为空");
    return ApiResponse.ok(matrixService.saveRole(subsystemId, SubsystemRole.parse(role), request.userIds()));
}
```

不加 `@RequirePerm`：权限由 service 的 `SubsystemAuthority` 判定。

- [ ] **Step 7: 跑测试 + 全量**

Run: `cd server && mvn -o test -Dtest=MatrixRoleSaveTest`
Expected: PASS。然后 `mvn -o test` 全绿；如整体保存测试因通知/审计变化失败，按本任务语义更新断言。

- [ ] **Step 8: 提交**

```bash
git add server/src/main/java/com/sf/release/application/SubsystemMatrixService.java \
  server/src/main/java/com/sf/release/web/controller/MatrixController.java \
  server/src/main/java/com/sf/release/web/dto/MatrixDtos.java \
  server/src/main/java/com/sf/release/domain/notification/NotificationEventKey.java \
  server/src/main/java/com/sf/release/domain/notification/NotificationObjectType.java \
  server/src/main/java/com/sf/release/application/notification/NotificationAudiences.java \
  server/src/test/java/com/sf/release/matrix/MatrixRoleSaveTest.java
git commit -m "feat: per-role matrix save with handover rules, audit and notifications"
```

---

### Task 4: 级别接口 + 基础信息权限 + 窗口无单元规则

**Files:**
- Modify: `server/src/main/java/com/sf/release/web/controller/SubsystemController.java`
- Modify: `server/src/main/java/com/sf/release/application/SubsystemAppService.java`
- Modify: `server/src/main/java/com/sf/release/web/dto/SubsystemDtos.java`
- Modify: `server/src/main/java/com/sf/release/application/WindowService.java`
- Test: `server/src/test/java/com/sf/release/resource/SubsystemLevelTest.java`
- Test: `server/src/test/java/com/sf/release/resource/SubsystemUpdateAuthorityTest.java`
- Test: `server/src/test/java/com/sf/release/window/WindowUnitlessSystemTest.java`

**Interfaces:**
- Produces: `PUT /api/v1/subsystems/{id}/level` body `{"level":"L2"}`；`SubsystemAppService.updateLevel(long, String)`；`UpdateCmd` 不再含 `level`。
- Consumes: `SubsystemAuthority`、`AuditService`。

- [ ] **Step 1: 写失败测试**

- `SubsystemLevelTest`：运维组长可改本系统级别并落库/审计；主运维改级别 40009；跨系统运维组长（无范围、无本系统角色）40009；`L4` 40000；ADMIN 改级别 40009（spec：ADMIN 只在矩阵人员兜底）。
- `SubsystemUpdateAuthorityTest`：主运维/运维组长可 `PUT /subsystems/{id}`；无关用户 40009；ADMIN 40009；请求体不再有 `level`，更新不改变级别。
- `WindowUnitlessSystemTest`：新建无单元系统，主运维之外由运维组长（本系统矩阵）保存系统窗口成功；无关者 40009。

- [ ] **Step 2: 跑测试确认失败**

Run: `cd server && mvn -o test -Dtest='SubsystemLevelTest,SubsystemUpdateAuthorityTest,WindowUnitlessSystemTest'`
Expected: FAIL。

- [ ] **Step 3: 移除 UpdateCmd 的 level**

`SubsystemAppService.UpdateCmd` 删除 `level` 字段；`update` 不再改 `level`；`UpdateSubsystemRequest` 删除 level；`SubsystemController.update` 删除对应实参。更新 `SubsystemAttrsTest.update_fully_replaces_the_three_attrs`：级别改用 `updateLevel` 或断言保持不变。

- [ ] **Step 4: 加 updateLevel**

```java
@Transactional
public void updateLevel(long id, String level) {
    Subsystem existing = load(id);
    String normalized = requireLevel(level);   // L1/L2/L3，大写；非法 40000
    if (normalized.equals(existing.level())) return;
    subsystemMapper.update(null, Wrappers.<SubsystemPO>lambdaUpdate()
        .eq(SubsystemPO::getId, id)
        .set(SubsystemPO::getLevel, normalized)
        .set(SubsystemPO::getUpdatedAt, Instant.now()));
    audit.record(... before level / after level ...);
}
```

Controller：

```java
@PutMapping("/{id}/level")
public ApiResponse<Void> level(@PathVariable long id, @Valid @RequestBody UpdateLevelRequest request) {
    authority.assertCanEditLevel(id);
    subsystemAppService.updateLevel(id, request.level());
    return ApiResponse.ok(null);
}
```

- [ ] **Step 5: 基础信息权限**

`SubsystemController.update` 删除 `@RequirePerm(Permissions.SETTING_MANAGE)`，方法体首行 `authority.assertCanEditBaseInfo(id);`。保留 `get` 公开读取。

- [ ] **Step 6: 窗口无单元规则**

`WindowService.assertSaveInScope` 的 SUBSYSTEM 分支：

```java
if (authority.isOpsMaster(scopeId)) return;
ScopeGuard.assertSubsystemInScope(scopeId, unitIdsOfSubsystem(scopeId));
```

`SubsystemAuthority` 增加 `boolean isOpsMaster(long subsystemId)` 与 `boolean isAdmin()`。UNIT 分支不变。

- [ ] **Step 7: 跑测试 + 全量**

Run: `cd server && mvn -o test -Dtest='SubsystemLevelTest,SubsystemUpdateAuthorityTest,WindowUnitlessSystemTest'`
Expected: PASS。再 `mvn -o test` 全绿。

- [ ] **Step 8: 提交**

```bash
git add server/src/main/java/com/sf/release/web/controller/SubsystemController.java \
  server/src/main/java/com/sf/release/application/SubsystemAppService.java \
  server/src/main/java/com/sf/release/web/dto/SubsystemDtos.java \
  server/src/main/java/com/sf/release/application/WindowService.java \
  server/src/main/java/com/sf/release/application/SubsystemAuthority.java \
  server/src/test/java/com/sf/release/resource/SubsystemLevelTest.java \
  server/src/test/java/com/sf/release/resource/SubsystemUpdateAuthorityTest.java \
  server/src/test/java/com/sf/release/window/WindowUnitlessSystemTest.java
git commit -m "feat: matrix-owned level and base-info authority"
```

---

### Task 5: 系统工作台壳 + 概览/发版信息 + 研发协同源 + 部署状态

**Files:**
- Modify: `web/src/views/SubsystemDetailView.vue`（整体重构）
- Modify: `web/src/api/index.ts`
- Modify: `web/src/api/types.ts`
- Test: `npm run build` + 后续探针

**Interfaces:**
- Consumes: `getSubsystem`、`getCapabilities`、`listUnits`、`getUnitReleaseSummary`、`checkWindow`、`listFreezes`、`listReleases`、`getMatrix`、`updateSubsystem`、字典接口。
- Produces: 工作台默认 `?section=overview`；系统下拉切换；`section` 取值 `overview|resources|units|matrix|status`。

- [ ] **Step 1: 加 API/types**

```ts
export interface CapabilitiesView {
  editableRoles: string[]
  selfRoles: string[]
  canEditBaseInfo: boolean
  canEditLevel: boolean
  canEditWindow: boolean
  admin: boolean
}
export const getCapabilities = (id: number) => api<CapabilitiesView>(`/subsystems/${id}/capabilities`)
export const saveLevel = (id: number, level: string) =>
  api<void>(`/subsystems/${id}/level`, { method: 'PUT', body: JSON.stringify({ level }) })
export const saveMatrixRole = (subsystemId: number, role: string, userIds: string[]) =>
  api<MatrixRow[]>(`/api/v1/matrix/${subsystemId}/roles/${role}`, {
    method: 'PUT', body: JSON.stringify({ userIds })
  })
```

- [ ] **Step 2: 重写系统详情为工作台**

结构：
- `PageHeader` 左侧自定义：`el-select` 系统切换器（`filterable remote`，`listSubsystems({pageNo:1,pageSize:100,keyword})`，变更时 `router.replace({path:'/subsystems/'+id, query:{section}})`）。
- 头部右侧：负责人/代理/级别徽标 + 刷新；级别徽标 `title="在职责矩阵中配置"`。
- 左侧 `el-menu`（vertical）五项：概览/研发协同源/部署单元/职责矩阵/部署状态；`section` 与 query 双向同步。
- 概览：系统摘要 + 发版信息 + 矩阵缺位。
  - 窗口：`checkWindow({subsystemId:id})`，展示 `configured/inWindow/next`。
  - 封板：`listFreezes({active:true})` 过滤 `scope==='GLOBAL' || subsystemId===id`。
  - 最近发布：`listReleases({systemId:id,size:5})` 表格。
  - 缺位：`getMatrix(id)` 对照九角色（主/备合并为运维两项分别判断）。
- 研发协同源：Git/Coding/部署环境/业务线/描述；`caps.canEditBaseInfo` 显示编辑；属性弹窗**删除级别字段**。
- 部署单元：把现有单元表格/创建弹窗原样搬入。
- 部署状态：`listUnits({subsystemId:id,pageNo:1,pageSize:100})`，再以并发 4 调 `getUnitReleaseSummary`（照 `UnitListView.vue:50-65` 的并发写法）。
- 矩阵分区先渲染只读矩阵表格（`getMatrix` 的九角色 chips，运维主/备两行），保证本任务可独立构建；Task 6 再替换为 `MatrixPanel`。

- [ ] **Step 3: 构建**

Run: `cd web && npm run build`
Expected: PASS（vue-tsc + vite）。

- [ ] **Step 4: 提交**

```bash
git add web/src/views/SubsystemDetailView.vue web/src/api/index.ts web/src/api/types.ts
git commit -m "feat: system workspace shell with release overview"
```

---

### Task 6: MatrixPanel 组件 + 工作台矩阵分区 + /matrix 改造

**Files:**
- Create: `web/src/components/MatrixPanel.vue`
- Modify: `web/src/views/SubsystemDetailView.vue`
- Modify: `web/src/views/MatrixView.vue`
- Modify: `web/src/components/WindowPanel.vue`（如需只读/权限参数）
- Test: `npm run build`

**Interfaces:**
- Produces: `<MatrixPanel :subsystem-id="id" :caps="caps" compact />`；内部按 caps 渲染 `full/self/read` 三态。
- Consumes: `getMatrix`、`saveMatrixRole`、`getCapabilities`、`saveLevel`、`WindowPanel`、`searchUsers`。

- [ ] **Step 1: 抽组件**

`MatrixPanel.vue`：
- props `subsystemId:number`、`caps:CapabilitiesView`、`compact?:boolean`。
- 加载 `getMatrix`；按 `SubsystemRole` 九项顺序分组；`运维` 组内分主/备两个子角色。
- 每个底层角色：
  - `caps.editableRoles.includes(role)` → `full`：chips 可删、picker 可加、`保存` 调 `saveMatrixRole`；
  - `caps.selfRoles.includes(role)` → `self`：chips 只读 + `移交` 按钮（选择新成员后提交 `others + picked`，确认框提示「变更立即生效，并通知当前成员」）；
  - 否则 `read`：chips + 文案「需要<上级角色>维护」。
- 顶部系统发布配置（仅非 compact 或始终显示）：级别 `el-select` + 保存（`caps.canEditLevel`）；`WindowPanel scope="SUBSYSTEM" :scope-id="subsystemId"`（`caps.canEditWindow` 控制只读）。
- 保存后 `emit('changed')` 并重新 `getMatrix` + `getCapabilities`。

- [ ] **Step 2: 工作台接入**

`SubsystemDetailView` 的职责矩阵分区渲染 `<MatrixPanel :subsystem-id="id" :caps="caps" @changed="reloadCapsAndOverview" />`；删除旧的只读矩阵块与 `WindowPanel`。

- [ ] **Step 3: /matrix 改造**

`MatrixView` 按系统 Tab 使用 `<MatrixPanel :subsystem-id="selected" :caps="caps" />`；删除自身的整体保存逻辑与九角色草稿；保留按人 Tab。系统选择后调 `getCapabilities`。

- [ ] **Step 4: 构建**

Run: `cd web && npm run build`
Expected: PASS。

- [ ] **Step 5: 提交**

```bash
git add web/src/components/MatrixPanel.vue web/src/views/SubsystemDetailView.vue \
  web/src/views/MatrixView.vue web/src/components/WindowPanel.vue
git commit -m "feat: matrix panel with authority modes and system config"
```

---

### Task 7: 系统列表创建入口 + 初始角色 + 通知点击

**Files:**
- Modify: `web/src/views/SubsystemListView.vue`
- Modify: `web/src/utils/notification.ts`
- Modify: `web/src/views/NotificationsView.vue`（如 objectType 类型需扩展）
- Modify: `web/src/api/types.ts`（`CreateSubsystemBody` 加 `initialRoles`；NotificationView objectType 联合类型）

**Interfaces:**
- Consumes: `me.perms.includes('system:create')`、`searchUsers`、`createSubsystem`。
- Produces: 创建成功后 `router.push('/subsystems/'+id+'?section=overview')`；`SUBSYSTEM` 通知跳转。

- [ ] **Step 1: 列表创建**

- `新建系统` 显示条件改为 `system:create`。
- 创建弹窗增加「初始职责（选填）」四项：项管/研发负责人/运维部门经理/运维组长，各自 `el-select multiple filterable remote` 调 `searchUsers`。
- 提交 body 增加 `initialRoles: [{role,userId}]`；创建成功跳工作台。

- [ ] **Step 2: 通知点击**

`notificationTarget` 增加：

```ts
case 'SUBSYSTEM':
  return n.objectId ? `/subsystems/${n.objectId}?section=matrix` : null
```

同步 `NotificationView.objectType` 的联合类型（若为字面量联合）。

- [ ] **Step 3: 构建 + 提交**

Run: `cd web && npm run build`
Expected: PASS。

```bash
git add web/src/views/SubsystemListView.vue web/src/utils/notification.ts \
  web/src/views/NotificationsView.vue web/src/api/types.ts
git commit -m "feat: create systems with initial roles and route matrix notifications"
```

---

### Task 8: 探针与截图

**Files:**
- Modify: `scripts/verify-matrix-ui.mjs`
- Modify: `scripts/verify-attrs-ui.mjs`
- Modify: `scripts/verify-window-ui.mjs`
- Create: `scripts/verify-system-workspace-ui.mjs`
- Create: `scripts/demo-workspace.sql`（两个系统 `WS-ALPHA` / `WS-BETA`，用户 `ws-primary` / `ws-dev-lead` / `ws-ops-master` / `ws-dev`，含矩阵行与 `user_scope ALL`，供切系统与权限态探针）
- Modify: `scripts/verify-p1b-ui.mjs` / `verify-p3-ui.mjs`（系统详情布局改版后必须修正受影响的选择器）

**Interfaces:**
- 探针统一从 `%TEMP%\rp-shot-tools` 运行，`node scripts/xxx.mjs`，双主题截图到 `docs/design/shots/`。

- [ ] **Step 1: 更新旧探针**

- `verify-attrs-ui`：级别从编辑弹窗移除；改为在 `/matrix` 系统配置区或工作台矩阵分区验证。
- `verify-window-ui`：系统窗口保存入口从系统详情移到矩阵分区；单元窗口不变。
- `verify-matrix-ui`：按角色保存、三态（full/self/read）、运维主/备合并、通知/审计断言（通过接口）。
- `verify-p1b/p3`：修正系统详情选择器。

- [ ] **Step 2: 新工作台探针**

`verify-system-workspace-ui.mjs` 断言：
- 左上下拉切换系统后 URL/标题变化；
- 五个分区可切换，概览含窗口/封板/最近发布；
- 主运维登录：可见编辑基础信息、矩阵 full 角色；无 `level:manage` 时级别只读；
- 运维组长登录：级别/窗口可编辑；
- 研发负责人登录：只能改产品/研发/测试；
- 研发登录：只出现「移交」；
- 0 console error，双主题截图 `workspace-{light,dark}.png`、`matrix-authority-{light,dark}.png`。

- [ ] **Step 3: 运行**

Run: `node scripts/verify-system-workspace-ui.mjs`（起 8080/5173 dev server 后）
Expected: 全部断言通过，0 console error。

- [ ] **Step 4: 提交**

```bash
git add scripts/verify-matrix-ui.mjs scripts/verify-attrs-ui.mjs scripts/verify-window-ui.mjs \
  scripts/verify-system-workspace-ui.mjs scripts/demo-workspace.sql \
  scripts/verify-p1b-ui.mjs scripts/verify-p3-ui.mjs
git add -f docs/design/shots/workspace-light.png docs/design/shots/workspace-dark.png \
  docs/design/shots/matrix-authority-light.png docs/design/shots/matrix-authority-dark.png
git commit -m "test: workspace and matrix authority UI probes"
```

---

### Task 9: 文档收口

**Files:**
- Modify: `docs/tech-design/发版流水线-技术方案-v1.0.md`
- Modify: `docs/design/frontend-p1-design.md`
- Modify: `docs/requirements/未实现清单.md`
- Modify: `docs/superpowers/plans/2026-11-21-p1-execution-ledger.md`

- [ ] **Step 1: 技术方案**

新增 §8.28（系统工作台与矩阵人员权限）、§12.2.22（capabilities/level/单角色矩阵接口）、V40 说明；更新权限表与 C20 表述。

- [ ] **Step 2: 前端设计**

新增 §32：工作台分区、系统切换器、MatrixPanel 三态、运维主/备合并、发版信息块；更新窗口/级别入口的旧描述。

- [ ] **Step 3: 未实现清单 + 台账**

登记本轮完成项与残留（单元创建仍 ADMIN、通知不阻塞、N+1 summary）；台账追加本轮记录。

- [ ] **Step 4: 提交**

```bash
git add docs/tech-design/发版流水线-技术方案-v1.0.md docs/design/frontend-p1-design.md \
  docs/requirements/未实现清单.md docs/superpowers/plans/2026-11-21-p1-execution-ledger.md
git commit -m "docs: system workspace and matrix authority closeout"
```

---

### Task 10: 全量回归与终审

- [ ] **Step 1: 后端全量**

Run: `cd server && mvn -o test`
Expected: 全绿（当前基线 1184 + 本轮新增）。

- [ ] **Step 2: 前端构建**

Run: `cd web && npm run build`
Expected: PASS。

- [ ] **Step 3: 探针全量**

Run: `node scripts/verify-system-workspace-ui.mjs && node scripts/verify-matrix-ui.mjs && node scripts/verify-attrs-ui.mjs && node scripts/verify-window-ui.mjs`
Expected: 全绿、0 console error。

- [ ] **Step 4: 终审**

检查：V40 未被修改、旧迁移未被编辑、权限错误码一致、通知不影响业务、无 TODO/占位、git status 只含本切片文件。修复后提交 `fix: final review findings`。

## Self-Review

- 规格覆盖：创建权限/初始角色（Task 1）、capabilities + 读取（Task 2）、单角色权限/移交/通知/审计（Task 3）、级别/基础信息/窗口无单元（Task 4）、工作台与发版信息（Task 5）、矩阵组件/`/matrix`（Task 6）、列表创建/通知点击（Task 7）、探针（Task 8）、文档（Task 9）、回归（Task 10）。
- 类型一致性：`RoleMode`、`CapabilitiesView`、`saveRole`、`saveMatrixRole`、`SYSTEM_CREATE` 在前后任务中名称一致。
- 未留 TBD；所有新增文件路径与测试命令明确。

# 系统上下线、未上线门禁与部署单元布局 实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 引入系统三态生命周期（未上线/已上线/已下线），把主运维/运维组长的系统动作和四类运维的单元维护权限落到矩阵守卫；未上线时全部门禁只提示不阻塞，下线后冻结全部流水线；部署单元详情改为五页签，单元窗口入口迁入职责矩阵。

**Architecture:** 新增集中式 `SubsystemLifecycleService` 负责状态读取、上下线守卫、下线在途检查与发布冻结判断；`AdmissionService`/`GateService`/`SubmitProdService` 消费 `advisory` 事实。单元写权限从平台 `setting:manage` 改为按系统的矩阵运维守卫；单元删除用 `deleted_unit` 墓碑保留历史名称。前端系统工作台增加状态动作，单元详情改为 `el-tabs`，`MatrixPanel` 增加单元窗口区。

**Tech Stack:** Java 21 / Spring Boot 3.2 / MyBatis-Plus / MySQL 8 / Flyway；Vue 3 + TypeScript + Element Plus；真实 MySQL 测试库 `release_pipeline_test`。

## Global Constraints

- 迁移只追加：本轮只新增 `V41__system_lifecycle_units.sql`，**不得修改 V1–V40**。
- 代码注释用英文，界面文案与错误消息用中文，与现有风格一致。
- 权限拒绝用 `BizError.FORBIDDEN`（40009）；状态不允许用 `STATE_NOT_ALLOWED`（40001）；冲突用 `CONFLICT`（40002）；单元配置缺失用 `UNIT_NOT_CONFIGURED`（40011）。
- 系统三态固定为 `DRAFT` / `ONLINE` / `OFFLINE`；`OFFLINE` 为终态，不可上线。
- 未上线时窗口/封板/测试/安全及其他检查只提示不阻塞，且不生成审批链；OA 与计划时间仍必填。
- 下线冻结任务、变更项、发布、日常、重跑、回滚、恢复；下线前必须无在途。
- 单元写权限仅本系统 `OPS_LEAD` / `OPS_MASTER` / `PRIMARY_OPS` / `BACKUP_OPS`；`ADMIN` 不再兜底。
- 单元窗口创建时按单元创建权限设置；之后编辑要求 `window:manage`（矩阵 `OPS_MASTER`）。
- 每个任务结束必须：后端 `cd server && mvn -o test` 全绿；前端改动 `cd web && npm run build` 通过；只 `git add` 本任务文件后提交。
- 探针脚本运行时前后端 dev server 必须可用；截图入 `docs/design/shots/` 并 `git add -f`。
- 测试使用 `release_pipeline_test`；不要用 dev 库跑测试。

---

### Task 1: V41 迁移 + 三态枚举 + 创建默认未上线

**Files:**
- Create: `server/src/main/resources/db/migration/V41__system_lifecycle_units.sql`
- Modify: `server/src/main/java/com/sf/release/domain/resource/SubsystemStatus.java`
- Modify: `server/src/main/java/com/sf/release/domain/resource/Subsystem.java`
- Modify: `server/src/main/java/com/sf/release/infra/repo/po/SubsystemPO.java`
- Modify: `server/src/main/java/com/sf/release/application/SubsystemAppService.java`
- Modify: `server/src/main/java/com/sf/release/web/dto/SubsystemDtos.java`
- Modify: `server/src/main/java/com/sf/release/web/controller/SubsystemController.java`（Update 映射去 status）
- Modify: `scripts/demo-batchpublish.sql`、`scripts/demo-attrs.sql`、`scripts/demo-coding-authority.sql`、`scripts/demo-control.sql`、`scripts/demo-daily.sql`、`scripts/demo-matrix.sql`、`scripts/demo-redeploy.sql`、`scripts/demo-window.sql`、`scripts/demo-workspace.sql`、`scripts/demo-roles.sql`
- Test: `server/src/test/java/com/sf/release/resource/SystemLifecycleStatusTest.java`

**Interfaces:**
- Produces: `SubsystemStatus.{DRAFT,ONLINE,OFFLINE}`；`Subsystem.isOnline()`；新建系统固定 `DRAFT`；`UpdateSubsystemRequest` 不再包含 `status`。
- Consumes: `SubsystemPO.of/toDomain`、`SubsystemAppService.create/update`。

- [ ] **Step 1: 写迁移**

```sql
-- V41: system lifecycle. DRAFT is the new default (not yet online); existing ACTIVE systems
-- were usable before, so they migrate to ONLINE; INACTIVE becomes the terminal OFFLINE.
UPDATE subsystem SET status = 'ONLINE'  WHERE status = 'ACTIVE';
UPDATE subsystem SET status = 'OFFLINE' WHERE status = 'INACTIVE';
ALTER TABLE subsystem MODIFY status VARCHAR(16) NOT NULL DEFAULT 'DRAFT';

ALTER TABLE admission_snapshot
  ADD COLUMN advisory TINYINT(1) NOT NULL DEFAULT 0
  COMMENT '1 = the system was not online; gates were advisory';

CREATE TABLE deleted_unit (
  id           BIGINT PRIMARY KEY,
  subsystem_id BIGINT NOT NULL,
  name         VARCHAR(128) NOT NULL,
  type         VARCHAR(16) NOT NULL,
  deleted_by   VARCHAR(32) NOT NULL,
  deleted_at   DATETIME(3) NOT NULL,
  KEY idx_deleted_unit_subsystem (subsystem_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

- [ ] **Step 2: 改枚举与领域对象**

`SubsystemStatus`：

```java
public enum SubsystemStatus {
    DRAFT,
    ONLINE,
    OFFLINE
}
```

`Subsystem` 增加/替换：

```java
public boolean isOnline() {
    return status == SubsystemStatus.ONLINE;
}
```

`Subsystem` 构造器的默认值改为 `DRAFT`；`SubsystemPO.status()` 的空值默认也改为 `DRAFT`。

- [ ] **Step 3: 创建默认 DRAFT，编辑不再携带状态**

`SubsystemAppService.create`：

```java
Subsystem subsystem = new Subsystem(null, name, ownerId, agentId, SubsystemStatus.DRAFT,
    description, gitUrl, codingProject, attrs.deployEnvs(), attrs.businessLine(),
    level, now, now);
```

创建审计的 `after.status` 改为 `SubsystemStatus.DRAFT.name()`。

`UpdateCmd` 删除 `status` 组件；`SubsystemAppService.update` 不再读取/写入 `status`，保留数据库中的生命周期状态。`parseStatus` 删除。`UpdateSubsystemRequest` 删除 `status` 字段；`SubsystemController.update` 映射同步删除。

- [ ] **Step 4: 写失败测试**

新增 `SystemLifecycleStatusTest`（SpringBootTest + MockMvc，参照 `SystemCreateTest`）：

```java
@Test
void created_system_starts_as_draft_and_edit_does_not_change_status() throws Exception {
    long id = createSystem("LIFE-DRAFT");
    assertThat(statusOf(id)).isEqualTo("DRAFT");

    mvc.perform(put("/subsystems/{id}", id)
            .header("X-User-Id", OPS)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"name\":\"LIFE-DRAFT-2\",\"ownerId\":\"" + OPS + "\"}"))
        .andExpect(jsonPath("$.code").value(0));

    assertThat(statusOf(id)).isEqualTo("DRAFT");
}
```

同时覆盖：`GET /subsystems?status=DRAFT` 只返回未上线系统；已有 `ONLINE` 系统编辑后仍为 `ONLINE`。

- [ ] **Step 5: 跑测试确认失败**

Run: `cd server && mvn -o test -Dtest=SystemLifecycleStatusTest`
Expected: FAIL（枚举/字段不存在）。

- [ ] **Step 6: 全量适配旧测试与种子**

执行并逐项修正：

```bash
cd server
grep -rl "SubsystemStatus.ACTIVE\|SubsystemStatus.INACTIVE" src/test/java
grep -rl "'ACTIVE'\|'INACTIVE'" src/test/resources src/test/java | head -50
cd ..
grep -n "INSERT INTO subsystem" scripts/demo-*.sql
```

规则：

- Java 测试中的 `SubsystemStatus.ACTIVE` 改为 `SubsystemStatus.ONLINE`；`INACTIVE` 改为 `OFFLINE`。
- 测试 SQL 里 `subsystem.status` 的 `'ACTIVE'` 改为 `'ONLINE'`，`'INACTIVE'` 改为 `'OFFLINE'`；`app_user.status` 与 `deploy_unit.status` 保持 `ACTIVE`。
- 演示脚本中每个 `INSERT INTO subsystem` 行的状态改为 `'ONLINE'`；`demo-roles.sql` 的验证系统同样改为 `'ONLINE'`。

- [ ] **Step 7: 跑全量**

Run: `cd server && mvn -o test`
Expected: PASS。

- [ ] **Step 8: 提交**

```bash
git add server/src/main/resources/db/migration/V41__system_lifecycle_units.sql \
  server/src/main/java/com/sf/release/domain/resource/SubsystemStatus.java \
  server/src/main/java/com/sf/release/domain/resource/Subsystem.java \
  server/src/main/java/com/sf/release/infra/repo/po/SubsystemPO.java \
  server/src/main/java/com/sf/release/application/SubsystemAppService.java \
  server/src/main/java/com/sf/release/web/dto/SubsystemDtos.java \
  server/src/main/java/com/sf/release/web/controller/SubsystemController.java \
  server/src/test/java/com/sf/release/resource/SystemLifecycleStatusTest.java \
  scripts/demo-*.sql
git commit -m "feat: add system lifecycle states with draft default"
```

---

### Task 2: 生命周期守卫、上下线接口与运维权限

**Files:**
- Create: `server/src/main/java/com/sf/release/application/SubsystemLifecycleService.java`
- Modify: `server/src/main/java/com/sf/release/application/SubsystemAuthority.java`
- Modify: `server/src/main/java/com/sf/release/web/controller/SubsystemController.java`
- Modify: `server/src/main/java/com/sf/release/domain/notification/NotificationEventKey.java`
- Modify: `server/src/main/java/com/sf/release/domain/audit/AuditAction.java`
- Modify: `server/src/main/java/com/sf/release/infra/repo/PipelineInstanceMapper.java`
- Modify: `server/src/main/java/com/sf/release/infra/repo/ReleaseItemMapper.java`
- Modify: `server/src/main/java/com/sf/release/infra/repo/DeployUnitLockMapper.java`
- Test: `server/src/test/java/com/sf/release/resource/SystemLifecycleActionTest.java`

**Interfaces:**
- Produces:
  - `SubsystemLifecycleService.statusOf(long subsystemId) -> SubsystemStatus`
  - `SubsystemLifecycleService.statusOfUnit(long unitId) -> SubsystemStatus`
  - `SubsystemLifecycleService.isAdvisory(long subsystemId) -> boolean`
  - `SubsystemLifecycleService.assertPipelinesAllowed(long subsystemId)`
  - `SubsystemLifecycleService.assertUnitsWritable(long subsystemId)`
  - `SubsystemLifecycleService.assertCanOnline/assertCanOffline`
  - `SubsystemLifecycleService.online(long id)` / `offline(long id)`
  - `SubsystemAuthority.isOpsMember(long subsystemId) -> boolean`
  - `CapabilitiesView(..., boolean canOnline, boolean canOffline, boolean canManageUnits, ...)`
- Consumes: `SubsystemMapper`、`SubsystemRoleMapper`、`DeployUnitMapper`、`PipelineInstanceMapper`、`ReleaseItemMapper`、`DeployUnitLockMapper`、`AuditService`、`NotificationService`。

- [ ] **Step 1: 写失败测试**

`SystemLifecycleActionTest` 覆盖：

- 新建系统为 `DRAFT`；主运维 `POST /subsystems/{id}/online` 成功变为 `ONLINE`；再次上线 40001。
- 运维组长 `POST /subsystems/{id}/offline` 成功变为 `OFFLINE`；再次下线 40001；`OFFLINE` 后再上线 40001。
- 主运维不能下线、运维组长不能上线、非成员 40009。
- 下线时存在 `PENDING/RUNNING/PAUSED` 流水线 → 40002，提示在途。
- 下线时存在 `isBlocking()` 变更项 → 40002。
- 下线时存在 `deploy_unit_lock` → 40002。
- 上下线各写一条审计，`before/after.status` 正确。
- 矩阵成员收到通知，操作人自己不收。
- capabilities：主运维 `canOnline=true`、`canEditBaseInfo=false`；运维组长 `canOffline=true`、`canEditBaseInfo=true`；四类运维 `canManageUnits=true`；ADMIN 全 false。

示例：

```java
@Test
void primary_ops_online_then_ops_master_offline_is_terminal() throws Exception {
    long id = createDraftSystem("LIFE-ACT");
    givenMatrix(id, PRIMARY, "PRIMARY_OPS");
    givenMatrix(id, MASTER, "OPS_MASTER");

    mvc.perform(post("/subsystems/{id}/online", id).header("X-User-Id", PRIMARY))
        .andExpect(jsonPath("$.code").value(0));
    assertThat(statusOf(id)).isEqualTo("ONLINE");

    mvc.perform(post("/subsystems/{id}/offline", id).header("X-User-Id", MASTER))
        .andExpect(jsonPath("$.code").value(0));
    assertThat(statusOf(id)).isEqualTo("OFFLINE");

    mvc.perform(post("/subsystems/{id}/online", id).header("X-User-Id", PRIMARY))
        .andExpect(jsonPath("$.code").value(40001));
}
```

- [ ] **Step 2: 跑测试确认失败**

Run: `cd server && mvn -o test -Dtest=SystemLifecycleActionTest`
Expected: FAIL（接口不存在）。

- [ ] **Step 3: 实现 SubsystemLifecycleService**

核心方法：

```java
@Service
public class SubsystemLifecycleService {

    public SubsystemStatus statusOf(long subsystemId) {
        SubsystemPO po = subsystems.selectById(subsystemId);
        if (po == null) {
            throw new BizException(BizError.PARAM_INVALID, "系统不存在",
                Map.of("id", subsystemId));
        }
        return po.toDomain().status();
    }

    public SubsystemStatus statusOfUnit(long unitId) {
        DeployUnitPO unit = units.selectById(unitId);
        if (unit == null) {
            throw new BizException(BizError.PARAM_INVALID, "部署单元不存在",
                Map.of("unitId", unitId));
        }
        return statusOf(unit.getSubsystemId());
    }

    public boolean isAdvisory(long subsystemId) {
        return statusOf(subsystemId) == SubsystemStatus.DRAFT;
    }

    public void assertPipelinesAllowed(long subsystemId) {
        if (statusOf(subsystemId) == SubsystemStatus.OFFLINE) {
            throw new BizException(BizError.STATE_NOT_ALLOWED,
                "系统已下线，不能再新建或推进流水线",
                Map.of("subsystemId", subsystemId, "status", "OFFLINE"));
        }
    }

    public void assertUnitsWritable(long subsystemId) {
        if (statusOf(subsystemId) == SubsystemStatus.OFFLINE) {
            throw new BizException(BizError.FORBIDDEN,
                "系统已下线，部署单元只读",
                Map.of("subsystemId", subsystemId, "status", "OFFLINE"));
        }
    }

    @Transactional
    public void online(long id) {
        SubsystemPO po = require(id);
        authority.assertCanOnline(id, po.toDomain().status());
        if (!SubsystemStatus.DRAFT.name().equals(po.getStatus())) {
            throw new BizException(BizError.STATE_NOT_ALLOWED,
                "只有未上线系统可以上线", Map.of("id", id, "status", po.getStatus()));
        }
        updateStatus(po, SubsystemStatus.ONLINE, "系统上线");
        notifyStatus(po, SubsystemStatus.ONLINE);
    }

    @Transactional
    public void offline(long id) {
        SubsystemPO po = require(id);
        authority.assertCanOffline(id, po.toDomain().status());
        if (!SubsystemStatus.ONLINE.name().equals(po.getStatus())) {
            throw new BizException(BizError.STATE_NOT_ALLOWED,
                "只有已上线系统可以下线", Map.of("id", id, "status", po.getStatus()));
        }
        assertNoInFlight(id);
        updateStatus(po, SubsystemStatus.OFFLINE, "系统下线");
        notifyStatus(po, SubsystemStatus.OFFLINE);
    }
}
```

`updateStatus` 使用 `subsystemMapper.update` 写 `status/updatedAt`，然后写审计：

```java
audit.record(AuditCommand.of(action, String.valueOf(po.getId()), po.getName(), summary)
    .before(Map.of("status", po.getStatus()))
    .after(Map.of("status", next.name()))
    .scopeSubsystemId(po.getId())
    .build());
```

`assertNoInFlight` 检查：

- `pipelineInstanceMapper.selectActiveBySubsystem(id)` 为空；
- 该系统的 `release_item` 中不存在 `isBlocking()` 的行；
- 该系统单元的 `deploy_unit_lock` 行数为 0。

新增 mapper 查询：

```java
// PipelineInstanceMapper
@Select("""
    SELECT pi.* FROM pipeline_instance pi
    WHERE pi.status IN ('PENDING', 'RUNNING', 'PAUSED')
      AND (pi.unit_id IN (SELECT id FROM deploy_unit WHERE subsystem_id = #{subsystemId})
        OR EXISTS (SELECT 1 FROM release_order o JOIN release_item i ON i.id = o.item_id
                   JOIN deploy_unit u ON u.id = i.unit_id
                   WHERE o.id = pi.order_id AND u.subsystem_id = #{subsystemId}))
    ORDER BY pi.id
    """)
List<PipelineInstancePO> selectActiveBySubsystem(@Param("subsystemId") long subsystemId);
```

```java
// ReleaseItemMapper
@Select("""
    SELECT * FROM release_item i
    WHERE EXISTS (SELECT 1 FROM deploy_unit u WHERE u.id = i.unit_id
                  AND u.subsystem_id = #{subsystemId})
      AND i.status NOT IN ('DONE','GATE_FAILED','FAILED','REJECTED','CLOSED','TERMINATED','ROLLED_BACK')
    """)
List<ReleaseItemPO> selectBlockingBySubsystem(@Param("subsystemId") long subsystemId);
```

```java
// DeployUnitLockMapper
@Select("""
    SELECT COUNT(*) FROM deploy_unit_lock l
    JOIN deploy_unit u ON u.id = l.unit_id
    WHERE u.subsystem_id = #{subsystemId}
    """)
long countBySubsystem(@Param("subsystemId") long subsystemId);
```

- [ ] **Step 4: 收窄编辑权限并扩展 capabilities**

`SubsystemAuthority`：

```java
public void assertCanEditBaseInfo(long subsystemId) {
    if (heldRoles(subsystemId, UserContext.current().userId())
            .contains(SubsystemRole.OPS_MASTER)) {
        return;
    }
    throw forbidden("无权编辑该系统的基本信息", subsystemId);
}

public boolean isOpsMember(long subsystemId) {
    Set<SubsystemRole> held = heldRoles(subsystemId, UserContext.current().userId());
    return held.contains(SubsystemRole.OPS_LEAD)
        || held.contains(SubsystemRole.OPS_MASTER)
        || held.contains(SubsystemRole.PRIMARY_OPS)
        || held.contains(SubsystemRole.BACKUP_OPS);
}

public void assertCanOnline(long subsystemId, SubsystemStatus status) {
    if (status == SubsystemStatus.DRAFT
            && heldRoles(subsystemId, UserContext.current().userId())
                .contains(SubsystemRole.PRIMARY_OPS)) {
        return;
    }
    throw forbidden("无权上线该系统", subsystemId);
}

public void assertCanOffline(long subsystemId, SubsystemStatus status) {
    if (status == SubsystemStatus.ONLINE
            && heldRoles(subsystemId, UserContext.current().userId())
                .contains(SubsystemRole.OPS_MASTER)) {
        return;
    }
    throw forbidden("无权下线该系统", subsystemId);
}
```

`CapabilitiesView` 在现有字段后追加：

```java
boolean canOnline,
boolean canOffline,
boolean canManageUnits
```

`capabilities()` 按当前用户和状态填充；`canEditBaseInfo` 改为仅 `OPS_MASTER`。

- [ ] **Step 5: 控制器**

`SubsystemController` 注入 `SubsystemLifecycleService`：

```java
@PostMapping("/{id}/online")
public ApiResponse<Void> online(@PathVariable long id) {
    lifecycle.online(id);
    return ApiResponse.ok(null);
}

@PostMapping("/{id}/offline")
public ApiResponse<Void> offline(@PathVariable long id) {
    lifecycle.offline(id);
    return ApiResponse.ok(null);
}
```

`POST /subsystems` 仍为 `@RequirePerm(Permissions.SYSTEM_CREATE)`。

- [ ] **Step 6: 通知与审计**

`NotificationEventKey` 增加：

```java
SUBSYSTEM_ONLINE("系统上线", NotificationObjectType.SUBSYSTEM),
SUBSYSTEM_OFFLINE("系统下线", NotificationObjectType.SUBSYSTEM);
```

`AuditAction` 增加：

```java
SYSTEM_ONLINE("系统上线", AuditObjectType.SUBSYSTEM, false),
SYSTEM_OFFLINE("系统下线", AuditObjectType.SUBSYSTEM, false),
RESOURCE_DELETE("删除资源", AuditObjectType.UNIT, false);
```

`notifyStatus` 收件人：`subsystemRoleMapper.selectBySubsystem(id)` 的 userId 去重，排除操作人；空集合不写；`ref = status.name() + ":" + System.currentTimeMillis()`；点击目标由 `SUBSYSTEM` 决定。

- [ ] **Step 7: 跑测试**

Run: `cd server && mvn -o test -Dtest=SystemLifecycleActionTest`
Expected: PASS。

再跑受影响测试：

Run: `cd server && mvn -o test -Dtest=SubsystemUpdateAuthorityTest,SubsystemAuthorityTest`
Expected: PASS（`SubsystemUpdateAuthorityTest` 中主运维编辑基础信息改为 40009）。

- [ ] **Step 8: 提交**

```bash
git add server/src/main/java/com/sf/release/application/SubsystemLifecycleService.java \
  server/src/main/java/com/sf/release/application/SubsystemAuthority.java \
  server/src/main/java/com/sf/release/web/controller/SubsystemController.java \
  server/src/main/java/com/sf/release/domain/notification/NotificationEventKey.java \
  server/src/main/java/com/sf/release/domain/audit/AuditAction.java \
  server/src/main/java/com/sf/release/infra/repo/PipelineInstanceMapper.java \
  server/src/main/java/com/sf/release/infra/repo/ReleaseItemMapper.java \
  server/src/main/java/com/sf/release/infra/repo/DeployUnitLockMapper.java \
  server/src/test/java/com/sf/release/resource/SystemLifecycleActionTest.java \
  server/src/test/java/com/sf/release/resource/SubsystemUpdateAuthorityTest.java \
  server/src/test/java/com/sf/release/matrix/SubsystemAuthorityTest.java
git commit -m "feat: system online/offline lifecycle with ops authority"
```

---

### Task 3: 未上线 advisory 门禁与快照

**Files:**
- Modify: `server/src/main/java/com/sf/release/domain/admission/AdmissionFacts.java`
- Modify: `server/src/main/java/com/sf/release/domain/admission/AdmissionEvaluator.java`
- Modify: `server/src/main/java/com/sf/release/application/AdmissionService.java`
- Modify: `server/src/main/java/com/sf/release/application/AdmissionPlan.java`
- Modify: `server/src/main/java/com/sf/release/application/AdmissionView.java`
- Modify: `server/src/main/java/com/sf/release/application/SubmitProdService.java`
- Modify: `server/src/main/java/com/sf/release/application/GateService.java`
- Modify: `server/src/main/java/com/sf/release/application/WindowCheckView.java`
- Modify: `server/src/main/java/com/sf/release/application/WindowService.java`
- Modify: `server/src/main/java/com/sf/release/infra/repo/po/AdmissionSnapshotPO.java`
- Test: `server/src/test/java/com/sf/release/admission/AdmissionAdvisoryTest.java`
- Test: `server/src/test/java/com/sf/release/gate/GateAdvisoryTest.java`

**Interfaces:**
- Produces: `AdmissionFacts(..., boolean advisory)`；`AdmissionPlan.advisory()`；`AdmissionView.SnapshotView.advisory`；`GateView.advisory`；`WindowCheckView.advisory`。
- Consumes: `SubsystemLifecycleService.isAdvisory(subsystemId)`。

- [ ] **Step 1: 写失败测试**

`AdmissionAdvisoryTest`：

- 构造 `DRAFT` 系统 + 窗口外 + 封板 + `CHECK_FAIL` + `TEST_FAIL` 的 `GATE_PENDING` 项，提交生产成功；快照 `advisory=1`，审批链为空。
- 同一数据改为 `ONLINE`，提交生产 40002。
- `DRAFT` 下九角色不全也允许提交；`ONLINE` 下恢复 40000。
- OA 缺失/非法、计划时间缺失在 `DRAFT` 下仍失败。

`GateAdvisoryTest`：

- `DRAFT` 下 `verifySatisfied=true`、`verifyBlockedReason=null`，即使检查失败/测试失败。
- `ONLINE` 下恢复原有阻塞。
- 二方库 `LIB_SECURITY` 同理。
- `GateView.advisory=true/false`。

- [ ] **Step 2: 跑测试确认失败**

Run: `cd server && mvn -o test -Dtest=AdmissionAdvisoryTest,GateAdvisoryTest`
Expected: FAIL（字段不存在）。

- [ ] **Step 3: AdmissionFacts/Evaluator**

`AdmissionFacts` 末尾加 `boolean advisory`。`AdmissionEvaluator.evaluate`：

```java
public static AdmissionDecision evaluate(AdmissionFacts facts) {
    Objects.requireNonNull(facts, "facts must not be null");
    List<AdmissionStep> steps = new ArrayList<>(6);
    steps.add(gateStep(facts));
    steps.add(testStep(facts));
    steps.add(oaStep(facts.oaTicketNo()));
    steps.add(windowStep(facts));
    steps.add(freezeStep(facts));
    steps.add(plannedTimeStep(facts));
    return new AdmissionDecision(advisoryRoles(facts), steps);
}
```

在每个门禁步骤前加：

```java
if (facts.advisory()) {
    return new AdmissionStep(AdmissionStep.Key.GATE, true,
        "系统未上线：检查门禁仅提示，不阻塞", null);
}
```

测试、窗口、封板同理。`requiredRoles` 在 `facts.advisory()` 时返回 `List.of()`。

- [ ] **Step 4: AdmissionService 与快照**

`AdmissionService.plan` 读取 `boolean advisory = lifecycle.isAdvisory(subsystemId);`，传给 `AdmissionFacts` 和 `new AdmissionPlan(..., advisory)`。

`AdmissionPlan` 加 `boolean advisory`（放在 `imageDigest` 后）；`WriteSnapshot` 写 `po.setAdvisory(plan.advisory())`；`AdmissionSnapshotPO` 加字段并生成 getter/setter。

`AdmissionView.SnapshotView` 加 `boolean advisory`，`snapshotOf` 映射。

`SubmitProdService.submit/resubmit`：

```java
if (!plan.advisory()) {
    requireCompleteMatrix(plan.subsystemId());
}
```

- [ ] **Step 5: GateService 放行**

`GateView` 加 `boolean advisory`；`view()` 通过 `lifecycle.isAdvisory(subsystemIdOf(item))` 填充。

`verifySatisfied`：

```java
ReleaseItemPO po = requireItem(itemId);
if (lifecycle.isAdvisory(subsystemIdOf(po))) {
    return true;
}
```

`verifyBlockedReason` 在 advisory 时返回 `null`。`libSecuritySatisfied`/`libSecurityBlockedReason` 同样处理。

- [ ] **Step 6: 窗口视图标记**

`WindowCheckView` 加 `boolean advisory`，放在 `inherited` 后。`WindowService.check(...)` 根据 `hit` 的 scope 查系统状态：

```java
SubsystemStatus status = subsystemMapper.selectById(subsystemId).toDomain().status();
return new WindowCheckView(..., status == SubsystemStatus.DRAFT);
```

单元窗口先解析到所属系统。

- [ ] **Step 7: 跑测试**

Run: `cd server && mvn -o test -Dtest=AdmissionAdvisoryTest,GateAdvisoryTest`
Expected: PASS。

再跑 `cd server && mvn -o test -Dtest=AdmissionServiceTest,AdmissionEvaluatorTest,GateServiceTest`
Expected: PASS（必要时更新构造 `AdmissionFacts` 的旧测试，补 `false`）。

- [ ] **Step 8: 提交**

```bash
git add server/src/main/java/com/sf/release/domain/admission/AdmissionFacts.java \
  server/src/main/java/com/sf/release/domain/admission/AdmissionEvaluator.java \
  server/src/main/java/com/sf/release/application/AdmissionService.java \
  server/src/main/java/com/sf/release/application/AdmissionPlan.java \
  server/src/main/java/com/sf/release/application/AdmissionView.java \
  server/src/main/java/com/sf/release/application/SubmitProdService.java \
  server/src/main/java/com/sf/release/application/GateService.java \
  server/src/main/java/com/sf/release/application/WindowCheckView.java \
  server/src/main/java/com/sf/release/application/WindowService.java \
  server/src/main/java/com/sf/release/infra/repo/po/AdmissionSnapshotPO.java \
  server/src/test/java/com/sf/release/admission/AdmissionAdvisoryTest.java \
  server/src/test/java/com/sf/release/gate/GateAdvisoryTest.java
git commit -m "feat: advisory gates before a system goes online"
```

---

### Task 4: 下线冻结流水线入口

**Files:**
- Modify: `server/src/main/java/com/sf/release/application/TaskAppService.java`
- Modify: `server/src/main/java/com/sf/release/application/ItemAppService.java`
- Modify: `server/src/main/java/com/sf/release/application/PublishAppService.java`
- Modify: `server/src/main/java/com/sf/release/application/DailyReleaseService.java`
- Modify: `server/src/main/java/com/sf/release/application/RerunAppService.java`
- Modify: `server/src/main/java/com/sf/release/application/RollbackService.java`
- Modify: `server/src/main/java/com/sf/release/application/ReleaseResumeService.java`
- Test: `server/src/test/java/com/sf/release/control/OfflineFreezeTest.java`

**Interfaces:**
- Consumes: `SubsystemLifecycleService.assertPipelinesAllowed(long subsystemId)`。
- Produces: 所有入口在 `OFFLINE` 时返回 40001；`DRAFT`/`ONLINE` 不受影响。

- [ ] **Step 1: 写失败测试**

`OfflineFreezeTest`：构造 `OFFLINE` 系统 + 单元 + 任务 + 变更项 + 发布单 + 实例，逐一调用：

- `TaskAppService.create` → 40001；
- `ItemAppService.createFromBinding` → 40001；
- `PublishAppService.publish` → 40001；
- `DailyReleaseService.start` → 40001；
- `RerunAppService.rerun` → 40001；
- `RollbackService.execute` → 40001；
- `ReleaseResumeService.resume` → 40001。

再断言 `DRAFT` 与 `ONLINE` 的同一调用不被该守卫拦截（可走到各自下一层校验）。

- [ ] **Step 2: 跑测试确认失败**

Run: `cd server && mvn -o test -Dtest=OfflineFreezeTest`
Expected: FAIL（当前返回 0 或其它错误）。

- [ ] **Step 3: 在入口加守卫**

模式示例（`ItemAppService.createFromBinding`）：

```java
requireUnitExists(unitId);
ScopeGuard.assertUnitInScope(unitId);
DeployUnitPO unit = unitMapper.selectById(unitId);
lifecycle.assertPipelinesAllowed(unit.getSubsystemId());
String branch = requireBindingBranch(unitId);
```

各入口写法：

- `TaskAppService.create`：拿到 `cmd.subsystemId()` 后调用。
- `PublishAppService.publish`：在 `ScopeGuard` 后、`assertPublishable` 前调用 `lifecycle.assertPipelinesAllowed(unit.getSubsystemId())`。
- `DailyReleaseService.start`：`ScopeGuard` 后调用。
- `RerunAppService.rerun`：加载 item 后调用。
- `RollbackService.execute`：加载 unit 后调用。
- `ReleaseResumeService.resume`：加载 order/item/unit 后调用。

停止/退出/关闭/归档不调用该守卫，保留清理能力。

- [ ] **Step 4: 跑测试**

Run: `cd server && mvn -o test -Dtest=OfflineFreezeTest`
Expected: PASS。

- [ ] **Step 5: 提交**

```bash
git add server/src/main/java/com/sf/release/application/TaskAppService.java \
  server/src/main/java/com/sf/release/application/ItemAppService.java \
  server/src/main/java/com/sf/release/application/PublishAppService.java \
  server/src/main/java/com/sf/release/application/DailyReleaseService.java \
  server/src/main/java/com/sf/release/application/RerunAppService.java \
  server/src/main/java/com/sf/release/application/RollbackService.java \
  server/src/main/java/com/sf/release/application/ReleaseResumeService.java \
  server/src/test/java/com/sf/release/control/OfflineFreezeTest.java
git commit -m "feat: freeze pipeline actions for offline systems"
```

---

### Task 5: 分阶段 CODING/DE 校验

**Files:**
- Modify: `server/src/main/java/com/sf/release/application/UnitAppService.java`
- Modify: `server/src/main/java/com/sf/release/application/PublishAppService.java`
- Modify: `server/src/main/java/com/sf/release/application/SubmitProdService.java`
- Test: `server/src/test/java/com/sf/release/resource/PublishStageConfigTest.java`

**Interfaces:**
- Produces:
  - `UnitAppService.assertPublishable(long unitId)`：仅要求 `BUILD` + `TEST_DEPLOY`；
  - `UnitAppService.assertProductionConfigured(long unitId)`：要求 `PROD_DEPLOY` + 生产族 DE；
  - `PublishAppService` 只校验测试 DE；
  - `SubmitProdService` 在准入前调用生产配置校验。

- [ ] **Step 1: 写失败测试**

`PublishStageConfigTest` 覆盖：

- 仅 `BUILD` + `TEST_DEPLOY` + 测试 DE，无 `PROD_DEPLOY`/生产 DE：`publish` 成功；
- 缺 `TEST_DEPLOY` 或测试 DE：`publish` 40011；
- 缺 `PROD_DEPLOY` 或生产族 DE：`submitProd` 40011，文案含“生产部署任务/生产族 DE”；
- 补齐后 `submitProd` 通过；
- 日常发布缺 `DAILY_DEPLOY`/`TEST_DEPLOY` 或 DE：40011。

- [ ] **Step 2: 跑测试确认失败**

Run: `cd server && mvn -o test -Dtest=PublishStageConfigTest`
Expected: FAIL（当前 publish 要求生产配置）。

- [ ] **Step 3: 调整 UnitAppService**

```java
private static final List<TaskKind> PUBLISH_REQUIRED =
    List.of(TaskKind.BUILD, TaskKind.TEST_DEPLOY);
```

`assertPublishable` 的文案保持「缺少 CODING 任务」；新增：

```java
public void assertProductionConfigured(long unitId) {
    loadScoped(unitId);
    Set<TaskKind> configured = enabledTaskKinds(unitId);
    if (!configured.contains(TaskKind.PROD_DEPLOY)) {
        throw new BizException(BizError.UNIT_NOT_CONFIGURED,
            "提交生产前请先配置生产部署任务（PROD_DEPLOY）",
            Map.of("unitId", unitId, "missing", List.of("PROD_DEPLOY")));
    }
    List<EnvDe> envDes = envDeMapper.selectList(Wrappers.<EnvDePO>lambdaQuery()
        .eq(EnvDePO::getUnitId, unitId));
    boolean hasProduction = envDes.stream()
        .map(EnvDePO::toDomain)
        .anyMatch(de -> de.envKind() == EnvKind.PROD
            || de.envKind() == EnvKind.DR || de.envKind() == EnvKind.BLUE);
    if (!hasProduction) {
        throw new BizException(BizError.UNIT_NOT_CONFIGURED,
            "提交生产前请先配置生产族 DE（PROD/DR/BLUE）",
            Map.of("unitId", unitId, "missing", List.of("PROD_DE")));
    }
}
```

- [ ] **Step 4: PublishAppService 只校验测试 DE**

把 `requireDeConfiguration` 改为：

```java
private static void requireTestDeConfiguration(long unitId, List<EnvDe> envDes) {
    boolean hasTest = envDes.stream().anyMatch(de -> de.envKind() == EnvKind.TEST);
    if (!hasTest) {
        throw new BizException(BizError.UNIT_NOT_CONFIGURED,
            "部署单元未配置测试环境 DE（TEST）",
            Map.of("unitId", unitId, "missing", List.of("TEST_DE")));
    }
}
```

调用点改为 `requireTestDeConfiguration(unitId, envDes);`。

- [ ] **Step 5: SubmitProdService 校验生产配置**

注入 `UnitAppService`，在 `requireAdmitted(plan)` 之前：

```java
unitAppService.assertProductionConfigured(plan.unitId());
```

`resubmit` 同样调用。

- [ ] **Step 6: 跑测试**

Run: `cd server && mvn -o test -Dtest=PublishStageConfigTest`
Expected: PASS。

再跑 `cd server && mvn -o test -Dtest=AdmissionServiceTest,UnitServiceTest,PublishServiceTest`
Expected: PASS（更新旧测试中“publish 缺生产配置” 的预期）。

- [ ] **Step 7: 提交**

```bash
git add server/src/main/java/com/sf/release/application/UnitAppService.java \
  server/src/main/java/com/sf/release/application/PublishAppService.java \
  server/src/main/java/com/sf/release/application/SubmitProdService.java \
  server/src/test/java/com/sf/release/resource/PublishStageConfigTest.java
git commit -m "feat: validate coding and DE configuration per release stage"
```

---

### Task 6: 部署单元写权限改为矩阵运维

**Files:**
- Modify: `server/src/main/java/com/sf/release/application/UnitAppService.java`
- Modify: `server/src/main/java/com/sf/release/web/controller/UnitController.java`
- Modify: `server/src/main/java/com/sf/release/application/settings/PipelineConfigService.java`
- Modify: `server/src/main/java/com/sf/release/web/controller/PipelineConfigController.java`
- Test: `server/src/test/java/com/sf/release/resource/UnitOpsAuthorityTest.java`
- Test: `server/src/test/java/com/sf/release/pipelineconfig/PipelineConfigAuthorityTest.java`

**Interfaces:**
- Consumes: `SubsystemAuthority.isOpsMember(subsystemId)`、`SubsystemLifecycleService.assertUnitsWritable(subsystemId)`。
- Produces: 单元 create/update/bind coding tasks/add env DE/删除/流水线参数写权限只属于本系统四类运维；`ADMIN` 40009。

- [ ] **Step 1: 写失败测试**

`UnitOpsAuthorityTest`：

- 四类运维分别创建/编辑/绑定/加 DE 成功；
- 非运维矩阵角色（DEV、TEST、PM、PRODUCT、DEV_LEAD）40009；
- `ADMIN` 40009；
- `OFFLINE` 系统四类运维也 40009；
- `DRAFT`/`ONLINE` 正常。

`PipelineConfigAuthorityTest`：

- 四类运维可读写本单元参数；
- `ADMIN` 40009；
- `OFFLINE` 40009。

- [ ] **Step 2: 跑测试确认失败**

Run: `cd server && mvn -o test -Dtest=UnitOpsAuthorityTest,PipelineConfigAuthorityTest`
Expected: FAIL（当前 `setting:manage` 才放行）。

- [ ] **Step 3: UnitAppService 注入矩阵守卫**

构造器注入 `SubsystemAuthority`、`SubsystemLifecycleService`。每个写方法在 `loadScoped` 后：

```java
private void requireUnitWritable(DeployUnit unit) {
    authority.assertCanManageUnits(unit.subsystemId());
    lifecycle.assertUnitsWritable(unit.subsystemId());
}
```

在 `SubsystemAuthority` 增加：

```java
public void assertCanManageUnits(long subsystemId) {
    if (!isOpsMember(subsystemId)) {
        throw forbidden("无权维护该系统的部署单元", subsystemId);
    }
}
```

调用点：

- `create`：`authority.assertCanManageUnits(cmd.subsystemId()); lifecycle.assertUnitsWritable(cmd.subsystemId());`
- `update`、`bindCodingTasks`、`addEnvDe`：`authority.assertCanManageUnits(existing.subsystemId()); lifecycle.assertUnitsWritable(existing.subsystemId());`
- 删除见 Task 8。

- [ ] **Step 4: 去掉控制器 setting:manage**

`UnitController` 删除 create/update/coding-tasks/env-des 上的 `@RequirePerm(Permissions.SETTING_MANAGE)` 与 import；保留 `@DataScope` 与读接口。`UnitAppService` 内部守卫是唯一权限来源。

`PipelineConfigController` 同样删除两个 `@RequirePerm(SETTING_MANAGE)`；`PipelineConfigService.view/save` 在 `ScopeGuard` 后调用：

```java
long subsystemId = requireUnit(unitId).getSubsystemId();
authority.assertCanManageUnits(subsystemId);
lifecycle.assertUnitsWritable(subsystemId);
```

- [ ] **Step 5: 跑测试**

Run: `cd server && mvn -o test -Dtest=UnitOpsAuthorityTest,PipelineConfigAuthorityTest`
Expected: PASS。

再跑 `cd server && mvn -o test -Dtest=UnitServiceTest,UnitLevelTest,PipelineConfigTest,SubsystemAuthorityTest`
Expected: PASS（旧测试改用矩阵运维身份，删除 `TestUserContext.allUnits` 的依赖）。

- [ ] **Step 6: 提交**

```bash
git add server/src/main/java/com/sf/release/application/UnitAppService.java \
  server/src/main/java/com/sf/release/application/SubsystemAuthority.java \
  server/src/main/java/com/sf/release/web/controller/UnitController.java \
  server/src/main/java/com/sf/release/application/settings/PipelineConfigService.java \
  server/src/main/java/com/sf/release/web/controller/PipelineConfigController.java \
  server/src/test/java/com/sf/release/resource/UnitOpsAuthorityTest.java \
  server/src/test/java/com/sf/release/pipelineconfig/PipelineConfigAuthorityTest.java
git commit -m "feat: unit maintenance follows the duty-matrix ops roles"
```

---

### Task 7: 单元创建携带窗口 + 矩阵单元窗口接口

**Files:**
- Modify: `server/src/main/java/com/sf/release/web/dto/UnitDtos.java`
- Modify: `server/src/main/java/com/sf/release/application/UnitAppService.java`
- Modify: `server/src/main/java/com/sf/release/application/WindowService.java`
- Modify: `server/src/main/java/com/sf/release/web/controller/WindowController.java`
- Test: `server/src/test/java/com/sf/release/window/UnitWindowCreationTest.java`
- Test: `server/src/test/java/com/sf/release/window/UnitWindowListTest.java`

**Interfaces:**
- Produces:
  - `CreateUnitRequest.window`（可选）与 `CreateCmd.window`；
  - `WindowService.createForUnit(long unitId, SaveCommand command)`（不做 ScopeGuard，调用方已鉴权）；
  - `WindowService.listUnitWindows(long subsystemId) -> List<UnitWindowView>`；
  - `GET /api/v1/windows/subsystem/{subsystemId}/units`。

- [ ] **Step 1: 写失败测试**

`UnitWindowCreationTest`：

- 创建单元带 `window`：`release_window` scope=UNIT、规则落库；创建响应后 `effectiveWindowForUnit` 返回 override；
- 不带 `window`：无 UNIT 窗口，继承系统窗口；
- 非法规则（重叠/空规则）40000，且单元未落库（事务回滚）；
- 四类运维可带窗口创建，非运维 40009。

`UnitWindowListTest`：

- `GET /api/v1/windows/subsystem/{id}/units` 返回每个单元的 `unitId/unitName/type/window`，含继承标记；
- 无窗口单元返回 `window.configured=false`；
- 任意登录用户可读。

- [ ] **Step 2: 跑测试确认失败**

Run: `cd server && mvn -o test -Dtest=UnitWindowCreationTest,UnitWindowListTest`
Expected: FAIL（字段/接口不存在）。

- [ ] **Step 3: DTO 与 CreateCmd**

`UnitDtos`：

```java
public record UnitWindowRequest(
    Boolean enabled,
    @Size(max = 64, message = "时区长度不能超过 64") String timezone,
    @Size(max = 16, message = "窗口规则数量不能超过 16")
    List<UnitWindowRuleRequest> rules) {
}

public record UnitWindowRuleRequest(
    @NotNull(message = "星期不能为空") Integer dayOfWeek,
    @NotBlank(message = "开始时间不能为空") String start,
    @NotBlank(message = "结束时间不能为空") String end) {
}
```

`CreateUnitRequest` 增加 `UnitWindowRequest window`。`UnitAppService.CreateCmd` 增加 `UnitWindow window` 并保留现有重载；新增 record：

```java
public record UnitWindow(Boolean enabled, String timezone, List<WindowService.RuleInput> rules) {
}
```

- [ ] **Step 4: WindowService.createForUnit**

把 `save` 的写入部分抽成 `doSave(SaveCommand)`（校验、upsert、规则替换、审计），`save` 仍先 `ScopeGuard`，`createForUnit` 只做 `requireUnit` + `doSave`：

```java
public SaveResult createForUnit(long unitId, SaveCommand command) {
    requireUnit(unitId);
    SaveCommand scoped = new SaveCommand("UNIT", unitId, command.enabled(),
        command.timezone(), command.rules(), List.of());
    return doSave(scoped);
}
```

- [ ] **Step 5: UnitAppService 创建时写窗口**

构造器注入 `WindowService`。在单元插入成功、审计前：

```java
if (cmd.window() != null) {
    windowService.createForUnit(po.getId(), new WindowService.SaveCommand(
        "UNIT", po.getId(), cmd.window().enabled(), cmd.window().timezone(),
        cmd.window().rules(), List.of()));
}
```

窗口校验失败抛出的 `BizException` 会回滚整个创建事务。

- [ ] **Step 6: 批量读接口**

`WindowService`：

```java
public record UnitWindowView(long unitId, String unitName, String type, WindowView window) {
}

public List<UnitWindowView> listUnitWindows(long subsystemId) {
    return unitMapper.selectList(Wrappers.<DeployUnitPO>lambdaQuery()
            .eq(DeployUnitPO::getSubsystemId, subsystemId)
            .orderByAsc(DeployUnitPO::getName))
        .stream()
        .map(po -> new UnitWindowView(po.getId(), po.getName(), po.getType(),
            effectiveWindowForUnit(po.getId())))
        .toList();
}
```

`WindowController`：

```java
@GetMapping("/subsystem/{subsystemId}/units")
public ApiResponse<List<WindowService.UnitWindowView>> listUnitWindows(
        @PathVariable long subsystemId) {
    return ApiResponse.ok(windowService.listUnitWindows(subsystemId));
}
```

- [ ] **Step 7: 跑测试**

Run: `cd server && mvn -o test -Dtest=UnitWindowCreationTest,UnitWindowListTest`
Expected: PASS。

再跑 `cd server && mvn -o test -Dtest=UnitServiceTest,WindowServiceTest`
Expected: PASS。

- [ ] **Step 8: 提交**

```bash
git add server/src/main/java/com/sf/release/web/dto/UnitDtos.java \
  server/src/main/java/com/sf/release/application/UnitAppService.java \
  server/src/main/java/com/sf/release/application/WindowService.java \
  server/src/main/java/com/sf/release/web/controller/WindowController.java \
  server/src/test/java/com/sf/release/window/UnitWindowCreationTest.java \
  server/src/test/java/com/sf/release/window/UnitWindowListTest.java
git commit -m "feat: create units with windows and list unit windows for the matrix"
```

---

### Task 8: 部署单元硬删除与墓碑

**Files:**
- Create: `server/src/main/java/com/sf/release/infra/repo/po/DeletedUnitPO.java`
- Create: `server/src/main/java/com/sf/release/infra/repo/DeletedUnitMapper.java`
- Modify: `server/src/main/java/com/sf/release/application/UnitAppService.java`
- Modify: `server/src/main/java/com/sf/release/web/controller/UnitController.java`
- Modify: `server/src/main/java/com/sf/release/infra/repo/PipelineInstanceMapper.java`
- Modify: `server/src/main/java/com/sf/release/infra/repo/ReleaseItemMapper.java`
- Modify: `server/src/main/java/com/sf/release/infra/repo/ReleaseRecordsMapper.java`
- Modify: `server/src/main/java/com/sf/release/infra/repo/TaskQueryMapper.java`
- Modify: `server/src/main/java/com/sf/release/infra/repo/NotificationMapper.java`
- Test: `server/src/test/java/com/sf/release/resource/UnitDeleteTest.java`
- Test: `server/src/test/java/com/sf/release/records/DeletedUnitHistoryTest.java`

**Interfaces:**
- Produces: `DELETE /units/{id}`；`DeletedUnitPO/Mapper`；历史查询 `COALESCE(u.name, du.name)`。
- Consumes: 矩阵运维守卫、`assertUnitsWritable`、`PipelineInstanceMapper.selectActiveByUnit`、`ReleaseItemMapper.selectBlockingByUnit`、`DeployUnitLockMapper.selectById`。

- [ ] **Step 1: 写失败测试**

`UnitDeleteTest`：

- 四类运维可删无在途单元；`env_de`/`coding_task_binding`/UNIT `release_window`/`deploy_unit` 全部删除；`deleted_unit` 写入 id/name/subsystem/type/deletedBy；
- 非运维 40009；`ADMIN` 40009；`OFFLINE` 40009；
- 存在 `PENDING/RUNNING/PAUSED` 流水线 → 40002；
- 存在阻塞变更项 → 40002；
- 存在 `deploy_unit_lock` → 40002。

`DeletedUnitHistoryTest`：

- 删除有历史发布记录的单元后，`GET /api/v1/releases` 仍返回 `unitName`、`subsystemName`；
- 任务变更项列表仍显示单元名。

- [ ] **Step 2: 跑测试确认失败**

Run: `cd server && mvn -o test -Dtest=UnitDeleteTest,DeletedUnitHistoryTest`
Expected: FAIL（接口不存在）。

- [ ] **Step 3: 墓碑 PO/Mapper**

```java
@TableName("deleted_unit")
public class DeletedUnitPO {
    @TableId(value = "id", type = IdType.INPUT)
    private Long id;
    private Long subsystemId;
    private String name;
    private String type;
    private String deletedBy;
    private Instant deletedAt;
    // getters/setters
}
```

`DeletedUnitMapper extends BaseMapper<DeletedUnitPO>`。

- [ ] **Step 4: 删除服务**

`UnitAppService.delete(long id)`：

```java
@Transactional
public void delete(long id) {
    DeployUnit unit = loadScoped(id);
    authority.assertCanManageUnits(unit.subsystemId());
    lifecycle.assertUnitsWritable(unit.subsystemId());
    if (!pipelineInstanceMapper.selectActiveByUnit(id).isEmpty()) {
        throw new BizException(BizError.CONFLICT,
            "该单元有发布中的流水线，请完成或取消后再删除", Map.of("unitId", id));
    }
    long blocking = itemMapper.selectBlockingByUnit(id).size();
    if (blocking > 0) {
        throw new BizException(BizError.CONFLICT,
            "该单元有未结束的变更项，请完成或取消后再删除", Map.of("unitId", id));
    }
    if (lockMapper.selectById(id) != null) {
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
    deletedUnitMapper.insert(tombstone);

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
```

`WindowService.deleteUnitOverrideQuietly` 复用现有 `clearUnitOverride` 的删除逻辑但不做 scope/权限（调用方已鉴权）：

```java
public void deleteUnitOverrideQuietly(long unitId) {
    ReleaseWindowPO window = windowMapper.selectOne(Wrappers.<ReleaseWindowPO>lambdaQuery()
        .eq(ReleaseWindowPO::getScope, "UNIT")
        .eq(ReleaseWindowPO::getScopeId, unitId));
    if (window == null) {
        return;
    }
    ruleMapper.delete(Wrappers.<WindowRulePO>lambdaQuery()
        .eq(WindowRulePO::getWindowId, window.getId()));
    exceptionMapper.delete(Wrappers.<WindowExceptionPO>lambdaQuery()
        .eq(WindowExceptionPO::getWindowId, window.getId()));
    windowMapper.deleteById(window.getId());
}
```

新增查询：

```java
// PipelineInstanceMapper
@Select("""
    SELECT pi.* FROM pipeline_instance pi
    WHERE pi.status IN ('PENDING','RUNNING','PAUSED')
      AND (pi.unit_id = #{unitId}
        OR EXISTS (SELECT 1 FROM release_order o JOIN release_item i ON i.id = o.item_id
                   WHERE o.id = pi.order_id AND i.unit_id = #{unitId}))
    """)
List<PipelineInstancePO> selectActiveByUnit(@Param("unitId") long unitId);
```

```java
// ReleaseItemMapper
@Select("SELECT * FROM release_item WHERE unit_id = #{unitId}"
    + " AND status NOT IN"
    + " ('DONE','GATE_FAILED','FAILED','REJECTED','CLOSED','TERMINATED','ROLLED_BACK')")
List<ReleaseItemPO> selectBlockingByUnit(@Param("unitId") long unitId);
```

`UnitController`：

```java
@DeleteMapping("/{id}")
public ApiResponse<Void> delete(@PathVariable long id) {
    unitAppService.delete(id);
    return ApiResponse.ok(null);
}
```

- [ ] **Step 5: 历史查询补墓碑**

`ReleaseRecordsMapper` 的 count 与 page 都改为：

```sql
LEFT JOIN deploy_unit u ON u.id = i.unit_id
LEFT JOIN deleted_unit du ON du.id = i.unit_id
LEFT JOIN subsystem s ON s.id = COALESCE(u.subsystem_id, du.subsystem_id)
```

select 列：

```sql
COALESCE(u.subsystem_id, du.subsystem_id) AS subsystemId,
COALESCE(u.name, du.name)                 AS unitName
```

过滤 `subsystemId` 改用 `COALESCE(u.subsystem_id, du.subsystem_id)`。

`TaskQueryMapper.selectItems`：

```sql
LEFT JOIN deploy_unit u ON u.id = i.unit_id
LEFT JOIN deleted_unit du ON du.id = i.unit_id
...
COALESCE(u.name, du.name) AS unitName
```

`NotificationMapper.selectFreezeAudience` 同样改为 `COALESCE(u.name, du.name)` 与 `COALESCE(u.subsystem_id, du.subsystem_id)`。

- [ ] **Step 6: 跑测试**

Run: `cd server && mvn -o test -Dtest=UnitDeleteTest,DeletedUnitHistoryTest`
Expected: PASS。

再跑 `cd server && mvn -o test -Dtest=ReleaseRecordsTest,TaskQueryTest,NotificationWiringTest`
Expected: PASS。

- [ ] **Step 7: 提交**

```bash
git add server/src/main/java/com/sf/release/infra/repo/po/DeletedUnitPO.java \
  server/src/main/java/com/sf/release/infra/repo/DeletedUnitMapper.java \
  server/src/main/java/com/sf/release/application/UnitAppService.java \
  server/src/main/java/com/sf/release/web/controller/UnitController.java \
  server/src/main/java/com/sf/release/infra/repo/PipelineInstanceMapper.java \
  server/src/main/java/com/sf/release/infra/repo/ReleaseItemMapper.java \
  server/src/main/java/com/sf/release/infra/repo/ReleaseRecordsMapper.java \
  server/src/main/java/com/sf/release/infra/repo/TaskQueryMapper.java \
  server/src/main/java/com/sf/release/infra/repo/NotificationMapper.java \
  server/src/test/java/com/sf/release/resource/UnitDeleteTest.java \
  server/src/test/java/com/sf/release/records/DeletedUnitHistoryTest.java
git commit -m "feat: hard-delete deployment units with a history tombstone"
```

---

### Task 9: 前端系统生命周期与 advisory 提示

**Files:**
- Modify: `web/src/api/types.ts`
- Modify: `web/src/api/index.ts`
- Modify: `web/src/views/SubsystemListView.vue`
- Modify: `web/src/views/SubsystemDetailView.vue`
- Modify: `web/src/components/AdmissionPanel.vue`
- Modify: `web/src/components/VerifyPanel.vue`
- Modify: `web/src/views/ReleaseView.vue`（如展示门禁提示）

**Interfaces:**
- Consumes: `onlineSubsystem`、`offlineSubsystem`、`status` 筛选、`advisory`。
- Produces: 系统列表三态筛选；工作台状态徽标 + 上线/下线/编辑按钮；门禁“仅提示”徽标。

- [ ] **Step 1: 类型与 API**

`types.ts`：

```ts
export type SubsystemStatus = 'DRAFT' | 'ONLINE' | 'OFFLINE'

export interface CapabilitiesView {
  editableRoles: string[]
  selfRoles: string[]
  canEditBaseInfo: boolean
  canEditLevel: boolean
  canEditWindow: boolean
  canOnline: boolean
  canOffline: boolean
  canManageUnits: boolean
  admin: boolean
}
```

`index.ts`：

```ts
export const onlineSubsystem = (id: number) =>
  api<void>(`/subsystems/${id}/online`, { method: 'POST' })
export const offlineSubsystem = (id: number) =>
  api<void>(`/subsystems/${id}/offline`, { method: 'POST' })
```

`listSubsystems` 参数增加 `status?: SubsystemStatus`。

- [ ] **Step 2: 系统列表**

`SubsystemListView`：

- 状态筛选下拉：全部 / 未上线 / 已上线 / 已下线。
- 状态列用映射文案：

```ts
const STATUS_LABEL: Record<string, string> = {
  DRAFT: '未上线',
  ONLINE: '已上线',
  OFFLINE: '已下线'
}
```

- 新建按钮仍按 `system:create` 显示。

- [ ] **Step 3: 工作台页头动作**

`SubsystemDetailView`：

- 页头状态徽标显示 `STATUS_LABEL[subsystem.status]`。
- 动作按钮：

```vue
<el-button v-if="caps?.canOnline" type="primary" @click="online">
  上线
</el-button>
<el-button v-if="caps?.canOffline" type="danger" plain @click="offline">
  下线
</el-button>
<el-button v-if="caps?.canEditBaseInfo" @click="editDialog = true">
  编辑
</el-button>
```

```ts
async function online() {
  await ElMessageBox.confirm(
    '上线后窗口、封板、测试与安全检查将开始阻塞，确认上线？', '系统上线',
    { type: 'warning' })
  await onlineSubsystem(id.value)
  ElMessage.success('系统已上线')
  await loadWorkspace()
}

async function offline() {
  await ElMessageBox.confirm(
    '下线后该系统全部流水线动作冻结，且不可重新上线。确认下线？', '系统下线',
    { type: 'warning' })
  await offlineSubsystem(id.value)
  ElMessage.success('系统已下线')
  await loadWorkspace()
}
```

服务端 40002 时用 `ElMessage.error(e.message)` 展示在途提示。

- [ ] **Step 4: 概览调整**

- 删除 `overview-missing` 整块及其 `missingRoles`/`loadMatrix` 中只为该块服务的状态。
- 发版信息中的窗口状态保留只读徽标，附「在职责矩阵配置」。
- 编辑弹窗去掉 `status` 字段。

- [ ] **Step 5: 门禁提示**

`AdmissionPanel.vue` / `VerifyPanel.vue`：

- 类型增加 `advisory?: boolean`。
- 当 `advisory` 为 true 时显示：

```vue
<el-alert type="info" :closable="false" show-icon
  title="系统未上线：窗口、封板、测试与安全检查仅提示，不阻塞发布" />
```

- 失败检查仍按失败样式展示，不改变阻塞状态。

- [ ] **Step 6: 构建**

Run: `cd web && npm run build`
Expected: PASS。

- [ ] **Step 7: 提交**

```bash
git add web/src/api/types.ts web/src/api/index.ts \
  web/src/views/SubsystemListView.vue web/src/views/SubsystemDetailView.vue \
  web/src/components/AdmissionPanel.vue web/src/components/VerifyPanel.vue \
  web/src/views/ReleaseView.vue
git commit -m "feat: system lifecycle actions and advisory gate banners"
```

---

### Task 10: 前端单元五页签、创建窗口、矩阵单元窗口与删除

**Files:**
- Modify: `web/src/api/types.ts`
- Modify: `web/src/api/index.ts`
- Modify: `web/src/views/UnitDetailView.vue`
- Modify: `web/src/views/SubsystemDetailView.vue`（创建单元表单）
- Modify: `web/src/components/MatrixPanel.vue`
- Modify: `web/src/components/WindowPanel.vue`（如需要暴露删除/只读参数）
- Modify: `web/src/views/UnitListView.vue`（删除入口可选）

**Interfaces:**
- Consumes: `deleteUnit`、`listUnitWindows`、`createUnit` 带 `window`、`caps.canManageUnits`。
- Produces: 五页签；创建单元窗口；矩阵单元窗口配置；删除确认与冲突提示。

- [ ] **Step 1: API 与类型**

```ts
export interface UnitWindowInput {
  enabled?: boolean
  timezone?: string
  rules: Array<{ dayOfWeek: number; start: string; end: string }>
}

export interface UnitWindowView {
  unitId: number
  unitName: string
  type: string
  window: WindowView
}
```

`index.ts`：

```ts
export const deleteUnit = (id: number) =>
  api<void>(`/units/${id}`, { method: 'DELETE' })
export const listUnitWindows = (subsystemId: number) =>
  api<UnitWindowView[]>(`/api/v1/windows/subsystem/${subsystemId}/units`)
```

`createUnit` body 增加 `window?: UnitWindowInput`。

- [ ] **Step 2: 单元详情五页签**

`UnitDetailView.vue`：

- 引入 `useRouter`/`useRoute` 已有；增加：

```ts
const TABS = ['overview', 'pipeline', 'app', 'deploy', 'audit'] as const
type TabKey = (typeof TABS)[number]
const tab = ref<TabKey>('overview')
watch(() => route.query.tab, (raw) => {
  const key = Array.isArray(raw) ? raw[0] : raw
  if (key && TABS.includes(key as TabKey)) tab.value = key as TabKey
}, { immediate: true })
watch(tab, (value) => {
  router.replace({ query: { ...route.query, tab: value } })
})
```

- 模板用 `<el-tabs v-model="tab">` 包裹：
  - `overview`：基本信息、制品坐标/依赖单元、环境 DE、最近发布摘要。
  - `pipeline`：CODING 绑定 + 流水线参数。
  - `app` / `deploy`：`<EmptyState title="应用配置" hint="二期实现" />`。
  - `audit`：现有操作日志。
- 删除 `WindowPanel` 与「发布前置条件」块及对应导入/状态。
- 页头增加编辑/删除按钮：

```vue
<el-button v-if="caps?.canManageUnits" @click="editDialog = true">编辑</el-button>
<el-button v-if="caps?.canManageUnits" type="danger" plain @click="removeUnit">
  删除
</el-button>
```

```ts
async function removeUnit() {
  await ElMessageBox.confirm('删除后不可恢复，历史记录只保留名称快照。确认删除？',
    '删除部署单元', { type: 'warning' })
  try {
    await deleteUnit(id)
    ElMessage.success('部署单元已删除')
    router.push(`/subsystems/${unit.value?.subsystemId}?section=units`)
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '删除失败')
  }
}
```

`UnitDetailView` 需要加载 `getCapabilities(unit.subsystemId)` 来获得 `canManageUnits`。

- [ ] **Step 3: 创建单元窗口**

`SubsystemDetailView` 的创建单元弹窗：

- 增加「发版窗口」区：开关 `window.enabled`、星期规则（周一至周日 + 起止时间），默认不设置。
- 提交时：

```ts
window: form.windowEnabled
  ? {
      enabled: true,
      timezone: 'Asia/Shanghai',
      rules: form.windowRules.filter(rule => rule.start && rule.end)
    }
  : undefined
```

- 规则为空时提示「至少一条窗口规则，或关闭单独设置」。

- [ ] **Step 4: 矩阵单元窗口**

`MatrixPanel.vue`：

- 加载 `listUnitWindows(props.subsystemId)`。
- 在系统发布配置下方增加「部署单元窗口」`DataSection`：

```vue
<el-table :data="unitWindows" row-key="unitId">
  <el-table-column prop="unitName" label="部署单元" />
  <el-table-column label="生效窗口">
    <template #default="{ row }">
      {{ windowSummary(row.window) }}
    </template>
  </el-table-column>
  <el-table-column label="操作" width="120">
    <template #default="{ row }">
      <el-button v-if="caps.canEditWindow" text @click="openUnitWindow(row)">
        配置
      </el-button>
    </template>
  </el-table-column>
</el-table>
```

- `openUnitWindow` 打开 `el-drawer`，内容：

```vue
<WindowPanel scope="UNIT" :scope-id="editingUnitId" :can-edit="caps.canEditWindow"
  @changed="reloadUnitWindows" />
```

- 保存/恢复继承后刷新列表。

- [ ] **Step 5: 构建**

Run: `cd web && npm run build`
Expected: PASS。

- [ ] **Step 6: 提交**

```bash
git add web/src/api/types.ts web/src/api/index.ts \
  web/src/views/UnitDetailView.vue web/src/views/SubsystemDetailView.vue \
  web/src/components/MatrixPanel.vue web/src/components/WindowPanel.vue \
  web/src/views/UnitListView.vue
git commit -m "feat: unit tabs, window creation and matrix unit-window editor"
```

---

### Task 11: 探针、截图、文档与全量回归

**Files:**
- Create: `scripts/demo-lifecycle.sql`
- Create: `scripts/verify-lifecycle-ui.mjs`
- Create: `scripts/verify-unit-tabs-ui.mjs`
- Modify: `scripts/verify-attrs-ui.mjs`、`scripts/verify-window-ui.mjs`、`scripts/verify-matrix-ui.mjs`、`scripts/verify-system-workspace-ui.mjs`、`scripts/verify-p1b-ui.mjs`、`scripts/verify-p3-ui.mjs`
- Modify: `docs/tech-design/发版流水线-技术方案-v1.0.md`
- Modify: `docs/design/frontend-p1-design.md`
- Modify: `docs/requirements/未实现清单.md`
- Modify: `docs/superpowers/plans/2026-11-21-p1-execution-ledger.md`
- Screenshots: `docs/design/shots/lifecycle-{light,dark}.png`、`unit-tabs-{light,dark}.png`、`unit-delete-{light,dark}.png`、`matrix-unit-window-{light,dark}.png`

**Interfaces:**
- 探针从 `%TEMP%\rp-shot-tools` 运行；使用 `WORKSPACE_SEED`/`LIFECYCLE_SEED` 等环境变量指向种子文件。

- [ ] **Step 1: 种子**

`demo-lifecycle.sql` 固定 id 与账号：

- `98001 DRAFT`、`98002 ONLINE`、`98003 OFFLINE` 三个系统，各一个单元；
- 账号 `lc-primary`（PRIMARY_OPS）、`lc-master`（OPS_MASTER）、`lc-dev`（DEV）、`lc-admin`（ADMIN）；
- `DRAFT` 系统含窗口外/封板/失败检查的发布单，用于 advisory 探针；
- `OFFLINE` 系统含一个阻塞变更项，用于冻结断言。

- [ ] **Step 2: 新探针**

`verify-lifecycle-ui.mjs`：

- `lc-primary` 登录：DRAFT 系统显示「上线」，点击后状态变 ONLINE；
- `lc-master`：ONLINE 系统显示「下线」，点击后变 OFFLINE；
- OFFLINE 系统无上线/下线按钮，单元页无编辑/删除；
- DRAFT 页显示 advisory 横幅；
- 0 console error。

`verify-unit-tabs-ui.mjs`：

- 五个页签可切换，URL `?tab=` 同步；
- 概述无窗口/无发布前置条件；
- 应用配置/部署配置显示占位；
- 流水线配置含 CODING 绑定与超时/批次参数；
- 运维账号可见编辑/删除；ADMIN 不可见；
- 删除有在途单元时展示冲突文案。

- [ ] **Step 3: 更新旧探针**

- `verify-attrs-ui`：编辑弹窗无状态字段；主运维不再能编辑基础信息。
- `verify-window-ui`：单元详情无 `WindowPanel`；改为矩阵单元窗口。
- `verify-matrix-ui`：矩阵含单元窗口列表。
- `verify-system-workspace-ui`：概览无矩阵缺位；状态徽标与上下线按钮。
- `verify-p1b/p3`：系统状态断言改 `ONLINE`。

- [ ] **Step 4: 跑探针**

Run: `node scripts/verify-lifecycle-ui.mjs && node scripts/verify-unit-tabs-ui.mjs && node scripts/verify-system-workspace-ui.mjs`
Expected: 全部断言通过，0 console error，双主题截图生成。

- [ ] **Step 5: 文档**

- 技术方案：生命周期三态、集中守卫、advisory、下线冻结、分阶段校验、单元权限/删除、V41。
- 前端设计：工作台状态动作、五页签、矩阵单元窗口、advisory 横幅。
- 未实现清单：标记本轮完成项；登记残留（应用/部署配置占位、OFFLINE 终态、无强制下线、单元窗口创建规则不含例外）。
- 台账追加本轮记录。

- [ ] **Step 6: 全量回归**

Run: `cd server && mvn -o test`
Expected: 全绿。

Run: `cd web && npm run build`
Expected: PASS。

- [ ] **Step 7: 终审**

检查：

- V41 未修改 V1–V40；
- 所有错误码一致（40009/40001/40002/40011）；
- `OFFLINE` 所有入口已覆盖；
- 未上线 advisory 不产生审批链；
- 单元写权限无 `setting:manage` 残留；
- `git status` 只含本轮文件；
- 无 TODO/占位。

- [ ] **Step 8: 提交**

```bash
git add scripts/demo-lifecycle.sql scripts/verify-lifecycle-ui.mjs scripts/verify-unit-tabs-ui.mjs \
  scripts/verify-attrs-ui.mjs scripts/verify-window-ui.mjs scripts/verify-matrix-ui.mjs \
  scripts/verify-system-workspace-ui.mjs scripts/verify-p1b-ui.mjs scripts/verify-p3-ui.mjs
git add -f docs/design/shots/lifecycle-light.png docs/design/shots/lifecycle-dark.png \
  docs/design/shots/unit-tabs-light.png docs/design/shots/unit-tabs-dark.png \
  docs/design/shots/unit-delete-light.png docs/design/shots/unit-delete-dark.png \
  docs/design/shots/matrix-unit-window-light.png docs/design/shots/matrix-unit-window-dark.png
git add docs/tech-design/发版流水线-技术方案-v1.0.md docs/design/frontend-p1-design.md \
  docs/requirements/未实现清单.md docs/superpowers/plans/2026-11-21-p1-execution-ledger.md
git commit -m "test: lifecycle, unit tabs and window matrix probes with docs closeout"
```

---

## Self-Review

**1. Spec coverage**

| Spec 要求 | 任务 |
|---|---|
| 三态 + V41 迁移 | Task 1 |
| 主运维上线 / 运维组长编辑+下线 / 四类运维单元 | Task 2、Task 6 |
| 未上线 advisory（窗口/封板/测试/安全/其他检查） | Task 3 |
| 九角色校验未上线跳过、上线恢复 | Task 3 |
| 下线冻结 + 清空在途 | Task 2、Task 4 |
| 分阶段 CODING/DE 校验 | Task 5 |
| 单元五页签 / 去掉前置条件 / 窗口移除 | Task 10 |
| 单元窗口创建 + 矩阵管理 | Task 7、Task 10 |
| 单元硬删除 + 墓碑 | Task 8 |
| 系统列表/工作台状态动作 | Task 9 |
| 探针、截图、文档、回归 | Task 11 |

**2. Placeholder scan:** 无 TBD/TODO；错误码、路径、状态值均已写明。

**3. Type consistency:** `SubsystemStatus`、`CapabilitiesView`、`AdmissionFacts.advisory`、`GateView.advisory`、`WindowCheckView.advisory`、`UnitWindowView` 在前后端任务中命名一致；`assertPipelinesAllowed` / `assertUnitsWritable` / `assertCanManageUnits` 在调用任务中使用同一签名。

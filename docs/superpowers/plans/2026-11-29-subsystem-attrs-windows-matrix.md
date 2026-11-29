# 子系统属性 / 发版窗口 / CODING 项目 / 职责矩阵 实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 按 spec `docs/superpowers/specs/2026-11-29-subsystem-attrs-windows-matrix-design.md` 交付四个切片：④系统属性（环境/业务线/级别字典）→①发版窗口（去 GLOBAL、单元级覆盖）→②CODING 项目唯一权威→③职责矩阵（认证层合并）。

**Architecture:** 每切片独立走「迁移+失败测试→实现→全量测试→构建→UI探针→文档→提交」。③ 触碰认证层（`JdbcAuthProvider`）与 `role_permission` 种子裁剪，是唯一高风险切片，放最后。

**Tech Stack:** Spring Boot + MyBatis-Plus + Flyway（下一迁移 V35/V36/V37）、Vue3+TS+Element Plus、JUnit5 真实 MySQL（`release_pipeline_test`）、puppeteer-core 探针（Edge headless 双主题）。

## Global Constraints

- 测试基线 1048 个必须保持全绿；`mvn -o clean test`（首跑需 clean，防 target 陈旧类）；`npm run build`（vue-tsc 严格类型）。
- 每切片提交前 `git status` 只含本切片文件，绝不混提。
- BizException 错误码沿用：参数 40000、状态 40001、冲突 40002、无权限 40009。
- 所有 DDL 英文注释（Flyway 与主机字符集解耦）；审计动作进 `AuditAction` 枚举。
- 探针脚本放 `scripts/verify-*.mjs`，从仓库根跑，截图 `docs/design/shots/` 且 `git add -f`（.gitignore 拦 *.png）。
- 测试造数：jdbc 直插（`givenUser/givenSubsystem/...` helpers 均在既有测试类内）；权限用 `TestUserContext.as(userId, Set.of("ADMIN"), Set.of(权限))`（`allUnits` 不带权限）。

---

### Task 1（切片④-1）：字典域后端（app_dict 表 + DictAppService + Controller）

**Files:**
- Create: `server/src/main/resources/db/migration/V35__app_dict.sql`
- Create: `server/src/main/java/com/sf/release/domain/dict/AppDict.java`
- Create: `server/src/main/java/com/sf/release/infra/repo/DictMapper.java`
- Create: `server/src/main/java/com/sf/release/infra/repo/po/DictPO.java`
- Create: `server/src/main/java/com/sf/release/application/DictAppService.java`
- Create: `server/src/main/java/com/sf/release/web/controller/DictController.java`
- Modify: `server/src/main/java/com/sf/release/common/security/Permissions.java`（加 `DICT_MANAGE`/`WINDOW_MANAGE`，进 `ALL`）
- Create: `server/src/test/java/com/sf/release/dict/DictAppServiceTest.java`、`DictControllerTest.java`

**Interfaces:**
- Produces: `DictAppService.list(String dictType) -> List<DictView>`；`save(SaveCmd) -> DictView`；`delete(long id)`；`record DictView(long id, String dictType, String code, String label, int sort, boolean enabled)`；`record SaveCmd(Long id, String dictType, String code, String label, Integer sort, Boolean enabled)`。Task 2/3 的子系统保存校验消费 `list`。

- [ ] **Step 1: 写失败测试**

`DictAppServiceTest`（`@SpringBootTest @ActiveProfiles("test")`，参照 `settings/SettingsServiceTest` 的 jdbc 造数风格）：

```java
// 关键用例（造数用 JdbcTemplate 直插 app_dict， tearDown DELETE FROM app_dict）:
// 1. list 返回按 (sort, code) 升序
// 2. save 新增：code 重复（同 dict_type）→ BizException 40002 CONFLICT
// 3. save 新增：未知 dict_type（只允许 DEPLOY_ENV/BUSINESS_LINE）→ 40000
// 4. save 更新：改 label 成功
// 5. delete：存在删除成功；不存在 → 40000
// 6. 禁用（enabled=0）的项不出现在 list
```

`DictControllerTest`（MockMvc，参照 `CodingControllerTest`）：GET `/api/v1/dicts?type=` 登录可读；PUT `/api/v1/dicts` 无 `dict:manage` → 40009；有则 200。

- [ ] **Step 2: 跑测试确认失败**

`cd server && mvn -o test -Dtest='DictAppServiceTest'` → 编译失败（类不存在）。

- [ ] **Step 3: 实现**

`V35__app_dict.sql`：

```sql
-- V35 (slice 4): the dictionary domain. deploy_env (multi-select on a subsystem) and
-- business_line (single-select) are governed as dictionaries so the ops master can extend
-- the vendor list without a release. English-only DDL keeps Flyway parsing host-charset-free.
CREATE TABLE app_dict (
  id        BIGINT PRIMARY KEY AUTO_INCREMENT,
  dict_type VARCHAR(32)  NOT NULL COMMENT 'DEPLOY_ENV / BUSINESS_LINE',
  code      VARCHAR(64)  NOT NULL COMMENT 'stored value (CSV element on subsystem.deploy_envs)',
  label     VARCHAR(128) NOT NULL,
  sort      INT          NOT NULL DEFAULT 0,
  enabled   TINYINT(1)  NOT NULL DEFAULT 1 COMMENT '0 = hidden from pickers',
  created_at DATETIME(3) NOT NULL,
  updated_at DATETIME(3) NOT NULL,
  UNIQUE KEY uk_dict (dict_type, code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT INTO app_dict (dict_type, code, label, sort) VALUES
  ('DEPLOY_ENV', 'HUAWEI', '华为云', 1),
  ('DEPLOY_ENV', 'ALI', '阿里云', 2),
  ('DEPLOY_ENV', 'GOOGLE', '谷歌云', 3),
  ('DEPLOY_ENV', 'AWS', '亚马逊云', 4),
  ('DEPLOY_ENV', 'TENCENT', '腾讯云', 5),
  ('DEPLOY_ENV', 'PRIVATE', '私有云', 6);

-- dict:manage / window:manage transitional grant (ADMIN until the duty matrix lands, when
-- the auth provider maps OPS_MASTER onto them).
INSERT INTO role_permission (role, perm) VALUES
  ('ADMIN', 'dict:manage'),
  ('ADMIN', 'window:manage');
```

`AppDict` 领域 record（`domain/dict/`）：`record AppDict(long id, String dictType, String code, String label, int sort, boolean enabled, Instant createdAt, Instant updatedAt)`；工厂校验 `dictType ∈ {DEPLOY_ENV, BUSINESS_LINE}` 否则 IllegalArgumentException。`DictPO`/`DictMapper` 照 `SubsystemPO`/`SubsystemMapper` 模式（`@TableName("app_dict")` + 互转方法）。`DictAppService`：`list` 只回 `enabled=1` 按 `(sort, code)` 排序；`save` upsert（id 空=新增）；`delete` 校验存在；全部记审计 `AuditAction.SETTING_UPDATE`（复用既有平台级动作，objectId=dict_type:code）。`DictController`：

```java
@RestController
@RequestMapping("/api/v1/dicts")
public class DictController {
    // GET  ""            登录可读（无 @RequirePerm）
    // PUT  ""            @RequirePerm(Permissions.DICT_MANAGE)，body = DictAppService.SaveCmd
    // DELETE "/{id}"     @RequirePerm(Permissions.DICT_MANAGE)
}
```

`Permissions.java` 加 `public static final String DICT_MANAGE = "dict:manage";`、`WINDOW_MANAGE = "window:manage";` 并加入 `ALL`（`WindowController` 在 Task 5 才改用它，此处只加常量与种子）。

- [ ] **Step 4: 全量测试绿 + 提交**

`mvn -o test`（1048+新数量全绿）。`git add` 上述文件，提交 `feat: dictionary domain backend`。

---

### Task 2（切片④-2）：subsystem/deploy_unit 三属性后端

**Files:**
- Modify: `server/src/main/resources/db/migration/V35__app_dict.sql`（追加 ALTER 子句到同一迁移——尚未提交过生产，同切片允许）
- Modify: `server/src/main/java/com/sf/release/domain/resource/Subsystem.java`、`infra/repo/po/SubsystemPO.java`、`application/SubsystemAppService.java`（Cmd/View/toView）、`web/dto/SubsystemDtos.java`
- Modify: `server/src/main/java/com/sf/release/domain/resource/DeployUnit.java`、`infra/repo/po/DeployUnitPO.java`、`application/UnitAppService.java`（编辑 Cmd + View 加 `level`/`effectiveLevel`）
- Create: `server/src/test/java/com/sf/release/resource/SubsystemAttrsTest.java`、`server/src/test/java/com/sf/release/resource/UnitLevelTest.java`

**Interfaces:**
- Produces: `SubsystemView` 尾部新增 `List<String> deployEnvs, String businessLine, String level`；`UnitView` 新增 `String level`（自身）与 `String effectiveLevel`（自身空→系统）。Task 3 前端消费。

- [ ] **Step 1: 写失败测试**

`SubsystemAttrsTest` 关键用例（jdbc 造数 + 直调 service）：

```java
// 1. create 带 deployEnvs=[ALI,PRIVATE]、businessLine=ALI、level=L2 → 视图回读一致
// 2. create deployEnvs 含未知 code（XX）→ 40000（提示含 "部署环境"）
// 3. create businessLine 未在字典 → 40000
// 4. create level 非 L1/L2/L3 → 40000；缺省（null）→ 存 L3
// 5. update 三字段全替换：改 envs 覆盖旧值；businessLine 传 null 清空
// 6. 旧调用路径（CreateCmd 三参简写）不受影响 → envs 空、level L3
```

`UnitLevelTest`：

```java
// 1. updateUnit level=L1 → UnitView.level=L1, effectiveLevel=L1
// 2. updateUnit level=null → level=null, effectiveLevel=系统 level（先插系统 L2）
// 3. level 非法值 → 40000
```

- [ ] **Step 2: 跑测试确认失败** → 编译错（record 构造缺新字段）。

- [ ] **Step 3: 实现**

V35 追加：

```sql
ALTER TABLE subsystem
  ADD COLUMN deploy_envs    VARCHAR(256) NULL COMMENT 'CSV of app_dict DEPLOY_ENV codes',
  ADD COLUMN business_line  VARCHAR(64)  NULL COMMENT 'app_dict BUSINESS_LINE code',
  ADD COLUMN level          VARCHAR(8)   NOT NULL DEFAULT 'L3' COMMENT 'L1/L2/L3';

ALTER TABLE deploy_unit
  ADD COLUMN level VARCHAR(8) NULL COMMENT 'NULL = inherit subsystem.level';
```

`Subsystem` record 加三参；`SubsystemAppService`：`CreateCmd`/`UpdateCmd` 尾插字段（保留旧简写构造器，新字段置 null/default）；create/update 里 `validateAttrs(deployEnvs, businessLine, level)`——`level` null → `L3`，非 L1/L2/L3 抛 40000；envs/businessLine 逐 code 对照 `DictAppService.list` 白名单（禁用项同样拒绝），空列表→null 存储。CSV 存储按 `",".join`、读取按 split。`UnitAppService`：编辑 Cmd 加 `String level`（trim 后 null/L1/L2/L3 校验）；`UnitView`/`UnitDetailView` 加 `level` + `effectiveLevel = unitLevel != null ? unitLevel : subsystemLevel`（查 SubsystemMapper）。

- [ ] **Step 4: 全量绿 + 提交**

`mvn -o test` 全绿（受 record 构造变化影响的既有测试按编译错误逐处补参数，语义不变）。提交 `feat: subsystem attrs and unit level backend`。

---

### Task 3（切片④-3）：④前端 + 探针 + 文档

**Files:**
- Modify: `web/src/api/index.ts`（`listDicts/createOrUpdateDict/deleteDict` + subsystem create/update body 加三字段）、`web/src/types.ts`
- Modify: `web/src/views/SubsystemListView.vue`（draft + 列表三列 + 环境多选/业务线/级别筛选）、`web/src/views/SubsystemDetailView.vue`（编辑表单三字段）、`web/src/views/UnitDetailView.vue`（编辑对话框级别 + 详情展示生效级别）、`web/src/views/SettingsView.vue`（字典维护块）
- Create: `scripts/verify-attrs-ui.mjs`、`scripts/demo-attrs.sql`
- Modify: `docs/requirements/未实现清单.md`（新 PART-08 行）、`docs/tech-design/发版流水线-技术方案-v1.0.md`（§8.23 字典与属性）、`docs/design/发版流水线-前端设计.md`（§28）

- [ ] **Step 1: 实现 web（要点）**

- SettingsView「部署环境 / 业务线」块：两列小表格 + 增改删按钮，无 `dict:manage`（`/me` 返回 perms 含判断，沿用现有 settings 块的模式）只读隐藏按钮；复用现有 panel 样式。
- SubsystemListView draft：`deployEnvs: string[]`（el-select multiple，选项来自 `listDicts('DEPLOY_ENV')`）、`businessLine: string`（可空单选）、`level: 'L3'`；列表列：环境显示 label 拼接、筛选 `qs` 传 `envs`/`businessLine`/`level`（后端 `PageQuery` 扩展可选参数，SQL：envs 用 `LIKE CONCAT('%', code, '%')` 的 OR 串——简单包含匹配，够用不做全文）。
- UnitDetailView 编辑对话框加「级别（留空继承系统）」el-select clearable；详情头部展示 `effectiveLevel`。
- **注意**：SubsystemDetailView 编辑若出现 el-input 多 reactive 对象的 TS 推断污染（PART-05 曾遇到），环境/业务线用 el-select/el-cascader 不会触发；级别同。仍报 TS2339 时回退原生 `<input v-model>` + 自绘样式（.override-input 模式）。

- [ ] **Step 2: `npm run build` 绿 + 探针**

`scripts/verify-attrs-ui.mjs`（照 verify-p05-ui.mjs 骨架）：mysql 种子（demo-attrs.sql 插测试系统/单元，finally 清理）；断言：①设置页字典块渲染且能看到「华为云」；②新建系统表单选 ALI+TENCENT、业务线、级别 L2 保存后 API 回读一致；③列表筛选 envs=ALI 命中；④单元编辑级别空→详情展示系统级；⑤0 console error；双主题截图 `attrs-{light,dark}.png`。跑法：`node scripts/verify-attrs-ui.mjs http://127.0.0.1:5173 --shots docs/design/shots`。

- [ ] **Step 3: 文档 + 提交**

未实现清单 PART-08（系统属性）标完成含接口与提交哈希；技术方案 §8.23；前端设计 §28。`git add` 本切片文件（截图 `git add -f`），提交 `feat: subsystem attrs web and dict maintenance`。

---

### Task 4（切片①-1）：窗口两级解析后端（去 GLOBAL、加 UNIT 覆盖）

**Files:**
- Create: `server/src/main/resources/db/migration/V36__window_unit_scope.sql`
- Modify: `server/src/main/java/com/sf/release/domain/window/ReleaseWindow.java`（scope 语义）、`application/WindowService.java`、`web/controller/WindowController.java`、`web/dto/WindowDtos.java`（如无独立 Dtos 则在 Controller 内 record）
- Modify: `server/src/main/java/com/sf/release/application/AdmissionService.java`（plan 改按 item 单元判定）
- Test: `server/src/test/java/com/sf/release/window/WindowUnitScopeTest.java`；改既有 `WindowServiceTest`/`AdmissionServiceTest` 中 GLOBAL 用例

**Interfaces:**
- Produces: `WindowService.effectiveWindowForUnit(long unitId) -> WindowView`（UNIT 覆盖→该单元所属系统窗口→null=恒在外）；`check(unitId, at)` 重载语义变为按单元。`WindowController`：`GET /api/v1/windows/unit/{unitId}`（读生效+自身）、`PUT /api/v1/windows/unit/{unitId}`（写 UNIT 覆盖）、既有 subsystem 端点保留。

- [ ] **Step 1: 写失败测试**

```java
// WindowUnitScopeTest:
// 1. unit 无覆盖、其 subsystem 有窗口 → effectiveWindowForUnit 回系统窗口（inherited=true）
// 2. unit 有 UNIT 覆盖 → 覆盖生效，系统窗口被屏蔽
// 3. 两者皆无 → null（未配置=恒在窗口外需审批）
// 4. check(unitId, at)：覆盖 enabled=0（恒在）→ inWindow=true
// 5. 保存 UNIT 覆盖的 SaveCommand 校验：rule 时间倒序同系统级（复用既有校验）
// 6. GLOBAL 行已删：解析层请求 GLOBAL 窗口 → 视为未配置（不留后门）
// AdmissionServiceTest 追加:
// 7. plan：item 的单元有 UNIT 覆盖窗口，plannedAt 在系统窗口内但在覆盖外 → inWindow=false（整单需审批语义：单 item 发布单即该单元，任一在外即拒免审批）
```

- [ ] **Step 2: 确认失败** → 新方法不存在编译失败。

- [ ] **Step 3: 实现**

`V36__window_unit_scope.sql`：

```sql
-- V36 (slice 1): windows become two-level only - UNIT override -> SUBSYSTEM. The GLOBAL row
-- and its sentinel subsystem_id=0 are removed; the reference column is generalised to scope_id
-- (SUBSYSTEM -> subsystem.id, UNIT -> deploy_unit.id). window_rule/window_exception keep their
-- window_id shape and need no change.
DELETE FROM window_rule  WHERE window_id IN (SELECT id FROM release_window WHERE scope='GLOBAL');
DELETE FROM window_exception WHERE window_id IN (SELECT id FROM release_window WHERE scope='GLOBAL');
DELETE FROM release_window WHERE scope='GLOBAL';
ALTER TABLE release_window
  CHANGE COLUMN subsystem_id scope_id BIGINT NOT NULL DEFAULT 0
    COMMENT 'SUBSYSTEM -> subsystem.id; UNIT -> deploy_unit.id';
-- migrate existing SUBSYSTEM rows onto scope_id (same values, MySQL CHANGE keeps data)
```

（MySQL `CHANGE COLUMN` 保留数据，SUBSYSTEM 行不动即完成迁移；哨兵 0 行已删。）

`WindowService`：删 `GLOBAL_SUBSYSTEM_ID` 解析与 `effectiveWindow(long subsystemId)` 的 GLOBAL 回退；`resolveUnitWindow(unitId)` = `windowMapper.selectByScope("UNIT", unitId)` → 命中即返；未命中查 `deploy_unit.subsystem_id` → `selectByScope("SUBSYSTEM", id)`；save 的 `SaveCommand(scope, scopeId, ...)` 把 `subsystemId` 泛化为 `scopeId`（校验 UNIT 的 scopeId 必须是存在的 deploy_unit、SUBSYSTEM 必须存在 subsystem）。`AdmissionService.plan`：把 `windowService.check(subsystemId, plannedAt)` 改为 `windowService.checkForUnit(item.getUnitId(), plannedAt)`（item 即发布单全部载荷，单单元发布单=逐单元判定即「任一在外→整单审批」的准确实现；多 item 发布任务逐单提交时每个单各自判定）。审计沿用 `WINDOW_UPDATE`。

- [ ] **Step 4: 全量绿 + 提交**

改写受影响既有测试（GLOBAL 用例改为「无窗口=未配置」语义断言）。`mvn -o test` 全绿后提交 `feat: two-level release window with unit override`。

---

### Task 5（切片①-2）：①Controller 权限 + web 窗口块 + ControlView tab 移除 + 探针

**Files:**
- Modify: `web/controller/WindowController.java`（subsystem/unit 端点 `@RequirePerm(WINDOW_MANAGE)`；check 端点登录可读）、`application/WindowService.java`（save/check 的 scope 参数）
- Modify: `web/src/api/index.ts`、`web/src/types.ts`（getWindow(scope,scopeId)/saveWindow/checkWindow）
- Modify: `web/src/views/SubsystemDetailView.vue`（「发版窗口」块）、`web/src/views/UnitDetailView.vue`（「发版窗口」块：自身覆盖+展示生效窗口）、`web/src/views/ControlView.vue`（移除「发布窗口」tab）
- Create: `scripts/verify-window-ui.mjs`、`scripts/demo-window.sql`
- Modify: `docs/requirements/未实现清单.md`（PART-09 行）、`docs/tech-design/...`（§8.1 窗口两节改写 + §8.24）、`docs/design/...`（§29）

- [ ] **Step 1: web 实现（要点）**

- 两处「发版窗口」块组件抽公共：`web/src/components/WindowPanel.vue`，props `{scope:'SUBSYSTEM'|'UNIT', scopeId:number}`；内部规则表（星期 el-select 1-7 + 起止 el-time-picker）、例外表（日期 + OPEN/CLOSED + 可选时段）、enabled 开关、窗口试算（datetime + 提交 check 端点回显在/不在）。UnitDetailView 块头部多一行「未设置时沿用所属系统窗口」+ 展示当前生效窗口摘要（inherited 标记）。
- ControlView：删除「发布窗口」tab 及相关数据加载（保留封板等其余 tab）；路由与菜单无需新条目（入口在详情页）。

- [ ] **Step 2: build + 探针**

`verify-window-ui.mjs`：种子（demo-window.sql：系统 2 建窗口规则周二 22:00-23:00；单元 3 无覆盖）；断言：①单元详情显示「未设置·沿用系统」且生效窗口含周二规则；②给单元写覆盖（周三 10:00-11:00）后生效窗口变覆盖、API `GET /windows/unit/3` 回 scope=UNIT；③试算提交一个周三 10:30 时间 → 在窗口内、一个周二 22:30（此时覆盖屏蔽系统）→ 不在；④无 `window:manage` 用户（种子非 ADMIN）访问只读无保存按钮；⑤0 console error；截图 `window-unit-{light,dark}.png`。

- [ ] **Step 3: 文档 + 提交**

未实现清单 PART-09（窗口两节）+ 技术方案 §8.1 改写（GLOBAL 删除、两级解析）+ 前端设计 §29。提交 `feat: unit-level window management web`。

---

### Task 6（切片②）：CODING 项目唯一权威（后端+web+探针+文档）

**Files:**
- Modify: `server/src/main/java/com/sf/release/application/CodingJobQueryService.java`（删回退）
- Modify: `server/src/main/java/com/sf/release/application/CodingConnAppService.java` + `web/dto/CodingDtos.java`（ConnResponse 删 project 字段暴露？——**保留 DB 列**，仅查询侧不再使用；DTO 的 project 移除以示权威）
- Modify: `web/src/views/SubsystemDetailView.vue`（coding-override 块去掉 project 输入；系统编辑表单 CODING 项目字段加提示「单元构建/部署查询将使用此项目」）
- Modify: 既有 `CodingJobQueryServiceTest`（回退用例改「未绑定→40000」）
- Create: `scripts/verify-coding-project-ui.mjs`
- Modify: `docs/requirements/未实现清单.md`（PART-10 行）、技术方案 §8.22 增补、前端设计 §30

**Interfaces:** 无新接口；`CodingJobQueryService.list` 行为变化是本切片全部交付。

- [ ] **Step 1: 改失败测试**

`CodingJobQueryServiceTest`：原「subsystem 未配置→回退全局连接默认项目」用例改为断言 `BizException(PARAM_INVALID)` 且 message 含「先在系统上绑定 CODING 项目」；新增「子系统连接覆盖的 project 存在但系统未绑定→同样 40000」（证明覆盖 project 不再生效）。

- [ ] **Step 2: 实现**

```java
private String codingProjectOf(long subsystemId) {
    SubsystemPO subsystem = subsystemMapper.selectById(subsystemId);
    String project = subsystem == null ? null : trimToNull(subsystem.getCodingProject());
    if (project == null) {
        throw new BizException(BizError.PARAM_INVALID,
            "所属系统未绑定 CODING 项目，无法查询任务列表；请先在系统上绑定",
            Map.of("subsystemId", subsystemId));
    }
    return project;
}
// 删除 defaultCodingProject() 及其调用点
```

`CodingDtos.ConnResponse` 移除 `project` 字段（连带 `CodingConnAppService` 视图字段与前端 `.coding-override` 表单的 project 输入删除；DB 列 `coding_conn.project` 保留不迁移——连接行仍可带默认项目信息，只是任何查询不再消费）。

- [ ] **Step 3: 全量绿 + build + 探针 + 文档 + 提交**

`mvn -o test`（受 ConnResponse 字段删减影响的用例同步改）；`npm run build`；`verify-coding-project-ui.mjs`：断言 ①覆盖块无「项目」输入；②系统未绑定时单元绑定页任务查询报错 message 含绑定提示；③绑定系统 coding_project 后任务查询 PUT/GET 流转正常；④0 console error；截图 `coding-authority-{light,dark}.png`。文档三处 + 未实现清单 PART-10。提交 `feat: subsystem coding project as sole authority`。

---

### Task 7（切片③-1）：subsystem_role 表 + 角色/权限映射常量 + 仓储

**Files:**
- Create: `server/src/main/resources/db/migration/V37__subsystem_role.sql`
- Create: `server/src/main/java/com/sf/release/domain/matrix/SubsystemRole.java`（角色枚举+约束）
- Create: `server/src/main/java/com/sf/release/infra/repo/SubsystemRoleMapper.java` + `po/SubsystemRolePO.java`
- Create: `server/src/test/java/com/sf/release/matrix/SubsystemRoleMapperTest.java`

**Interfaces:**
- Produces: 枚举 `SubsystemRole`：`PM, PRODUCT, DEV_LEAD, DEV, TEST, OPS_LEAD, OPS_MASTER, PRIMARY_OPS, BACKUP_OPS`（label：项管/产品/研发负责人/研发/测试/运维部门经理/运维组长/主运维/备运维）；静态 `permsOf(String role) -> Set<String>`（Task 8 认证层消费，映射表见 spec）；`SubsystemRoleMapper.selectBySubsystem(long) / selectByUser(String userId) / insert / delete`。

- [ ] **Step 1: 失败测试** — MapperTest：插入/查询/按人反查；PRIMARY_OPS 约束（两行同系统同角色 → 期望 service 层校验，Mapper 层只测 UNIQUE 键存在冲突 500→测试断言 DuplicateKey）。
- [ ] **Step 2: 实现**

```sql
-- V37 (slice 3): the duty matrix. One row = one user holds one role on one subsystem.
CREATE TABLE subsystem_role (
  id           BIGINT PRIMARY KEY AUTO_INCREMENT,
  subsystem_id BIGINT      NOT NULL,
  user_id      VARCHAR(32) NOT NULL,
  role         VARCHAR(16) NOT NULL COMMENT 'PM/PRODUCT/DEV_LEAD/DEV/TEST/OPS_LEAD/OPS_MASTER/PRIMARY_OPS/BACKUP_OPS',
  created_at   DATETIME(3) NOT NULL,
  UNIQUE KEY uk_matrix (subsystem_id, user_id, role),
  KEY idx_matrix_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

`SubsystemRole` enum 携 `Set<String> perms`：

```java
PM(Set.of()), PRODUCT(Set.of()), DEV(Set.of()),
DEV_LEAD(Set.of(TASK_CREATE, ITEM_CREATE, RELEASE_PUBLISH, RELEASE_DAILY, CONTROL_SUBMIT_PROD)),
TEST(Set.of(GATE_TEST_PASS, GATE_TEST_REVOKE)),
OPS_LEAD(Set.of(CONTROL_EXECUTE_PROD, ROLLBACK_CREATE, ROLLBACK_EXECUTE)),
OPS_MASTER(Set.of(CONTROL_EXECUTE_PROD, ROLLBACK_CREATE, ROLLBACK_EXECUTE, DICT_MANAGE, WINDOW_MANAGE)),
PRIMARY_OPS(Set.of(CONTROL_EXECUTE_PROD, ROLLBACK_CREATE, ROLLBACK_EXECUTE)),
BACKUP_OPS(Set.of(CONTROL_EXECUTE_PROD, ROLLBACK_CREATE, ROLLBACK_EXECUTE));
```

- [ ] **Step 3: 绿 + 提交** `feat: duty matrix table and role mapping`。

---

### Task 8（切片③-2）：认证层合并 + 种子裁剪 + 存量测试改写

**Files:**
- Modify: `server/src/main/resources/db/migration/V37__subsystem_role.sql`（追加 `DELETE FROM role_permission WHERE perm IN (...) AND role <> 'ADMIN'` 裁剪 + `user_scope` 无需动——矩阵激活 SUBSYSTEM scope 由 provider 查询即成）
- Modify: `server/src/main/java/com/sf/release/infra/security/JdbcAuthProvider.java`
- Modify: 受影响的全局权限测试（预计集中在 `RerunControllerTest`、`ReleaseControlControllerTest`、`GateControllerTest`、`RollbackControllerTest`、探针性 IT——以 `mvn -o test` 失败清单为准逐个改写为 `subsystem_role` 造数）

**Interfaces:**
- Produces: `CurrentUser` 结构不变（perms 与 scopeUnitIds 合并语义变化）。

- [ ] **Step 1: 写失败测试**

`server/src/test/java/com/sf/release/infra/security/MatrixAuthTest.java`（jdbc 造数直测 provider.authenticate）：

```java
// 1. 用户仅矩阵 DEV_LEAD(系统1) → perms 含 task:create/release:publish，不含 control:execute-prod
// 2. 用户矩阵 OPS_MASTER(系统1) → 含 dict:manage/window:manage
// 3. scope：矩阵任一角色在系统1（其单元 10、11）→ scopeUnitIds 含 10、11（SUBSYSTEM scope 激活）
// 4. 全局 ADMIN 用户 → allUnits=true 不变（超管保留）
// 5. 无矩阵无全局角色 → perms 空 + 无 scope（fail-closed 不变）
// 6. 全局角色用户（裁剪后 OPS 只剩…被裁）+ 矩阵角色并存 → 并集去重
```

- [ ] **Step 2: 实现**

`JdbcAuthProvider.authenticate` 追加（原有全局查询保留）：

```java
// matrix rows -> role -> perms (SubsystemRole), merged into perms;
// matrix subsystem ids -> their deploy_unit ids -> merged into scopeUnitIds;
// (does NOT grant allUnits: only the ADMIN role / an ALL row still does)
List<SubsystemRoleRow> rows = jdbc.query(
    "SELECT subsystem_id, role FROM subsystem_role WHERE user_id = ?", rowMapper, userId);
for (row : rows) {
    perms.addAll(SubsystemRole.valueOf(row.role()).perms());
    scopeUnitIds.addAll(jdbc.queryForList(
        "SELECT id FROM deploy_unit WHERE subsystem_id = ?", Long.class, row.subsystemId()));
}
```

`V37` 追加裁剪：

```sql
-- operations permissions now come from the matrix only; ADMIN stays the superuser.
DELETE FROM role_permission WHERE role <> 'ADMIN';
-- DEV/TEST/OPS/OPS_LEAD/DEPT_MANAGER keep audit-readable roles in user_role but no perm.
```

注意：`OPS_LEAD`→`control:approve`、`DEPT_MANAGER`→`control:approve` 的审批人名单链（`ApprovalService.ensureChain` 按全局 user_role 找审批人）依赖全局角色继续存在——**审批链不在本切片改语义**：`control:approve` 仍由全局 OPS_LEAD/DEPT_MANAGER 名单持有（审批人名单是平台级设置，非矩阵角色），裁剪语句改为排除 `control:approve`：

```sql
DELETE FROM role_permission WHERE role <> 'ADMIN' AND perm <> 'control:approve';
```

（spec 的「非 ADMIN 操作权限裁剪」口径在审批链这里留出豁免，理由：审批人名单是平台级治理，需求 ③ 未把它纳入矩阵九角色。此偏差在未实现清单 PART-11 里如实注明。）

- [ ] **Step 3: 全量测试改写**

`mvn -o clean test` 跑全量，对每个因裁剪失败的用例：测试里给该用户插 `subsystem_role`（或 `TestUserContext.as(userId, Set.of("ADMIN"), ...)` 若测试本意是超管）。预计集中在 redeploy/ReleaseControl/Rollback/Gate 各 Controller 测试与 IT。改写原则：**不改断言语义，只换造数方式**。

- [ ] **Step 4: 绿 + 提交** `feat: duty matrix merged into authentication`。

---

### Task 9（切片③-3）：九角色完备性校验（提交生产）

**Files:**
- Modify: `server/src/main/java/com/sf/release/application/SubmitProdService.java`（submit/resubmit 前校验）
- Create: `server/src/test/java/com/sf/release/matrix/MatrixCompletenessTest.java`

- [ ] **Step 1: 失败测试**

```java
// 1. 系统1矩阵九角色各1人 → submit 正常走完（原有断言不动）
// 2. 缺 OPS_MASTER → BizException 40000，message 含 "运维组长"，Map 含缺失角色列表
// 3. 矩阵全空 → 40000，message 列出全部九角色
// 4. PRIMARY_OPS 有2人合法（校验在保存侧）；完备性只看"至少1人"
```

- [ ] **Step 2: 实现**

```java
// SubmitProdService.submit/resubmit 的 requireAdmitted(plan) 之后、写库之前：
private void requireCompleteMatrix(long subsystemId) {
    List<String> missing = Arrays.stream(SubsystemRole.values())
        .filter(r -> !mapper.existsBySubsystemAndRole(subsystemId, r.name()))
        .map(SubsystemRole::label).toList();
    if (!missing.isEmpty()) {
        throw new BizException(BizError.PARAM_INVALID,
            "发布前请补全该系统的常用角色（职责矩阵）：" + String.join("、", missing),
            Map.of("subsystemId", subsystemId, "missing", missing));
    }
}
```

- [ ] **Step 3: 绿 + 提交** `feat: nine-role completeness gate on prod submit`。

---

### Task 10（切片③-4）：矩阵维护/查询端点 + 用户检索 + web 页 + 探针 + 文档收口

**Files:**
- Create: `server/src/main/java/com/sf/release/application/SubsystemMatrixService.java`、`web/controller/MatrixController.java`、`web/controller/UserSearchController.java`（或并入既有）
- Create: `web/src/views/MatrixView.vue`、路由注册 `web/src/router/index.ts`、菜单项（沿用现有布局菜单模式）
- Modify: `web/src/views/SubsystemDetailView.vue`（矩阵块）
- Create: `scripts/verify-matrix-ui.mjs`、`scripts/demo-matrix.sql`
- Modify: `docs/requirements/未实现清单.md`（PART-11 + 总览）、技术方案 §8.25、前端设计 §31、ledger 追加行

**Interfaces:**
- Produces API：
  - `GET  /api/v1/matrix?subsystemId=` → `[{role, userId, userName}]`（登录+该系统数据范围）
  - `PUT  /api/v1/matrix?subsystemId=` body `{rows:[{role,userId}]}` 整体替换（`setting:manage`）；PRIMARY_OPS>1 → 40000；用户无效 → 40000；记审计 `RESOURCE_UPDATE`
  - `GET  /api/v1/matrix/by-user?keyword=&role=` → `[{subsystemId, subsystemName, role}]`（工号前缀/姓名模糊 + 可选角色过滤；登录可查）
  - `GET  /api/v1/users?keyword=` → `[{id,name,status}]`（同上，供工号输入检索）

- [ ] **Step 1: 失败测试**

`MatrixServiceTest`：保存整体替换/PRIMARY_OPS 限制/无效用户拒绝/按人查询（keyword=工号前缀、姓名、role 过滤）；`MatrixControllerTest`（MockMvc 权限门：PUT 无 setting:manage → 40009）；`UserSearchTest`（keyword 模糊）。

- [ ] **Step 2: 实现 + web**

`AppUserRepository` 加 `search(String keyword)`（`SELECT id,name,status FROM app_user WHERE id LIKE ?%' OR name LIKE ?%... LIMIT 20`，注入转义 `_`/`%`）。MatrixView：两个 tab（按系统：系统检索 + 矩阵表格九行角色 × 成员 chips + 添加成员（el-select remote 调 `/users?keyword=`）+ 保存；按人：keyword 输入 + 角色可选下拉 → 系统列表表格）。SubsystemDetailView 矩阵块复用按系统 tab 的数据源（同 API）。

- [ ] **Step 3: 全量绿 + build + 探针 + 文档 + 提交**

`verify-matrix-ui.mjs`：①按系统查矩阵渲染九角色；②添加成员（种子用户）保存后 API 回读；③PRIMARY_OPS 第二人保存 → 报错提示；④按人查询 keyword+role 命中；⑤提交生产缺角色时阻断 message 含缺失角色（用 demo-matrix.sql 的半矩阵种子走 AdmissionPanel 或直接断言 API）；⑥0 console error；截图 `matrix-{light,dark}.png`。未实现清单总览收口（本批次四 PART 标完成、`role_permission` 豁免注明）。提交 `feat: duty matrix pages and queries`。

---

## Self-Review（已执行）

- **覆盖**：spec 四节 ↔ Task 1-3（④）、4-5（①）、6（②）、7-10（③），含贯穿权限码（Task 1 种子 + Task 7 映射）、完备性校验（Task 9）、用户检索（Task 10）。spec 的「矩阵编辑走 setting:manage」已落实在 Task 10；`control:approve` 豁免偏差在 Task 8 明示并在文档收口注明。
- **占位符**：无 TBD/TODO；每步含可执行命令与关键代码。
- **类型一致性**：`DictView/SaveCmd`（Task 1↔2↔3）、`effectiveWindowForUnit/checkForUnit`（Task 4↔5）、`SubsystemRole.perms`（Task 7↔8）、`/users?keyword=`（Task 10 前端↔后端）已核对一致。
- **已知风险**：Task 8 的存量测试改写量不可预估（以失败清单为准）；Task 3/10 的 el-select TS 推断污染有既定回退方案。

# 系统工作台 / 职责矩阵人员权限 设计

日期：2026-11-29
状态：已实现

## 背景与目标（已确认口径）

本轮三条优化：

1. 系统的**发版窗口**和**级别**从系统详情页移到职责矩阵中查看、配置；系统页展示发版相关信息；布局参考原型（左侧分区、左上系统切换）。
2. 职责矩阵人员变更权限：系统由主运维创建，首次可设项管、研发负责人、运维部门经理、运维组长；后续变更按「上级直管 + 本人移交 + 通知当前成员（不阻塞）」执行；主/备运维在系统中统一视为运维，主备是系统内标识。
3. 系统信息直接在工作台展示，不再层层点入；左上角可切换系统；系统列表页保留为入口。

已确认的实现口径：

- 人员变更**不做审批流**：有权限的人直接改，改完通知「变更前 ∪ 变更后」的成员；有异议线下沟通，不阻塞。
- 创建资格：持有全局 `OPS` / `OPS_LEAD` 角色即可创建，创建人自动成为新系统的主运维。
- 变更权限采用**分层直管**：主运维 → 项管/研发负责人/运维部门经理；运维部门经理 → 运维组长；运维组长 → 主运维/备运维；研发负责人 → 产品/研发/测试；本人可移交自己名下的角色。
- 页面结构采用**列表 + 工作台详情**：列表页负责新建/搜索/进入；工作台左上系统下拉直接切换，页内左侧分区。
- 基础信息编辑权给主运维/运维组长；ADMIN 只保留职责矩阵人员的兜底；级别与窗口由运维组长维护。

## 现状与关键约束

- `SubsystemDetailView.vue`：基本信息 + 系统发版窗口（`WindowPanel`）+ 只读矩阵 + 发布记录 + 单元列表；`/matrix` 按系统 Tab 维护矩阵，保存为**整体替换**且要求 `setting:manage`（`MatrixController`）。
- 级别当前在系统编辑弹窗（`SubsystemDetailView` 的 attrs 对话框）与创建表单里；窗口在系统详情与单元详情各挂一块。
- 认证层 `JdbcAuthProvider` 已把矩阵角色权限和该系统全部部署单元合并进 `CurrentUser`；但 `ScopeGuard.assertSubsystemInScope` 只认单元范围，**对没有部署单元的新系统会拒绝受限用户**。
- 因此新权限不能继续只依赖单元范围：矩阵成员（任意角色）必须能读写本系统矩阵、配置级别/窗口，即使系统还没有单元。

## 权限模型

### 管理关系

| 操作者在本系统的角色 | 可直接改的角色 | 说明 |
|---|---|---|
| `PRIMARY_OPS` 主运维 | `PM` 项管、`DEV_LEAD` 研发负责人、`OPS_LEAD` 运维部门经理 | 创建者自动成为主运维 |
| `OPS_LEAD` 运维部门经理 | `OPS_MASTER` 运维组长 | 部门经理管组长 |
| `OPS_MASTER` 运维组长 | `PRIMARY_OPS` 主运维、`BACKUP_OPS` 备运维 | 主运维至多 1 人 |
| `DEV_LEAD` 研发负责人 | `PRODUCT` 产品、`DEV` 研发、`TEST` 测试 | |
| 本人 | 自己名下的角色 | 只能移交：移除自己 + 新增他人 |
| `ADMIN` | 职责矩阵全部角色 | 兜底；符合「管理员只做人员管理」；每次审计 |

完整替换（管理路径）可以增删他人；不得把自己新增到该角色；本人只能走移交；已在角色中的本人可以保留。本人移交必须满足：

- 操作者当前持有该角色；
- 新集合 = 该角色原有成员（去掉操作者）+ 任意新增的活跃用户；
- 不能移除其他现任成员，不能把自己的工号留在新集合里。

### 创建

- 权限点 `system:create`（V40 授予 `OPS` / `OPS_LEAD`；`ADMIN` 不授予）。
- 创建人写入新系统的 `PRIMARY_OPS` 一行。
- 创建时可选的初始角色：`PM` / `DEV_LEAD` / `OPS_LEAD` / `OPS_MASTER`，均为选填、可多人；`PRODUCT` / `DEV` / `TEST` / `PRIMARY_OPS` / `BACKUP_OPS` 在创建时不可填（创建人已是主运维；其余后续由对应上级维护）。
- 校验：成员必须 `ACTIVE`、同一角色不得重复、C20（创建人+初始角色中同一人不能兼研发与运维）、主运维至多 1 人（创建人）；创建人不得把自己填入 `OPS_LEAD`/`OPS_MASTER`（40000，避免矩阵权限全局合并后自我提权），`PM` 不受此限制。
- 初始角色与系统插入在同一事务；审计一条 `RESOURCE_UPDATE`（含初始角色）。

### 其他系统级配置

- 基础信息（名称、负责人、授权代理、状态、描述、Git 地址、CODING 项目、部署环境、业务线）：本系统 `PRIMARY_OPS` 或 `OPS_MASTER`。
- 级别：本系统 `OPS_MASTER`。
- 发版窗口：沿用 `window:manage`（矩阵 `OPS_MASTER` 获得）；本系统 `OPS_MASTER` 即使系统无单元也可配置。实现上，子系统窗口保存在原有 `window:manage` 之外增加「本系统 `OPS_MASTER` 成员」这一通过条件；单元窗口沿用现有规则。
- 部署单元创建/编辑：本轮不变，仍为 `setting:manage`（见「已接受残留」）。

### 矩阵读取

本系统任一矩阵角色成员、`allUnits` 调用者，或至少一个本系统单元在范围内，即可读取矩阵。无单元系统的主运维/运维组长凭矩阵成员身份可读。

## 数据模型与迁移

不新增表。新增一条迁移：

```sql
-- V40: system creation is an ops responsibility; creation happens before a matrix exists,
-- so the grant must be a platform permission (V38 trimmed only operation grants).
INSERT IGNORE INTO role_permission (role, perm) VALUES
  ('OPS', 'system:create'),
  ('OPS_LEAD', 'system:create');
```

代码侧新增权限点 `Permissions.SYSTEM_CREATE = "system:create"`，加入 `Permissions.ALL`。

## 接口

### 新增

| 接口 | 权限 | 说明 |
|---|---|---|
| `GET /api/v1/subsystems/{id}/capabilities` | 已登录 | 返回当前用户在该系统的可编辑能力 |
| `PUT /api/v1/subsystems/{id}/level` | 本系统 `OPS_MASTER`（ADMIN 不参与） | 级别 `L1/L2/L3`，审计；ADMIN 的兜底只在职责矩阵人员 |
| `PUT /api/v1/matrix/{subsystemId}/roles/{role}` | 管理路径 / 本人移交 / ADMIN | 单角色成员整体替换 |

`CapabilitiesView`：

```json
{
  "editableRoles": ["PM", "DEV_LEAD"],
  "selfRoles": ["DEV"],
  "canEditBaseInfo": true,
  "canEditLevel": true,
  "canEditWindow": true,
  "admin": false
}
```

`editableRoles` 优先于 `selfRoles`：同一角色同时命中时按完整替换处理。

`PUT /matrix/{id}/roles/{role}` 请求体：

```json
{ "userIds": ["01380001", "01380002"] }
```

响应为更新后的完整矩阵（与 `GET /matrix` 同形）。空数组表示清空该角色；`null` 为 40000。

### 修改

- `POST /subsystems`：`@RequirePerm(SYSTEM_CREATE)`；请求新增 `initialRoles: [{role, userId}]`；创建人写 `PRIMARY_OPS`。
- `PUT /subsystems/{id}`：去掉 `@RequirePerm(SETTING_MANAGE)`，改为 `PRIMARY_OPS/OPS_MASTER` 校验；**请求体移除 `level`**（创建时仍可设，默认 L3）。
- `PUT /matrix?subsystemId=`：保留为 ADMIN 兜底批量入口；按每个发生变化的角色写通知与审计。
- `GET /matrix?subsystemId=`：读取范围加入「矩阵成员」与「无单元系统的矩阵成员」规则。

### 错误码

| 场景 | 码 |
|---|---|
| 无权改该角色 / 无权编辑基础信息 / 无权改级别 | 40009 `FORBIDDEN` |
| 本人移交越权（移除他人、保留自己、不持有该角色） | 40000 `PARAM_INVALID` |
| 未知角色、成员不存在/已停用、重复分配 | 40000 |
| 主运维超过 1 人 | 40002 `CONFLICT` |
| C20 同一人兼研发与运维 | 40000 |

## 通知与审计

- 新增事件 `MATRIX_CHANGED("职责矩阵变更", NotificationObjectType.SUBSYSTEM)`；新增对象类型 `SUBSYSTEM`。
- 收件人：`(变更前 ∪ 变更后)` 的成员，排除操作人；空集合不写通知。
- 标题/正文：`系统「X」的「角色」成员已调整`；正文列新增/移除工号与操作人。
- 渠道：站内 + 已配置的企微；写通知失败不影响业务（沿用 `NotificationService`）。
- 去重 `ref`：`role + ":" + 变更时间戳`，保证同一角色多次变更各有一条。
- 通知点击：`SUBSYSTEM` → `/subsystems/{id}?section=matrix`。
- 审计：每次单角色变更一条 `RESOURCE_UPDATE`，before/after 只含该角色的 `{role, userIds}`；创建、级别、窗口沿用现有审计。
- 集合未变化时：不写通知、不写审计、直接返回当前矩阵。
- 变更前 UI 确认文案：「变更立即生效，并将通知该角色的当前成员」。

## 页面

### 系统列表

- 保留现有列表、级别列与筛选。
- 「新建系统」按 `system:create` 显示；创建弹窗增加四个可选初始角色（人员搜索复用现有 `searchUsers`）。
- 创建成功后直接进入新系统工作台。

### 系统工作台 `/subsystems/{id}`

```
┌ [系统 ▾] ELOG-CWSP-CORE     负责人 · 代理 · 级别 L2      [刷新] ┐
├──────────────┬───────────────────────────────────────────────┤
│ 概览          │ 系统摘要                                      │
│ 研发协同源     │ 发版信息：窗口状态 / 封板 / 最近 5 条发布        │
│ 部署单元      │ 矩阵缺位提示                                   │
│ 职责矩阵      │                                               │
│ 部署状态      │                                               │
└──────────────┴───────────────────────────────────────────────┘
```

- 顶部左上系统下拉：可搜索、直接切换（`router.replace`，保留当前分区）；右侧显示负责人/代理/级别徽标（只读，提示「在职责矩阵中配置」）。
- 分区通过 `?section=` 可链接；默认 `overview`。
- **概览**：系统摘要 + 发版信息 + 矩阵缺位提示。
  - 窗口：`POST /api/v1/windows/check {subsystemId}` → 窗口内/外、下一窗口；未配置显示「未配置（视为窗口外）」。
  - 封板：`GET /api/v1/freezes?active=true` 中本系统或全局的生效记录。
  - 最近发布：`GET /api/v1/releases?systemId=&size=5`，链接到发布单。
  - 矩阵缺位：`GET /api/v1/matrix?subsystemId=` 对比九角色，列出空角色。
- **研发协同源**：负责人/代理、Git、CODING 项目、部署环境、业务线、描述；`canEditBaseInfo` 时显示编辑入口（复用现有 attrs 弹窗，去掉级别字段）。
- **部署单元**：现有单元列表与创建入口（创建仍按 `setting:manage` 控制）。
- **职责矩阵**：
  - 顶部「系统发布配置」：级别选择 + 保存（`canEditLevel`）；发版窗口（复用 `WindowPanel`，`canEditWindow`）。
  - 九角色矩阵；`主运维/备运维` 合并为一行「运维」，子块标注「主 / 备」，保留 `PRIMARY_OPS` / `BACKUP_OPS` 存储。
  - 每个底层角色三态：`full`（管理路径/ADMIN，可增删**他人**并保存；不得把自己新增到该角色，已在角色中的本人可以保留，本人移交走 `self` 路径）、`self`（本人持有，仅「移交」动作）、`read`（只读并说明缺少的角色）。
  - 保存按角色调用 `PUT /matrix/{id}/roles/{role}`；保存后刷新矩阵与 capabilities。
- **部署状态**：本系统单元 + `GET /units/{id}/release-summary`（最近版本/时间、占用锁），并发上限 4，仅在首次进入/切换到「部署状态」时加载；不新增批量接口。
- **数据库配置**：二期，不展示。

### `/matrix` 按系统 Tab

- 复用同一 `MatrixPanel` 组件：系统选择、级别/窗口配置、按权限可编辑的矩阵、运维主/备合并。
- 保存改为逐角色保存（不再整体覆盖）。
- 「按人」Tab 不变。

### 通知

- `NotificationsView` 与 `notificationTarget` 增加 `SUBSYSTEM` 分支，跳到工作台矩阵分区。

## 不变项

- C20：同一系统同一人不能兼研发与运维。
- 主运维至多 1 人；备运维不限。
- 开始生产发布前九角色至少各 1 人的门禁不变。
- 单元级发版窗口仍在单元详情维护，继承系统窗口的语义不变。
- 生产发布/回滚/封板/豁免的既有权限不变。
- 不做审批流、不新增待办类型。
- 数据库配置信息仍为二期。

## 测试与验收

后端（真实 MySQL）：

- 权限矩阵表驱动：每个上级可改其目标角色、不可改其他角色；本人移交只能移除自己并新增；本人不能动其他现任；ADMIN 全量兜底。
- 单角色保存只影响该角色；C20、主运维唯一性在变更后的完整矩阵上校验。
- 无单元系统：主运维可读矩阵、运维组长可保存级别/窗口。
- 创建：`system:create` 放行 OPS/OPS_LEAD、拒绝其他；创建人自动主运维；初始角色校验（未知角色、停用、重复、C20、主运维超限）。
- 级别接口：越权 40009、非法 L4 40000、审计。
- 通知：收件人为变更前后并集减操作人；无变化不写；`SUBSYSTEM` 事件与去重键。
- 审计：单角色 before/after、创建含初始角色、级别变更。
- 现有测试更新：整体矩阵保存改为 ADMIN 入口、`UpdateCmd` 移除 level、旧窗口/属性探针。

前端：

- `npm run build` 通过。
- 更新 `verify-matrix-ui` / `verify-attrs-ui` / `verify-window-ui`；新增系统工作台探针（切系统、分区、发版信息、权限态、本人移交）。
- 双主题截图入 `docs/design/shots/`，0 console error。

文档：

- 技术方案新增系统工作台/矩阵权限章节与接口契约；前端设计新增工作台结构；未实现清单登记本轮范围与残留；执行台账追加记录。

## 已接受残留

- 部署单元创建/编辑仍为 `setting:manage`（本轮不下放给主运维/运维组长，避免扩大权限面）。
- 系统基础信息不再由 ADMIN 编辑；ADMIN 仅在矩阵人员上兜底。
- 窗口配置沿用 `window:manage` + 数据范围的既有语义，并补充「本系统 OPS_MASTER 无单元也可配置」；不收紧历史上 `ALL` 范围用户的窗口权限。
- 部署状态使用逐单元 summary 调用（并发 4），当前规模可接受；批量接口后续再做。
- 人员变更只通知、不阻塞，符合本轮确认口径；不提供同意/拒绝状态。
- **ADMIN 批量入口豁免 no-self 校验**：`PUT /api/v1/matrix?subsystemId=`（`setting:manage` / ADMIN 兜底批量入口）
  本轮不追加 no-self 校验；单角色用户路径 `PUT /api/v1/matrix/{subsystemId}/roles/{role}` 对所有操作者
  （含 ADMIN）都已禁止自我新增（40000），已在角色中的本人可以保留。后续如要彻底禁止，可在批量入口复制
  同一 before/after 守卫。这是已记录的决定，不是缺陷。

## 交付切片

1. **后端**：V40、`SYSTEM_CREATE`、创建 + 初始角色、capabilities、单角色矩阵保存 + 权限、级别接口、矩阵读取/窗口的无单元规则、通知与审计、测试。
2. **前端**：系统工作台（切换器 + 分区 + 概览/发版信息）、`MatrixPanel` 复用、列表创建入口与初始角色、属性弹窗去级别、`/matrix` 改造、通知点击。
3. **验证与文档**：探针与截图、技术方案/前端设计/未实现清单/台账。

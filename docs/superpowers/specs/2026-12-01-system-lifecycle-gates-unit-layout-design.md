# 系统上下线、未上线门禁与部署单元布局 设计

日期：2026-12-01
状态：设计确认，待实现

## 背景与目标

本轮三条优化：

1. 运维角色职责调整：主运维负责系统新建后的上线，运维组长负责系统编辑与下线；四类运维角色都可维护本系统的部署单元。
2. 引入系统生命周期：新系统未上线前，窗口、封板、测试、安全及其他检查只提示不阻塞；系统下线后冻结该系统下所有流水线动作。
3. 部署单元详情按原型改为页签布局：一期流水线配置即 CODING 配置，应用配置与部署配置只保留页签占位。

已确认口径：

- 系统状态采用三态：`DRAFT` 未上线 → `ONLINE` 已上线 → `OFFLINE` 已下线；`OFFLINE` 为终态，不可重新上线。
- 新建系统仍只允许平台 `OPS` / `OPS_LEAD`，创建人自动成为新系统 `PRIMARY_OPS`；"主运维-新建"指创建人身份，不新增平台权限点。
- 主运维只负责上线；系统基础信息、级别、系统窗口只由运维组长编辑。
- 四类运维（`OPS_LEAD`、`OPS_MASTER`、`PRIMARY_OPS`、`BACKUP_OPS`）都可新建/编辑/删除本系统部署单元（含二方库 `LIB`）；`ADMIN` 不再兜底。
- 未上线系统允许全部发布类型（含生产发布），所有门禁只提示、不阻塞，也不生成审批链；OA 单号、计划时间等准入字段仍必填。
- 封板在未上线时也只提示。
- 九角色齐全校验在未上线时跳过，上线后恢复。
- 下线前必须先清空在途流水线；下线后任务、变更项、发布、日常、重跑、回滚全部冻结，单元只读。
- 删除部署单元为硬删除；无在途流水线/阻塞变更项/占用锁时才允许，历史记录通过墓碑保留名称快照。
- 单元窗口只在创建单元时可直接设置，之后查看/修改统一进入职责矩阵的系统区。
- 部署单元详情保留五个页签：概述 / 流水线配置 / 应用配置 / 部署配置 / 操作日志。

## 现状与关键约束

- `SubsystemStatus` 只有 `ACTIVE` / `INACTIVE`；`INACTIVE` 目前没有真正拦截流水线，`Subsystem.isActive()` 也未被业务入口使用。
- 系统创建人写入 `PRIMARY_OPS`；`system:create` 由 V40 授予平台 `OPS` / `OPS_LEAD`。
- 基础信息当前由 `PRIMARY_OPS` 或 `OPS_MASTER` 编辑；级别、系统窗口由 `OPS_MASTER` 维护。
- 部署单元创建/编辑、CODING 绑定、环境 DE、流水线参数当前均要求 `setting:manage`。
- 发起上线当前要求 `BUILD` / `TEST_DEPLOY` / `PROD_DEPLOY` 三类绑定和测试 DE、生产族 DE 全部齐备；创建变更项也要求三类绑定。
- 准入判断在 `AdmissionService`，检查/测试门禁在 `GateService`，封板在 `FreezeService`，窗口在 `WindowService`；`admission_snapshot` 记录提交时的门禁事实。
- `SubmitProdService` 有九角色齐全校验。
- 单元详情目前是纵向 `DataSection` 堆叠，含 CODING 绑定、流水线参数、发布前置条件、单元窗口、操作日志；没有删除接口。
- 职责矩阵 `MatrixPanel` 已包含系统级别与系统窗口，尚未包含按单元窗口。

## 状态机与权限

### 系统状态

```
DRAFT（未上线） --上线(PRIMARY_OPS)--> ONLINE（已上线） --下线(OPS_MASTER)--> OFFLINE（已下线，终态）
```

- 新建系统默认 `DRAFT`。
- 迁移：现有 `ACTIVE → ONLINE`，`INACTIVE → OFFLINE`；数据库默认值改为 `DRAFT`。
- 所有状态变更写审计；上线/下线通知本系统矩阵成员（排除操作人）。

### 系统动作

| 动作 | 允许角色 | 状态条件 | 其他条件 |
|---|---|---|---|
| 新建 | 平台 `OPS` / `OPS_LEAD` | — | 创建人自动 `PRIMARY_OPS`；可带初始角色 |
| 上线 | 本系统 `PRIMARY_OPS` | `DRAFT` | 无 |
| 编辑基础信息 / 级别 / 系统窗口 | 本系统 `OPS_MASTER` | 非 `OFFLINE` | 级别与窗口沿用现有 `OPS_MASTER` |
| 下线 | 本系统 `OPS_MASTER` | `ONLINE` | 无在途流水线、无阻塞变更项、无占用锁 |
| 管理矩阵人员 | 沿用上一轮分层直管规则 | 非 `OFFLINE` | 见下 |

矩阵人员管理继续按上一轮的 `SubsystemAuthority.MANAGERS` 执行。系统 `OFFLINE` 后矩阵人员也冻结，不允许再改。

`ADMIN` 仍只做矩阵人员兜底，不参与基础信息、级别、窗口、上线、下线。

### 部署单元动作

| 动作 | 允许角色 | 系统状态 |
|---|---|---|
| 新建 | 本系统四类运维 | `DRAFT` / `ONLINE` |
| 编辑（含状态、CODING 绑定、环境 DE、流水线参数） | 本系统四类运维 | `DRAFT` / `ONLINE` |
| 删除（硬删除） | 本系统四类运维 | `DRAFT` / `ONLINE` |
| 查看 | 有数据范围或矩阵成员身份 | 任意状态 |

`ADMIN` 不再通过 `setting:manage` 维护单元；单元相关写入口改为矩阵运维守卫。

### Capabilities

`GET /subsystems/{id}/capabilities` 增加：

```json
{
  "canOnline": true,
  "canOffline": false,
  "canManageUnits": true,
  "canEditBaseInfo": false
}
```

- `canEditBaseInfo` 改为仅 `OPS_MASTER`。
- `canOnline`：当前用户是本系统 `PRIMARY_OPS` 且状态为 `DRAFT`。
- `canOffline`：当前用户是本系统 `OPS_MASTER` 且状态为 `ONLINE`。
- `canManageUnits`：当前用户是本系统四类运维之一且状态非 `OFFLINE`。

## 未上线门禁：只提示不阻塞

### 适用范围

系统状态为 `DRAFT` 时：

- 发版窗口照常计算，但窗口外不阻塞。
- 封板照常计算，但封板中不阻塞，也不补签。
- 测试门禁照常记录，但测试未通过/撤回不阻塞。
- 安全检查（`SECURITY_DYNAMIC`、`LIB_SECURITY`）照常生成与记录，但不阻塞。
- 其他检查（Sonar、组件漏洞、架构、版本缺陷、AUTO_TEST、DB_NORM）照常生成与记录，但不阻塞。
- `VERIFY` 节点在未上线时直接视为满足。
- `LIB_SECURITY` 节点在未上线时直接视为满足。
- 提交生产不校验九角色完整性。
- 由于窗口/封板/门禁均不阻塞，未上线时不会因此生成审批链。
- OA 单号、计划时间仍必填；它们是准入输入，不是门禁。

上线后立即恢复现有阻塞行为；上线时已经在途的流水线，在下一个门禁判断点按 `ONLINE` 规则处理。

### 实现方式

- 新增集中式 `SubsystemLifecycleService`，提供：
  - `statusOf(subsystemId)`、`statusOfUnit(unitId)`；
  - `isAdvisory(subsystemId)`（`DRAFT` 为 true）；
  - `assertPipelinesAllowed(subsystemId)`（`OFFLINE` 抛 40001/40009）；
  - `assertUnitsWritable(subsystemId)`（`OFFLINE` 抛 40009）；
  - `assertCanOnline` / `assertCanOffline`。
- `AdmissionService` 读取系统状态，给 `AdmissionFacts` 增加 `advisory`；`AdmissionEvaluator` 在 advisory 时返回准入通过，但仍保留实际窗口/封板/门禁/测试事实与原因。
- `admission_snapshot` 增加 `advisory` 列；`AdmissionView`、`GateView`、`WindowCheckView` 回传该标记。
- `GateService.verifySatisfied` / `verifyBlockedReason` 在 advisory 时直接返回通过/无阻塞原因。
- `GateService` 的二方库安全检查节点同样按 advisory 放行。
- `SubmitProdService` 的九角色校验在 advisory 时跳过。
- UI 在发布详情、验证面板、准入面板显示「系统未上线，门禁仅提示」徽标；失败检查仍展示为警告。

## 下线冻结

`OFFLINE` 状态下，以下动作一律拒绝（错误信息提示系统已下线）：

- 新建发布任务；
- 新建变更项；
- 发起上线发布；
- 日常发布；
- 重跑；
- 回滚；
- 恢复执行。

读接口、审计、发布记录仍可访问。停止/退出等清理动作保留，用于处理边界情况，但下线守卫要求先清空在途。

下线守卫检查该系统的全部部署单元：

- 不存在 `PENDING` / `RUNNING` / `PAUSED` 的流水线实例；
- 不存在 `isBlocking()` 的变更项；
- 不存在 `deploy_unit_lock` 占用行。

存在任一项则返回冲突，提示先完成或取消对应发布。

## 分阶段发布配置校验

| 阶段 | 校验 |
|---|---|
| 创建变更项 | `BUILD` 绑定与只读分支；不再要求测试/生产绑定 |
| 发起上线 | `BUILD` + `TEST_DEPLOY` 绑定 + 测试 DE；不要求生产绑定/生产 DE |
| 提交生产 | `PROD_DEPLOY` 绑定 + 生产族（`PROD`/`DR`/`BLUE`）DE；缺失返回 40011，文案提示到「流水线配置」补齐 |
| 日常发布 | `BUILD` + `DAILY_DEPLOY`（缺省回退 `TEST_DEPLOY`）+ 对应 DE；缺失在发起时提示 |

二方库保持自身规则：发起发布要求 `BUILD` 与 `LIB_PUBLISH` 绑定。

页面不再展示「发布前置条件」整块；错误只在对应操作时提示。

## 部署单元页面

### 路由与页签

`/units/{id}?tab=overview|pipeline|app|deploy|audit`，默认 `overview`。

```
[单元名 · 状态 · 所属系统 · owner]        [编辑] [删除]
概述 | 流水线配置 | 应用配置 | 部署配置 | 操作日志
```

- **概述**：基本信息、二方库制品坐标与依赖单元、环境 DE、最近发布摘要。
- **流水线配置**：CODING 任务绑定 + 环境级检查、构建/部署超时、批次顺序；四类运维可编辑。
- **应用配置**：占位页签，显示「二期实现」。
- **部署配置**：占位页签，显示「二期实现」；二方库可显示「不适用」。
- **操作日志**：现有单元审计。

移除：

- 单元详情中的发版窗口面板；
- 发布前置条件块。

### 单元窗口

- 创建单元时可选设置 UNIT 窗口；不设置则继承系统窗口。
- 创建接口接收可选 `window` 对象（启用开关、时区、星期规则）；创建单元、窗口、规则在同一事务。
- 创建后查看/修改进入职责矩阵：矩阵系统区新增「部署单元窗口」，列出每个单元的继承/覆盖状态；`OPS_MASTER` 可编辑或恢复继承，复用 `WindowPanel`。
- 单元窗口编辑仍要求 `window:manage`；创建时的窗口设置属于单元创建权限，四类运维均可。

### 硬删除部署单元

守卫：

- 系统非 `OFFLINE`；
- 单元无 `PENDING` / `RUNNING` / `PAUSED` 流水线；
- 单元无 `isBlocking()` 变更项；
- 单元无 `deploy_unit_lock` 占用。

通过后：

1. 写入 `deleted_unit` 墓碑（id、名称、所属系统、类型、删除人、删除时间）；
2. 删除单元的 `env_de`、`coding_task_binding`、UNIT `release_window` 与规则/例外；
3. 删除 `deploy_unit` 行；
4. 写审计（对象类型 UNIT，包含单元名称与所属系统快照）。

历史发布记录、任务变更项、通知等查询通过墓碑补名称与所属系统，避免悬空。墓碑不参与单元列表与选择器。

## 系统工作台调整

- 概览删除「矩阵缺位 / 九角色齐全」整块。
- 发版信息保留封板与最近发布；窗口状态只读展示，标注「在职责矩阵配置」。
- 页头增加状态徽标与「上线 / 下线 / 编辑」按钮，按 capabilities 显示。
- 上线二次确认：提示上线后门禁开始阻塞。
- 下线二次确认：提示会冻结全部流水线动作，且不可重新上线；服务端冲突时展示在途提示。
- 系统列表状态列改为 未上线 / 已上线 / 已下线，并支持 `status` 筛选。

## 数据模型与迁移

新增 V41（append-only）：

```sql
UPDATE subsystem SET status = 'ONLINE'  WHERE status = 'ACTIVE';
UPDATE subsystem SET status = 'OFFLINE' WHERE status = 'INACTIVE';
ALTER TABLE subsystem MODIFY status VARCHAR(16) NOT NULL DEFAULT 'DRAFT';

ALTER TABLE admission_snapshot
  ADD COLUMN advisory TINYINT(1) NOT NULL DEFAULT 0 COMMENT '1 = system was not online; gates advisory';

CREATE TABLE deleted_unit (
  id           BIGINT PRIMARY KEY,
  subsystem_id BIGINT NOT NULL,
  name         VARCHAR(128) NOT NULL,
  type         VARCHAR(16) NOT NULL,
  deleted_by   VARCHAR(32) NOT NULL,
  deleted_at   DATETIME(3) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

同步修改：

- `SubsystemStatus` 枚举改为 `DRAFT / ONLINE / OFFLINE`，`Subsystem.isOnline()` 替代 `isActive()`。
- 所有按 `ACTIVE/INACTIVE` 处理的字段、测试、种子与文档改为新值。
- `SubsystemPO` 的状态解析保持未知值 fail fast。
- 演示脚本中显式写 `ACTIVE` 的系统改为 `ONLINE`。

## 接口

### 新增

| 接口 | 权限 | 说明 |
|---|---|---|
| `POST /subsystems/{id}/online` | 本系统 `PRIMARY_OPS` | `DRAFT → ONLINE`，审计、通知 |
| `POST /subsystems/{id}/offline` | 本系统 `OPS_MASTER` | `ONLINE → OFFLINE`，守卫在途，审计、通知 |
| `DELETE /units/{id}` | 本系统四类运维 | 硬删除，墓碑与级联清理 |
| `GET /api/v1/windows/subsystem/{subsystemId}/units` | 已登录 | 单元窗口列表（单元 id/名称、生效窗口、是否继承），供职责矩阵展示 |

### 修改

- `GET /subsystems/{id}/capabilities`：增加 `canOnline`、`canOffline`、`canManageUnits`；`canEditBaseInfo` 收窄为 `OPS_MASTER`。
- `PUT /subsystems/{id}`：基础信息守卫改为 `OPS_MASTER`；请求体移除 `status`。
- `POST /units`：增加可选 `window`；写权限改为矩阵运维。
- `PUT /units/{id}`、`PUT /units/{id}/coding-tasks`、`POST /units/{id}/env-des`、`PUT /api/v1/units/{id}/pipeline-config`：写权限改为矩阵运维。
- `GET /subsystems`：支持 `status=DRAFT|ONLINE|OFFLINE`。
- `POST /api/v1/items`、`POST /api/v1/releases/{publishNo}/submit-prod` 等按分阶段校验调整。
- `GET /api/v1/windows/check`、门禁与准入视图增加 `advisory`。

### 错误码

| 场景 | 码 |
|---|---|
| 非本系统主运维上线 / 非本系统运维组长下线 / 非运维成员管理单元 | 40009 `FORBIDDEN` |
| 系统状态不允许该动作（终态下线、重复上线、下线仍有在途） | 40001 `STATE_NOT_ALLOWED` |
| 单元删除存在在途/阻塞/锁 | 40002 `CONFLICT` |
| 分阶段配置缺失（CODING 绑定 / DE） | 40011 `UNIT_NOT_CONFIGURED` |

## 通知与审计

- 新增通知事件：`SUBSYSTEM_ONLINE("系统上线", SUBSYSTEM)`、`SUBSYSTEM_OFFLINE("系统下线", SUBSYSTEM)`。
- 收件人：该系统矩阵成员，排除操作人；空集合不写。
- 点击目标：`/subsystems/{id}`。
- 新增审计动作：`SYSTEM_ONLINE("系统上线")`、`SYSTEM_OFFLINE("系统下线")`、`RESOURCE_DELETE("删除资源")`。
- 上下线审计记录 before/after 状态；删除单元审计带名称、所属系统与类型快照。

## 页面

### 系统列表

- 状态列三态与筛选。
- 新建按钮仍按 `system:create` 显示。
- 行内不新增上下线按钮，统一在工作台页头操作。

### 系统工作台

- 右上/页头状态徽标与操作按钮。
- 概览移除矩阵缺位。
- 职责矩阵增加「部署单元窗口」。

### 部署单元详情

- 五页签布局。
- 编辑/删除按钮按 `canManageUnits` 显示；系统 `OFFLINE` 时隐藏。
- 删除确认框提示不可恢复；服务端返回在途冲突时展示具体原因。

### 职责矩阵

- 系统级别、系统窗口保持不变。
- 新增单元窗口列表与编辑入口。
- 矩阵人员区域不变。

## 测试与验收

后端（真实 MySQL）：

- 状态迁移与三态解析；新建系统默认 `DRAFT`。
- 上线/下线权限与状态条件；下线在途守卫；`OFFLINE` 终态。
- 未上线 advisory：窗口外、封板、测试失败、检查失败均不阻塞；`VERIFY`/`LIB_SECURITY` 放行；九角色校验跳过。
- 上线后同一场景恢复阻塞与九角色校验。
- `OFFLINE` 冻结任务、变更项、发布、日常、重跑、回滚、恢复。
- 四类运维单元 CRUD；`ADMIN` 不再可写单元；`OFFLINE` 单元只读。
- 硬删除守卫、墓碑写入、级联清理、历史记录名称回填。
- 分阶段 CODING/DE 校验：创建变更项、发起上线、提交生产、日常发布。
- 单元创建携带窗口；矩阵单元窗口读取。
- 通知收件人与审计。

前端：

- `npm run build` 通过。
- 探针覆盖：系统上下线、门禁仅提示徽标、五页签、矩阵单元窗口、单元删除成功/冲突、`OFFLINE` 只读。
- 双主题截图入 `docs/design/shots/`，0 console error。

文档：

- 本 spec。
- 技术方案新增生命周期、advisory、分阶段校验、单元删除章节。
- 前端设计新增五页签、矩阵单元窗口、上下线操作。
- 未实现清单登记本轮范围与残留；执行台账追加记录。

## 已接受残留

- 应用配置、部署配置只保留页签，二期实现。
- 单元删除为硬删除；历史记录通过墓碑名称快照保留，单元详情本身不可再访问。
- 单元窗口仅创建时可设置，之后必须进入职责矩阵维护；其他运维角色（非 `OPS_MASTER`）不能改窗口。
- 未上线时所有门禁只提示，不生成审批链；如后续需要"提示但仍审批"，需另立规则。
- 系统 `OFFLINE` 为终态，不提供恢复；恢复只能新建系统。
- 下线守卫要求无在途；不提供强制下线。
- 九角色齐全的服务端校验保留到上线后；未上线不校验。
- 矩阵人员管理在 `OFFLINE` 后冻结，不再允许改人。
- 系统列表不提供行内上下线快捷操作。

## 交付切片

1. **后端生命周期**：V41、三态、集中式守卫、上下线接口/权限、系统编辑权限收窄、审计与通知、测试。
2. **后端门禁与冻结**：advisory 事实、快照、准入/VERIFY/LIB_SECURITY、九角色跳过、下线冻结、分阶段配置校验、测试。
3. **后端单元权限与删除**：矩阵运维守卫、单元窗口创建、墓碑表、删除接口与级联、单元窗口列表接口、测试。
4. **前端系统工作台**：状态徽标、上下线/编辑按钮、概览调整、列表筛选、门禁提示。
5. **前端单元页与矩阵**：五页签、创建窗口、矩阵单元窗口、删除入口。
6. **验证与文档**：探针、截图、技术方案/前端设计/未实现清单/台账。

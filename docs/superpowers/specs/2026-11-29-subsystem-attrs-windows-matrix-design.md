# 子系统属性 / 发版窗口 / CODING 项目绑定 / 职责矩阵 设计

日期：2026-11-29。承接一期收口后（缺口清零、7bb932d）的优化批次，四个独立切片，交付顺序 ④→①→②→③。

## 背景与需求口径（已与需求方逐条确认）

1. **① 发版窗口**：去掉全局窗口；只保留系统级 + 部署单元级（单元未设置沿用系统），由「运维组长」维护，设置入口分布在系统详情页与单元详情页（不集中）。发布单含多单元时任一单元的有效窗口不满足 → 整单需审批。
2. **② CODING 项目绑定**：系统绑定的 `coding_project` 是唯一权威；单元的 CODING 构建/部署任务查询一律用它，子系统连接覆盖的 project 不再生效；系统未绑定时直接报错，不回退连接默认项目。
3. **③ 职责矩阵**：系统级九角色（PM/PRODUCT/DEV_LEAD/DEV/TEST/OPS_LEAD/OPS_MASTER/PRIMARY_OPS/BACKUP_OPS），新建系统时可填可空。操作权限由矩阵驱动（认证层合并方案）；提交生产前九角色每角色至少 1 人；主运维至多 1 人，其余可多人。查询：按系统查矩阵 + 按工号/姓名+角色（可选）查相关系统。
4. **④ 系统属性**：部署环境（多选）与业务线（单选）用**设置页可维护的字典**（仅运维组长可增删改）；级别 L1–L3 必填默认 L3，并下沉到部署单元（未设置取系统值）；均支持列表筛选；级别仅展示与筛选不参与门禁。

## 贯穿机制：过渡权限码

新增权限码 `dict:manage`（字典维护）、`window:manage`（窗口维护）。过渡期 Flyway 种子授予 ADMIN；③ 落地后由认证层把 `OPS_MASTER`（运维组长）自动映射到这两个码——最终态：字典/窗口权限只来自矩阵的运维组长角色 + 全局 ADMIN 超管。④ 与 ① 先行交付时用该码守门，不依赖 ③。

---

## 切片 ④：系统属性扩展（部署环境 / 业务线 / 级别）

### 数据模型

- 新表 `app_dict`（迁移 V35）：`id`、`dict_type`（`DEPLOY_ENV` | `BUSINESS_LINE`）、`code`（存储值）、`label`（展示名）、`sort`、`enabled`；UNIQUE(`dict_type`,`code`)。种子预置：`DEPLOY_ENV` 至少 HUAWEI/ALI/GOOGLE/AWS/TENCENT/PRIVATE（可运维组长再增删）；`BUSINESS_LINE` 空表起步由运维组长维护。
- `subsystem` 新列：`deploy_envs` VARCHAR（字典 code 的 CSV，多选）、`business_line` VARCHAR（字典 code，可空）、`level` VARCHAR NOT NULL DEFAULT 'L3'（L1/L2/L3）。
- `deploy_unit` 新列：`level` VARCHAR NULL（NULL = 继承系统；读侧计算生效级别，不落库）。
- 字典校验：保存系统时 `deploy_envs`/`business_line` 的每个 code 必须存在于启用字典项，否则参数错误。

### 后端

- `DictAppService` + `DictController`：`GET /api/v1/dicts?type=`（登录可读，供下拉）；增删改（含排序）要求 `dict:manage`。
- `SubsystemAppService` Create/UpdateCmd 增三字段与校验；`SubsystemDtos` 视图带三字段；`deploy_unit` 编辑 Cmd 增可空 `level`，单元视图带自身 + 生效级别。
- 审计：字典增删改与系统属性变更各记一行。

### 前端

- SettingsView 新「部署环境 / 业务线」字典维护块（无 `dict:manage` 者只展示）；新建/编辑系统表单加三字段（环境多选、业务线单选、级别单选默认 L3）；系统列表加三列并可筛选（环境按 CSV 包含）；单元编辑对话框加级别（空=继承），单元详情展示生效级别。

---

## 切片 ①：发版窗口改造（去 GLOBAL，加单元级）

### 数据模型与解析

- 迁移 V36：`release_window` 删除 `scope='GLOBAL'` 行；引用列改为 `scope_id`（`scope='SUBSYSTEM'` → 系统 id；`scope='UNIT'` → 单元 id）；`window_rule`、`window_exception` 结构不变（仍按 `window_id` 关联）。
- `WindowService.effectiveWindow(unitId)`：单元覆盖 → 所属系统窗口 → 都没有 = 恒在窗口外（需审批，沿用现有未配置语义）。删除全局解析与 GLOBAL 回退。
- 窗口试算端点按新两级口径调整（输入系统或单元 + 时间，输出在/不在窗口内及命中的规则）。

### 提交生产判定

- `AdmissionService` 提交生产时对发布单内**每个单元**以其有效窗口判定计划生产时间；`in_window` = 所有单元均在窗口内；任一单元在外 → 整单需审批。快照记录聚合结论 + 违规单元清单（缺失角色式报错同风格）。执行阶段不重算（维持现状）。

### 前端

- 系统详情页、单元详情页各新增「发版窗口」块：规则编辑（星期+起止时间，跨午夜合法）、例外日期（OPEN/CLOSED）、窗口试算；单元块仅维护该单元覆盖（并显示「未设置沿用系统」当前生效窗口）。ControlView 的「发布窗口」集中 tab 移除。
- 维护权限 `window:manage`（过渡期 ADMIN，③ 后运维组长）。AdmissionPanel 的「窗口内免审批 / 窗口外需审批」文案与行为不变。

---

## 切片 ②：CODING 项目绑定权威

- `CodingJobQueryService.listJobs`：project 只取 `subsystem.coding_project`；未绑定 → 参数错误（提示「先在系统上绑定 CODING 项目」），删除「连接默认项目」回退分支。
- 子系统连接覆盖（PART-05 `.coding-override`）：前端去掉 project 输入；后端连接解析不再读覆盖行的 project（地址/team/凭证照旧）。
- 系统表单的 CODING 项目字段加提示文案（不强制必填，未绑定时单元侧查询报错兜底）。
- 现有依赖回退语义的测试同步改写为「未绑定报错」。

---

## 切片 ③：职责矩阵（认证层合并）

### 数据模型

- 迁移 V37 新表 `subsystem_role`：`id`、`subsystem_id`、`user_id`、`role`；UNIQUE(`subsystem_id`,`user_id`,`role`)。角色枚举九值：`PM`(项管)、`PRODUCT`(产品)、`DEV_LEAD`(研发负责人)、`DEV`(研发)、`TEST`(测试)、`OPS_LEAD`(运维部门经理)、`OPS_MASTER`(运维组长)、`PRIMARY_OPS`(主运维)、`BACKUP_OPS`(备运维)。
- 保存约束（C20）：同一系统内同一人不能同时持研发角色（`DEV_LEAD`/`DEV`）与运维角色（`OPS_LEAD`/`OPS_MASTER`/`PRIMARY_OPS`/`BACKUP_OPS`），否则 40000；全局拦截器只看平台角色，看不到矩阵角色，因此必须由矩阵保存守住。
- 保存约束：`PRIMARY_OPS` 每系统至多 1 人（重复保存 = 换人）；其余角色可多人。用户必须是 `app_user` 有效账号。

### 认证层合并（核心机制）

- `JdbcAuthProvider` 解析用户有效权限 = 全局角色权限 ∪ 各系统角色映射权限；矩阵权限**钉在该系统的数据范围**：同时激活 `user_scope` 已有但未解析的 `SUBSYSTEM` scope 类型——用户在某系统担任任意角色即展开该系统全部单元的可读范围。
- 角色→权限映射（常量表，`SubsystemRoles`）：
  - `DEV_LEAD` → `task:create`、`item:create`、`release:publish`（测试/开发）、`release:daily`、`control:submit-prod`
  - `TEST` → `gate:test-pass`、`gate:test-revoke`
  - `OPS_LEAD`/`OPS_MASTER`/`PRIMARY_OPS`/`BACKUP_OPS` → `control:execute-prod`、`rollback:create`、`rollback:execute`；其中 `OPS_MASTER` 额外 `dict:manage`、`window:manage`
  - `PM`/`PRODUCT`/`DEV` → 无操作权限码（查看由数据范围覆盖）
- 全局权限收敛：迁移裁剪 `role_permission` 种子中非 ADMIN 的操作权限；ADMIN 保留超管不动。现有依赖全局 OPS 等操作权限的测试改写为矩阵造数（`TestUserContext` + `subsystem_role` 插入）。
- `PermissionInterceptor` 语义与 fail-closed 数据范围逻辑不变。

### 完备性校验

- 提交生产申请（submit-prod）时校验该系统九角色每角色至少 1 人；缺角色即拒绝并列出缺失角色名。矩阵为空 = 全缺 = 拒绝。

### 查询与维护

- 新路由「职责矩阵」页：① 按系统：选系统出矩阵表（角色 × 成员，可增删成员，工号输入带用户检索）；② 按人：工号/姓名 + 角色（可选）→ 该用户担任（该角色）的系统列表。系统详情页同步展示矩阵块（同一数据源）。
- 新用户检索端点 `GET /api/v1/users?keyword=`（工号前缀或姓名模糊，登录可查，仅返回 id/name/status）。
- 维护权限：矩阵编辑走现有 `setting:manage`（平台管理员维护矩阵本身），不随 ③ 收敛——与字典/窗口的运维组长口径刻意区分：矩阵是权限的源头，由平台管理员守门；字典/窗口是运维组长治理其专业域。

---

## 横切与交付纪律

- 每切片独立走：迁移 + 失败测试 → 实现 → 全量 `mvn -o test` 绿 → `npm run build` 绿 → UI 探针（双主题 0 console error）+ 截图 → 文档（未实现清单新 PART 行 + 技术方案新小节）→ 独立提交。
- 提交前逐切片核对 `git status` 只含本切片文件。
- 风险与依赖：③ 触碰认证与 1048 个存量测试，是唯一高风险切片，放在最后并单独预留测试改写工作量；④① 的过渡权限码到 ③ 收敛后生效于运维组长，届时补一条端到端断言。
- 明确不做：角色→权限矩阵的前端可视化编辑（映射是代码常量）；字典多语言；级别参与任何门禁；窗口集中管理页回归。

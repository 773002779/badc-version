import { ApiError, api, currentUser, qs } from './http'
import type {
  AdmissionView,
  ApprovalSettingView,
  ApproverSettingView,
  ArchiveResult,
  AuditFilter,
  AuditPage,
  BindingView,
  CapabilitiesView,
  CodingConnView,
  CodingJobView,
  CodingProbeView,
  ControlResult,
  CreateSubsystemBody,
  DailyDetailView,
  DailyPage,
  DailyStartResult,
  EmergencyResult,
  EnvDeView,
  ExecuteResult,
  FreezeView,
  GateSettingView,
  ItemGate,
  ItemView,
  DictView,
  LibDependentsView,
  LockSettingView,
  MatrixRowView,
  MatrixUserRowView,
  MeView,
  NotificationPage,
  NotificationSettingView,
  PageResult,
  PipelineConfigView,
  RedeployResultView,
  ReleaseDetail,
  ReleaseRecord,
  ReleaseRecordRow,
  RollbackResult,
  RollbackVersions,
  SubsystemStatus,
  SubsystemView,
  TaskLogView,
  TaskDetailView,
  UnitReleaseSummaryView,
  TaskView,
  TodoBoardView,
  UnitView,
  UnitWindowInput,
  UnitWindowView,
  UserBriefView,
  WaiverSettingView,
  WindowCheckView,
  WindowView
} from './types'

// ---------------------------------------------------------------- subsystems
export const listSubsystems = (
  params: {
    pageNo?: number
    pageSize?: number
    keyword?: string
    /** Slice 4: the CSV `LIKE` filters of the list page (a single code each). */
    env?: string
    businessLine?: string
    level?: string
    /** The lifecycle filter (three states); omitted = every state. */
    status?: SubsystemStatus
  } = {}
) => api<PageResult<SubsystemView>>(`/subsystems${qs({ pageNo: 1, pageSize: 50, ...params })}`)

export const getSubsystem = (id: number) => api<SubsystemView>(`/subsystems/${id}`)

/**
 * The caller's capabilities on one subsystem (workspace design §「接口」): which matrix roles are
 * editable or handover-only, and whether base info / level / window may be edited. Readable by
 * every authenticated caller — an unrelated employee simply sees an all-false answer.
 */
export const getCapabilities = (id: number) =>
  api<CapabilitiesView>(`/subsystems/${id}/capabilities`)

/** Changes the subsystem's level alone (`OPS_MASTER` of this system only); audited server-side. */
export const saveLevel = (id: number, level: string) =>
  api<void>(`/subsystems/${id}/level`, { method: 'PUT', body: JSON.stringify({ level }) })

export const createSubsystem = (body: CreateSubsystemBody) =>
  api<number>('/subsystems', { method: 'POST', body: JSON.stringify(body) })

/**
 * `DRAFT` → `ONLINE` (该系统的 PRIMARY_OPS). The state gate is server-side: a repeat online is
 * 40001, a non-owner is 40009.
 */
export const onlineSubsystem = (id: number) =>
  api<void>(`/subsystems/${id}/online`, { method: 'POST' })

/**
 * `ONLINE` → `OFFLINE` (该系统的 OPS_MASTER). Terminal and freezing: a system with in-flight
 * pipelines answers 40002 with the operator-facing reason (the page shows its message).
 */
export const offlineSubsystem = (id: number) =>
  api<void>(`/subsystems/${id}/offline`, { method: 'POST' })

/**
 * Whole-form replace (as the backend defines it): the subsystem's system id cannot change. The
 * lifecycle `status` is not part of the body any more — each transition has its own endpoint.
 */
export const updateSubsystem = (
  id: number,
  body: {
    name: string
    ownerId: string
    agentId?: string
    description?: string
    gitUrl?: string
    codingProject?: string
    /**
     * Slice 4: the two dictionary attributes always travel on the edit save — the backend
     * replaces them as a whole, so omitting them would clear them. Level is not part of this
     * body: it has its own `PUT /subsystems/{id}/level` endpoint (OPS_MASTER only).
     */
    deployEnvs?: string[]
    businessLine?: string
  }
) => api<void>(`/subsystems/${id}`, { method: 'PUT', body: JSON.stringify(body) })

// -------------------------------------------------------------- dictionaries (slice 4-1)
//
// The picker read any logged-in employee can call; the two mutations need `dict:manage`.
// `listDicts` returns only the enabled entries — the same whitelist the subsystem save checks.
// `includeDisabled = true` is the settings-page maintenance read and needs `dict:manage`
// (the endpoint answers 40009 without it), so disabled rows can be re-enabled or deleted.

export const listDicts = (type: string, includeDisabled = false) =>
  api<DictView[]>(
    `/api/v1/dicts${qs({ type, includeDisabled: includeDisabled ? 'true' : undefined })}`
  )

/** Upsert one entry (a null id = insert); `dict:manage`. */
export const createOrUpdateDict = (body: {
  id?: number | null
  dictType: string
  code: string
  label: string
  sort?: number | null
  enabled?: boolean | null
}) => api<DictView>('/api/v1/dicts', { method: 'PUT', body: JSON.stringify(body) })

/** Removes one entry; systems that still reference the code keep their stored value. */
export const deleteDict = (id: number) =>
  api<void>(`/api/v1/dicts/${id}`, { method: 'DELETE' })

// --------------------------------------------------------------------- units
export const listUnits = (
  params: {
    pageNo?: number
    pageSize?: number
    keyword?: string
    subsystemId?: number
    type?: string
    module?: string
    tag?: string
  } = {}
) => api<PageResult<UnitView>>(`/units${qs({ pageNo: 1, pageSize: 100, ...params })}`)

export const getUnit = (id: number) => api<UnitView>(`/units/${id}`)

/**
 * The unit's release summary (PART-01 design §1): the newest successful production deploy and the
 * current lock row, for the unit list's three columns. Read-only and unit-scoped; the page calls
 * it per row best-effort, a failure renders `—`.
 */
export const getUnitReleaseSummary = (id: number) =>
  api<UnitReleaseSummaryView>(`/units/${id}/release-summary`)

export const updateUnit = (
  id: number,
  body: {
    name: string
    ownerId: string
    type?: string
    du?: string
    frameworkTemplate?: string
    branchMode?: string
    status?: string
    description?: string
    modulePath?: string
    deployType?: string
    imageType?: string
    imageName?: string
    module?: string
    tag?: string
    /** LIB only: required by the backend for a LIB and ignored for a UNIT. */
    artifactGroupId?: string
    artifactArtifactId?: string
    /**
     * Slice 4-2: the unit's own level (L1/L2/L3). The backend replaces the whole form, so the
     * page always sends it — `undefined` clears the own level and the unit inherits the
     * subsystem's again; an out-of-vocabulary value answers 40000.
     */
    level?: string
  }
) => api<void>(`/units/${id}`, { method: 'PUT', body: JSON.stringify(body) })

export const createUnit = (body: {
  subsystemId: number
  name: string
  ownerId: string
  type?: string
  du?: string
  frameworkTemplate?: string
  branchMode?: string
  modulePath?: string
  deployType?: string
  imageType?: string
  imageName?: string
  /** LIB only: required by the backend for a LIB and ignored for a UNIT. */
  artifactGroupId?: string
  artifactArtifactId?: string
  /**
   * Task 7: the optional unit-scope window created with the unit. Omit the whole field for an
   * inherited unit — the backend would treat an empty object as a configured but never-open window.
   */
  window?: UnitWindowInput
}) => api<number>('/units', { method: 'POST', body: JSON.stringify(body) })

/**
 * Hard-deletes a unit with no in-flight work. The system's duty matrix authorises it (40009 when
 * the caller is not an ops member or the system is `OFFLINE`); an in-flight pipeline, a blocking
 * item or a held lock answers 40002 with its own operator-facing message.
 */
export const deleteUnit = (id: number) => api<void>(`/units/${id}`, { method: 'DELETE' })

export const listCodingTasks = (unitId: number) =>
  api<BindingView[]>(`/units/${unitId}/coding-tasks`)

/** Candidate jobs of the system's CODING project (BUILD or DEPLOY namespace). */
export const listCodingJobs = (unitId: number, taskKind: string) =>
  api<CodingJobView[]>(`/units/${unitId}/coding-jobs${qs({ taskKind })}`)

export const bindCodingTasks = (
  unitId: number,
  bindings: Array<{ taskKind: string; taskId: string; paramsJson?: string | null }>
) =>
  api<void>(`/units/${unitId}/coding-tasks`, {
    method: 'PUT',
    body: JSON.stringify({ bindings })
  })

export const listEnvDes = (unitId: number) => api<EnvDeView[]>(`/units/${unitId}/env-des`)

export const addEnvDe = (
  unitId: number,
  body: {
    envKind: string
    deName: string
    envTag?: string
    resourceName?: string
    codingDeployTarget?: string
    deployBatchNo?: number
  }
) => api<number>(`/units/${unitId}/env-des`, { method: 'POST', body: JSON.stringify(body) })

// ------------------------------------------- unit pipeline config (P6-C)

/**
 * The unit's pipeline configuration (design §3). A unit that never saved it answers the documented
 * defaults with `configured:false`. Requires `setting:manage`; a non-manage caller is rejected.
 */
export const getPipelineConfig = (unitId: number) =>
  api<PipelineConfigView>(`/api/v1/units/${unitId}/pipeline-config`)

/**
 * Full replacement of the four settings. The fields travel as strings because that is the request
 * contract (the server parses and range-checks them: 5–240 / 1–120 / FORWARD|REVERSE); a rejected
 * value answers 40000 with the server's Chinese message.
 */
export const savePipelineConfig = (
  unitId: number,
  body: {
    envChecksEnabled: string
    buildTimeoutMinutes: string
    deployTimeoutMinutes: string
    batchOrder: string
  }
) =>
  api<PipelineConfigView>(`/api/v1/units/${unitId}/pipeline-config`, {
    method: 'PUT',
    body: JSON.stringify(body)
  })

// ------------------------------------------------- second-party library (P6-A)
/**
 * The documented dependents heuristic of a LIB unit: deployment units of the same system whose
 * `modulePath` equals the library's artifactId. A non-LIB unit answers 40001.
 */
export const getLibDependents = (unitId: number) =>
  api<LibDependentsView>(`/api/v1/libs/${unitId}/dependents`)

// --------------------------------------------------------------------- tasks
export const listTasks = (
  params: { pageNo?: number; pageSize?: number; subsystemId?: number; status?: string; keyword?: string } = {}
) => api<PageResult<TaskView>>(`/tasks${qs({ pageNo: 1, pageSize: 20, ...params })}`)

export const getTask = (id: number) => api<TaskDetailView>(`/tasks/${id}`)

export const listTaskItems = (id: number) => api<ItemView[]>(`/tasks/${id}/items`)

export const createTask = (body: {
  name: string
  subsystemId: number
  planFinishDate?: string
  purpose?: string
}) => api<number>('/tasks', { method: 'POST', body: JSON.stringify(body) })

export const addTaskMembers = (
  id: number,
  members: Array<{ userId: string; role: string }>
) => api<void>(`/tasks/${id}/members`, { method: 'POST', body: JSON.stringify({ members }) })

// --------------------------------------------------------------------- items
export const createItem = (body: {
  taskId: number
  unitId: number
  version: string
  planReleaseDate: string
}) => api<{ itemId: number; crid: string }>('/api/v1/items', { method: 'POST', body: JSON.stringify(body) })

export const publishItem = (itemId: number) =>
  api<{ publishNo: string; pipelineNo: string }>(`/api/v1/items/${itemId}/publish`, { method: 'POST' })

// -------------------------------------------------------------- daily (P5-A)

/**
 * Starts one daily release of the 变更项. It creates no 发布单, takes no unit lock and never
 * changes the item status, so the same item may be started several times in parallel.
 */
export const startDaily = (itemId: number) =>
  api<DailyStartResult>(`/api/v1/items/${itemId}/daily`, { method: 'POST' })

/** One page of the item's daily records, newest first (`page`/`size` are the server's names). */
export const listDaily = (itemId: number, page = 1, size = 10) =>
  api<DailyPage>(`/api/v1/items/${itemId}/daily${qs({ page, size })}`)

/** One daily instance with its nodes, tasks and engine log links. */
export const getDaily = (pipelineNo: string) =>
  api<DailyDetailView>(`/api/v1/daily/${pipelineNo}`)

// ------------------------------------------------------------------ releases
export const getRelease = (publishNo: string) => api<ReleaseDetail>(`/api/v1/releases/${publishNo}`)

/**
 * The global 发布记录 list; every filter except the page is optional (server-side data scope).
 * This endpoint alone names its page parameters `page`/`size` (design §4); the older lists use
 * `pageNo`/`pageSize`, so the mapping stays in this one function.
 */
export const listReleases = (
  params: {
    page?: number
    size?: number
    keyword?: string
    status?: string
    systemId?: number
    unitId?: number
  } = {}
) =>
  api<PageResult<ReleaseRecordRow>>(
    `/api/v1/releases${qs({ page: 1, size: 20, ...params })}`
  )

export const getReleaseRecords = (publishNo: string) =>
  api<ReleaseRecord[]>(`/api/v1/releases/${publishNo}/records`)

/** Resumes a paused execution; the backend rejects it when the gate is not satisfied. */
export const resumeRelease = (publishNo: string) =>
  api<{ publishNo: string; pipelineNo: string; status: string; resumeNode: string }>(
    `/api/v1/releases/${publishNo}/resume`,
    { method: 'POST' }
  )

// ------------------------------------------ single-DE redeploy + logs (P6-G)

/**
 * 单 DE 重新部署 (P6-G design §1): re-executes a failed production DE row on a new
 * `RERUN_FROM_NODE` instance at `PROD_DEPLOY`, reusing the previous image. The whole target batch
 * is retried together and the unfinished checks are invalidated. `control:execute-prod`.
 */
export const redeployTask = (publishNo: string, taskId: number) =>
  api<RedeployResultView>(`/api/v1/releases/${publishNo}/tasks/${taskId}/redeploy`, {
    method: 'POST'
  })

/**
 * 任务日志 (P6-G design §2): one page of the task's engine log, proxied read-only. Only the
 * latest instance's build/deploy/publish tasks have an engine job; the server answers 40001 for
 * the rest and 50001/50002 when the engine call itself fails.
 */
export const getTaskLogs = (publishNo: string, taskId: number, offset = 0, limit = 8000) =>
  api<TaskLogView>(`/api/v1/releases/${publishNo}/tasks/${taskId}/logs${qs({ offset, limit })}`)

// ------------------------------------------------ stop / exit / close / archive (P5-B)

/**
 * 停止发布 (design §1/§4): ends the production pipeline of the 发布单, keeps the batches already
 * online and terminates the item. Production-flow states only; `control:execute-prod`.
 */
export const stopRelease = (publishNo: string, reason: string) =>
  api<ControlResult>(`/api/v1/releases/${publishNo}/stop`, {
    method: 'POST',
    body: JSON.stringify({ reason })
  })

/**
 * 退出流水线 (design §1/§4): ends any non-terminal release, voids the pending approvals and
 * invalidates the unfinished checks. `release:publish` or `control:execute-prod`.
 */
export const exitRelease = (publishNo: string, reason: string) =>
  api<ControlResult>(`/api/v1/releases/${publishNo}/exit`, {
    method: 'POST',
    body: JSON.stringify({ reason })
  })

/** 关闭变更项: a closed item can never be published again; its active instances are terminated. */
export const closeItem = (itemId: number, reason: string) =>
  api<ControlResult>(`/api/v1/items/${itemId}/close`, {
    method: 'POST',
    body: JSON.stringify({ reason })
  })

/** 归档任务: the task becomes read-only; `closedItems`/`terminatedInstances` are the cascade counts. */
export const archiveTask = (taskId: number, reason: string) =>
  api<ArchiveResult>(`/api/v1/tasks/${taskId}/archive`, {
    method: 'POST',
    body: JSON.stringify({ reason })
  })

// ------------------------------------------------------------------- gate (P2)
export const getMe = () => api<MeView>('/api/v1/me')

/** The verification panel: both gates, every check, the waiver and the admission. */
export const getItemGate = (itemId: number) => api<ItemGate>(`/api/v1/items/${itemId}/gate`)

export const passItemTest = (itemId: number) =>
  api<ItemGate>(`/api/v1/items/${itemId}/gate/test-pass`, { method: 'POST' })

export const failItemTest = (itemId: number, reason: string) =>
  api<ItemGate>(`/api/v1/items/${itemId}/gate/test-fail`, {
    method: 'POST',
    body: JSON.stringify({ reason })
  })

export const revokeItemTest = (itemId: number, reason: string) =>
  api<ItemGate>(`/api/v1/items/${itemId}/gate/test-revoke`, {
    method: 'POST',
    body: JSON.stringify({ reason })
  })

export const refreshGateCheck = (itemId: number, kind: string, instanceId = 0) =>
  api<ItemGate>(`/api/v1/items/${itemId}/gate/checks/${kind}/refresh${qs({ instanceId })}`, {
    method: 'POST'
  })

/**
 * 申请豁免 (P6-F design §3): `expireAt` may be omitted — the server then uses the configured default
 * validity (`WAIVER.defaultDays`, 7 days unless changed in 设置). An explicit ISO instant keeps the
 * unchanged window (later than now, at most 90 days).
 */
export const requestWaiver = (
  itemId: number,
  body: { reason: string; impact?: string; expireAt?: string | null }
) => api<ItemGate>(`/api/v1/items/${itemId}/gate/waiver`, { method: 'POST', body: JSON.stringify(body) })

export const approveWaiver = (itemId: number, waiverId: number, note?: string) =>
  api<ItemGate>(`/api/v1/items/${itemId}/gate/waiver/${waiverId}/approve`, {
    method: 'POST',
    body: JSON.stringify({ note })
  })

export const rejectWaiver = (itemId: number, waiverId: number, note: string) =>
  api<ItemGate>(`/api/v1/items/${itemId}/gate/waiver/${waiverId}/reject`, {
    method: 'POST',
    body: JSON.stringify({ note })
  })

// ---------------------------------------------------- CODING connection (settings)

/**
 * The tenant-wide connection, or — with `subsystemId` (PART-05) — that subsystem's override;
 * `configured:false` when the requested row was never saved.
 */
export const getCodingConn = (subsystemId?: number) =>
  api<CodingConnView>(`/api/v1/coding/conn${subsystemId ? qs({ subsystemId }) : ''}`)

/**
 * Saves the GLOBAL connection, or — with `subsystemId` — that subsystem's override (the engine
 * resolves GLOBAL→SUBSYSTEM per unit). A blank token keeps the stored credential; a blank
 * `project` keeps the stored project (the row's project only feeds the connection probe now).
 */
export const saveCodingConn = (
  body: {
    baseUrl: string
    team: string
    project?: string
    token?: string
  },
  subsystemId?: number
) =>
  api<CodingConnView>(`/api/v1/coding/conn${subsystemId ? qs({ subsystemId }) : ''}`, {
    method: 'PUT',
    body: JSON.stringify(body)
  })

/** Tests a draft (unsaved) or the stored connection; never persists anything. */
export const testCodingConn = (
  body: { baseUrl?: string; team?: string; project?: string; token?: string } = {}
) =>
  api<CodingProbeView>('/api/v1/coding/conn/test', {
    method: 'POST',
    body: JSON.stringify(body)
  })

// ------------------------------------------------- production control (P3)

/** The stored admission of one 发布单: latest snapshot, its chain, the review preview. */
export const getAdmission = (publishNo: string) =>
  api<AdmissionView>(`/api/v1/releases/${publishNo}/admission`)

/** The draft judgement of the submit dialog: six steps, no write, no snapshot. */
export const checkAdmission = (
  publishNo: string,
  body: { plannedReleaseTime?: string | null; oaTicketNo?: string | null }
) =>
  api<AdmissionView>(`/api/v1/releases/${publishNo}/admission-check`, {
    method: 'POST',
    body: JSON.stringify(body)
  })

export const submitProd = (
  publishNo: string,
  body: { plannedReleaseTime?: string | null; oaTicketNo?: string | null }
) =>
  api<AdmissionView>(`/api/v1/releases/${publishNo}/submit-prod`, {
    method: 'POST',
    body: JSON.stringify(body)
  })

/** After a rejection: a new snapshot and a fresh chain; the old chain stays as history. */
export const resubmitProd = (
  publishNo: string,
  body: { plannedReleaseTime?: string | null; oaTicketNo?: string | null }
) =>
  api<AdmissionView>(`/api/v1/releases/${publishNo}/resubmit`, {
    method: 'POST',
    body: JSON.stringify(body)
  })

/**
 * 紧急放行 (J11 / P6-D §3): the narrow ADMIN-only door that voids the pending approvals and puts the
 * item in READY. The reason is mandatory (1–200) and becomes the audit/notification trail; the
 * execution review still checks the gate, the image digest and waiver expiry. A non-ADMIN caller is
 * refused with 40009 even when it holds `control:approve`.
 */
export const emergencyRelease = (publishNo: string, reason: string) =>
  api<EmergencyResult>(`/api/v1/releases/${publishNo}/emergency-release`, {
    method: 'POST',
    body: JSON.stringify({ reason })
  })

export const approveRelease = (publishNo: string, comment?: string) =>
  api<AdmissionView>(`/api/v1/releases/${publishNo}/approve`, {
    method: 'POST',
    body: JSON.stringify({ comment })
  })

export const rejectRelease = (publishNo: string, reason: string) =>
  api<AdmissionView>(`/api/v1/releases/${publishNo}/reject`, {
    method: 'POST',
    body: JSON.stringify({ reason })
  })

/** Executes production, or resumes the batch-boundary pause; the answer is the real status. */
export const executeRelease = (publishNo: string) =>
  api<ExecuteResult>(`/api/v1/releases/${publishNo}/execute`, { method: 'POST' })

export const listFreezes = (
  params: { active?: boolean; subsystemId?: number; plannedAt?: string } = {}
) => api<FreezeView[]>(`/api/v1/freezes${qs({ ...params, active: params.active === undefined ? undefined : String(params.active) })}`)

export const createFreeze = (body: {
  scope: string
  subsystemId?: number | null
  reason: string
  impact?: string
  startAt?: string | null
  endAt: string
}) => api<FreezeView>('/api/v1/freezes', { method: 'POST', body: JSON.stringify(body) })

export const releaseFreeze = (id: number, reason: string) =>
  api<FreezeView>(`/api/v1/freezes/${id}/release`, {
    method: 'POST',
    body: JSON.stringify({ reason })
  })

/**
 * The window configured on one subsystem (no platform fallback). A subsystem without a window
 * answers `configured:false`; a negative id is rejected.
 */
export const getWindow = (subsystemId?: number) =>
  api<WindowView>(`/api/v1/windows${qs({ subsystemId })}`)

/** The effective window of a unit: its own override, else its subsystem's (`inherited:true`). */
export const getUnitWindow = (unitId: number) =>
  api<WindowView>(`/api/v1/windows/unit/${unitId}`)

/**
 * The effective window of every unit of a subsystem, plus whether each unit has its own override
 * (`configured`). Readable by any logged-in caller; the duty matrix's 部署单元窗口 table renders it.
 */
export const listUnitWindows = (subsystemId: number) =>
  api<UnitWindowView[]>(`/api/v1/windows/subsystem/${subsystemId}/units`)

/** Save the subsystem window (`window:manage`). */
export const saveWindow = (body: {
  scope: string
  scopeId?: number | null
  enabled: boolean
  timezone: string
  rules: Array<{ dayOfWeek: number; start: string; end: string }>
  exceptions: Array<{ date: string; mode: string; start?: string | null; end?: string | null }>
}) => api<WindowView>('/api/v1/windows', { method: 'PUT', body: JSON.stringify(body) })

/** Save the unit's own UNIT override (`window:manage`); the unit id travels in the path. */
export const saveUnitWindow = (
  unitId: number,
  body: {
    enabled: boolean
    timezone: string
    rules: Array<{ dayOfWeek: number; start: string; end: string }>
    exceptions: Array<{ date: string; mode: string; start?: string | null; end?: string | null }>
  }
) =>
  api<WindowView>(`/api/v1/windows/unit/${unitId}`, {
    method: 'PUT',
    body: JSON.stringify(body)
  })

/**
 * Remove the unit's UNIT override (its rules and exceptions) so the subsystem window applies again
 * (`window:manage`). A unit without an override is a 40000, an out-of-scope unit 40009.
 */
export const deleteUnitWindow = (unitId: number) =>
  api<void>(`/api/v1/windows/unit/${unitId}`, { method: 'DELETE' })

/**
 * Is a planned instant inside? `unitId` wins over `subsystemId`; a missing unit is 40000
 * (fail-closed), while a subsystem without a window answers `configured:false`.
 */
export const checkWindow = (body: { subsystemId?: number; unitId?: number; at?: string | null }) =>
  api<WindowCheckView>('/api/v1/windows/check', { method: 'POST', body: JSON.stringify(body) })

// ------------------------------------------------- rollback execute (P4-A)

/** The drawer data: current online version, up to ten targets, and the must-read notes. */
export const getRollbackVersions = (unitId: number) =>
  api<RollbackVersions>(`/api/v1/units/${unitId}/rollback-versions`)

/** Executes a production rollback immediately; a freeze only adds a `freezeWarning`. */
export const executeRollback = (body: { unitId: number; targetDigest: string; reason: string }) =>
  api<RollbackResult>('/api/v1/rollbacks', { method: 'POST', body: JSON.stringify(body) })

// --------------------------------------------------------- notifications (P4-B)

/**
 * The caller's in-app notification page, newest first; the same response carries the unread badge.
 * Like `listReleases` this endpoint names its paging `page`/`size` (design §6, R44); `unreadOnly` is
 * only sent when it is on, so the default request stays the plain list.
 */
export const listNotifications = (
  params: { page?: number; size?: number; unreadOnly?: boolean } = {}
) =>
  api<NotificationPage>(
    `/api/v1/notifications${qs({
      page: 1,
      size: 20,
      ...params,
      unreadOnly: params.unreadOnly ? 'true' : undefined
    })}`
  )

/** The badge only; the bell polls this on route change and every 30s. */
export const getUnreadNotificationCount = () =>
  api<{ unread: number }>('/api/v1/notifications/unread-count')

/** Marks one of the caller's rows read; the backend answers success on a second call too. */
export const markNotificationRead = (id: number) =>
  api<{ id: number; read: boolean }>(`/api/v1/notifications/${id}/read`, { method: 'POST' })

/** Marks every unread row of the caller read; `updated` is how many changed. */
export const markAllNotificationsRead = () =>
  api<{ updated: number }>('/api/v1/notifications/read-all', { method: 'POST' })

/** The 「消息通知」 block; requires `setting:manage`. */
export const getNotificationSetting = () =>
  api<NotificationSettingView>('/api/v1/settings/notifications')

/** Saves the block; a blank webhook clears it, and the switch cannot be on without an address. */
export const saveNotificationSetting = (body: {
  wecomEnabled: boolean
  wecomWebhook?: string | null
}) =>
  api<NotificationSettingView>('/api/v1/settings/notifications', {
    method: 'PUT',
    body: JSON.stringify(body)
  })

// ------------------------------------------------------ platform settings (P6-B)

/** The 「门禁规则」 block; requires `setting:manage`. */
export const getGateSetting = () => api<GateSettingView>('/api/v1/settings/gate')

/**
 * Saves the enabled check names. The backend needs at least one known check and answers 40000 for
 * an empty list or an unknown name; the names travel as the server's machine values.
 */
export const saveGateSetting = (body: { enabledChecks: string[] }) =>
  api<GateSettingView>('/api/v1/settings/gate', {
    method: 'PUT',
    body: JSON.stringify(body)
  })

/** The 「审批人名单」 block; returns the effective role members, not just the stored JSON. */
export const getApproverSetting = () => api<ApproverSettingView>('/api/v1/settings/approvers')

/**
 * Replaces both approval-role member lists in one save. Every id must exist and be ACTIVE; an empty
 * list is legal and clears the role (the backend then falls back to "system owner").
 */
export const saveApproverSetting = (body: { opsLead: string[]; deptManager: string[] }) =>
  api<ApproverSettingView>('/api/v1/settings/approvers', {
    method: 'PUT',
    body: JSON.stringify(body)
  })

/** The 「锁超时」 block; the pause bound in hours (1–8760), the lease TTL stays fixed at 4h. */
export const getLockSetting = () => api<LockSettingView>('/api/v1/settings/lock')

/** Saves the pause bound; out-of-range values answer 40000. */
export const saveLockSetting = (body: { pauseBoundHours: number }) =>
  api<LockSettingView>('/api/v1/settings/lock', {
    method: 'PUT',
    body: JSON.stringify(body)
  })

// -------------------------------------------------- approval reminders (P6-E)

/** The 「审批时效」 block; requires `setting:manage` (design §2). */
export const getApprovalSetting = () => api<ApprovalSettingView>('/api/v1/settings/approval')

/**
 * Full replacement of the switch and both thresholds. The server range-checks them itself
 * (remind 1–72, escalate 2–168 and > remind; 40000 otherwise), so the client guard is only a
 * convenience that keeps an obviously bad value from leaving the page.
 */
export const saveApprovalSetting = (body: {
  enabled: boolean
  remindHours: number
  escalateHours: number
}) =>
  api<ApprovalSettingView>('/api/v1/settings/approval', {
    method: 'PUT',
    body: JSON.stringify(body)
  })

// ------------------------------------------------ waiver defaults (P6-F)

/** The 「门禁规则」 block's waiver default (P6-F design §3); requires `setting:manage`. */
export const getWaiverSetting = () => api<WaiverSettingView>('/api/v1/settings/waiver')

/**
 * Saves the default validity in days. The server re-checks 1–90 (40000), so the page guard is only
 * a convenience; the value is what an empty `expireAt` waiver request will use.
 */
export const saveWaiverSetting = (body: { defaultDays: number }) =>
  api<WaiverSettingView>('/api/v1/settings/waiver', {
    method: 'PUT',
    body: JSON.stringify(body)
  })

// ------------------------------------------------------------------ audit (P4-C)

/**
 * One page of audit rows, newest first. `page`/`size` are this endpoint's own paging names (audit
 * design §4, R44); every filter is optional and the server narrows the rows to the caller's scope.
 */
export const listAudit = (params: AuditFilter & { page?: number; size?: number } = {}) =>
  api<AuditPage>(`/api/v1/audit${qs({ page: 1, size: 10, ...params })}`)

/**
 * The same filter as a CSV download. This is deliberately not an `api()` call: the endpoint answers
 * a file body instead of the JSON envelope, and `window.open` would drop the `X-User-Id` header.
 * The caller turns the blob into a download; a rejected filter still answers the JSON envelope,
 * which surfaces here as an {@link ApiError} so the page can show `ElMessage.error`.
 */
export async function exportAudit(
  params: AuditFilter = {}
): Promise<{ blob: Blob; filename: string }> {
  let res: Response
  try {
    res = await fetch(`/api/v1/audit/export${qs({ ...params })}`, {
      headers: { 'X-User-Id': currentUser() }
    })
  } catch {
    throw new ApiError(0, '无法连接后端服务（请确认已运行 scripts\\start.ps1）')
  }

  const type = res.headers.get('Content-Type') ?? ''
  // The happy path is `text/csv`; a validation failure arrives as JSON even on a 200.
  if (!res.ok || !type.toLowerCase().includes('text/csv')) {
    let body: { code?: number; message?: string } | null = null
    try {
      body = (await res.json()) as { code?: number; message?: string }
    } catch {
      body = null
    }
    throw new ApiError(body?.code ?? res.status, body?.message || `导出失败（HTTP ${res.status}）`)
  }

  const disposition = res.headers.get('Content-Disposition') ?? ''
  const named = /filename="?([^";]+)"?/i.exec(disposition)
  return { blob: await res.blob(), filename: named?.[1] ?? `audit-${Date.now()}.csv` }
}

// ------------------------------------------------------------------ todos (P5-C)

/**
 * The four queues of the 待办中心 (todo design §1). The server owns the data scope and the
 * "is it my turn" rules; `limit` (1–20) only caps `items` per group, never `count`. The sidebar
 * badge polls a small limit because it only sums the four counts.
 */
export const listTodos = (limit = 5) =>
  api<TodoBoardView>(`/api/v1/todos${qs({ limit })}`)

// -------------------------------------------------------------- duty matrix (slice 3)

/** The nine-role matrix of one subsystem, in the server's spec order. */
export const getMatrix = (subsystemId: number) =>
  api<MatrixRowView[]>(`/api/v1/matrix${qs({ subsystemId })}`)

/**
 * Whole replacement of a subsystem's matrix (`setting:manage`). An explicit empty `rows` clears
 * it; more than one `PRIMARY_OPS` answers 40002 with the backend's Chinese message.
 */
export const saveMatrix = (subsystemId: number, rows: Array<{ role: string; userId: string }>) =>
  api<MatrixRowView[]>(`/api/v1/matrix${qs({ subsystemId })}`, {
    method: 'PUT',
    body: JSON.stringify({ rows })
  })

/**
 * Replaces one role's members (the workspace's per-role save). The server decides between whole-role
 * management and self handover from the caller's `SubsystemAuthority` mode; an explicit empty
 * `userIds` clears the role. The answer is the complete matrix after the change.
 */
export const saveMatrixRole = (subsystemId: number, role: string, userIds: string[]) =>
  api<MatrixRowView[]>(
    `/api/v1/matrix/${subsystemId}/roles/${encodeURIComponent(role)}`,
    { method: 'PUT', body: JSON.stringify({ userIds }) }
  )

/** 「按人」: the systems one person serves on; `role` optionally narrows to one role. */
export const matrixByUser = (keyword: string, role?: string) =>
  api<MatrixUserRowView[]>(`/api/v1/matrix/by-user${qs({ keyword, role })}`)

/** The member type-ahead of the matrix picker (工号前缀 or 姓名模糊, at most 20 rows). */
export const searchUsers = (keyword: string) =>
  api<UserBriefView[]>(`/api/v1/users${qs({ keyword })}`)

<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  checkWindow,
  createUnit,
  getCapabilities,
  getCodingConn,
  getMe,
  getSubsystem,
  getUnitReleaseSummary,
  listDicts,
  listFreezes,
  listReleases,
  listSubsystems,
  listUnits,
  offlineSubsystem,
  onlineSubsystem,
  saveCodingConn,
  updateSubsystem
} from '../api'
import type {
  CapabilitiesView,
  CodingConnView,
  DictView,
  FreezeView,
  ReleaseRecordRow,
  SubsystemView,
  UnitReleaseSummaryView,
  UnitView,
  WindowCheckView
} from '../api/types'
import { ApiError } from '../api/http'
import PageHeader from '../components/PageHeader.vue'
import DataSection from '../components/DataSection.vue'
import EmptyState from '../components/EmptyState.vue'
import KeyValue from '../components/KeyValue.vue'
import MatrixPanel from '../components/MatrixPanel.vue'
import StatusDot from '../components/StatusDot.vue'
import { formatDateTime, shortSha } from '../utils/format'
import { ARTIFACT_COORDINATE_HINT, artifactCoordinateError } from '../utils/artifact'
import { WINDOW_DAYS } from '../utils/window'

/**
 * 系统工作台 (`/subsystems/{id}`): one page per system with a left section menu — 概览 /
 * 研发协同源 / 部署单元 / 职责矩阵 / 部署状态 — and a top-left system switcher.
 *
 * The section travels in `?section=` (default `overview`); switching systems keeps the section and
 * only rewrites the path, so a workspace link can address one system and one section. Level is
 * read-only in the header, the release window lives in the matrix section's `MatrixPanel`, and the
 * edit dialog no longer carries level.
 */
const route = useRoute()
const router = useRouter()

const SECTIONS = [
  { key: 'overview', label: '概览' },
  { key: 'resources', label: '研发协同源' },
  { key: 'units', label: '部署单元' },
  { key: 'matrix', label: '职责矩阵' },
  { key: 'status', label: '部署状态' }
] as const

type SectionKey = (typeof SECTIONS)[number]['key']

const id = computed(() => Number(route.params.id))
const section = computed<SectionKey>(() => {
  const raw = route.query.section
  const key = Array.isArray(raw) ? raw[0] : raw
  return SECTIONS.some((item) => item.key === key) ? (key as SectionKey) : 'overview'
})

const loading = ref(true)
const error = ref<string | null>(null)
const subsystem = ref<SubsystemView | null>(null)
const caps = ref<CapabilitiesView | null>(null)

// System switcher (top-left). The remote method searches by name; the current system is kept in
// the option list so a search cannot blank the selected label.
const systems = ref<SubsystemView[]>([])
const systemsLoading = ref(false)
const selectedSystemId = ref<number | null>(null)
let systemsToken = 0

const units = ref<UnitView[]>([])
const unitsLoading = ref(false)
const unitsError = ref<string | null>(null)

// PART-01: the unit list's summary columns (latest production deploy + lock row). The 部署状态
// section is the only consumer, so the per-unit reads are lazy: one pass on the first visit (or
// when switching to status), never from the other four sections. Bounded concurrency of 4.
const summaries = ref(new Map<number, UnitReleaseSummaryView>())
const summariesLoading = ref(false)
const summariesError = ref<string | null>(null)
let summariesFor: number | null = null

// PART-01: the system's newest release records (best-effort; an unreadable list renders the empty
// state). `releaseTotal` is the server's full count for the subtitle.
const releases = ref<ReleaseRecordRow[]>([])
const releaseTotal = ref(0)
const releasesLoading = ref(false)
const releasesError = ref<string | null>(null)

const activeFreezes = ref<FreezeView[]>([])
const freezesLoading = ref(false)
const freezesError = ref<string | null>(null)

const windowCheck = ref<WindowCheckView | null>(null)
const windowLoading = ref(false)
const windowError = ref<string | null>(null)

const canEditBaseInfo = computed(() => caps.value?.canEditBaseInfo === true)
// Unit writes belong to the four duty-matrix operations (and never happen on an OFFLINE system):
// the server capability is the single gate, so a viewer sees no "新建" affordance it would reject.
const canManageUnits = computed(() => caps.value?.canManageUnits === true)

// PART-05: the per-subsystem CODING connection override. Only a `setting:manage` caller may read
// or write it; the gate is the same platform permission the old detail page used, never widened.
const canManage = ref(false)
const connOverride = ref<CodingConnView | null>(null)
const overrideError = ref<string | null>(null)
const overrideSaving = ref(false)
const overrideForm = reactive({ baseUrl: '', team: '', token: '' })

const latestOf = (unitId: number) => summaries.value.get(unitId)?.latest ?? null
const lockOf = (unitId: number) => summaries.value.get(unitId)?.lock ?? null

const windowText = computed(() => {
  const current = windowCheck.value
  if (!current) return '—'
  if (!current.configured) return '未配置（视为窗口外）'
  if (!current.enabled) return '限制已关闭（视为窗口内）'
  return current.inWindow ? '窗口内 · 免审批' : '窗口外 · 需运维部门经理审批'
})

function spanText(span?: { start: string; end: string } | null): string {
  return span ? `${span.start.replace('T', ' ')} → ${span.end.replace('T', ' ')}` : '—'
}

// ------------------------------------------------------- dictionaries (slice 4)

const envOptions = ref<DictView[]>([])
const lineOptions = ref<DictView[]>([])

async function loadDicts() {
  try {
    const [envs, lines] = await Promise.all([listDicts('DEPLOY_ENV'), listDicts('BUSINESS_LINE')])
    envOptions.value = envs
    lineOptions.value = lines
  } catch {
    // The pickers stay empty; the save then answers 40000 for a non-dict code.
  }
}

/** The env codes joined with their labels, for the read-only display. */
const envLabelText = computed(() => {
  const map = new Map(envOptions.value.map((o) => [o.code, o.label]))
  return (codes?: string[] | null) =>
    (codes ?? [])
      .map((code) => `${code} ${map.get(code) ?? ''}`.trim())
      .join(' / ')
})

const lineLabelText = computed(() => {
  const map = new Map(lineOptions.value.map((o) => [o.code, o.label]))
  return (code?: string | null) => (code ? `${code} ${map.get(code) ?? ''}`.trim() : '')
})

// ------------------------------------------------------------------ loading

/** Guards every section setter: a late answer from the previous system is dropped. */
let loadToken = 0

function resetSectionData() {
  units.value = []
  unitsLoading.value = false
  unitsError.value = null
  summaries.value = new Map()
  summariesLoading.value = false
  summariesError.value = null
  summariesFor = null
  releases.value = []
  releaseTotal.value = 0
  releasesLoading.value = false
  releasesError.value = null
  activeFreezes.value = []
  freezesLoading.value = false
  freezesError.value = null
  windowCheck.value = null
  windowLoading.value = false
  windowError.value = null
  connOverride.value = null
  overrideError.value = null
  overrideSaving.value = false
  overrideForm.baseUrl = ''
  overrideForm.team = ''
  overrideForm.token = ''
}

function ensureCurrentOption() {
  const current = subsystem.value
  if (current && !systems.value.some((s) => s.id === current.id)) {
    systems.value = [current, ...systems.value]
  }
}

async function searchSystems(keyword: string) {
  const token = ++systemsToken
  systemsLoading.value = true
  try {
    const page = await listSubsystems({
      pageNo: 1,
      pageSize: 100,
      keyword: keyword.trim() || undefined
    })
    if (token !== systemsToken) return
    systems.value = page.records
    ensureCurrentOption()
  } catch {
    // Keep the options already loaded; the workspace error below explains a failed main load.
  } finally {
    if (token === systemsToken) systemsLoading.value = false
  }
}

async function loadWorkspace() {
  const systemId = id.value
  const token = ++loadToken
  loading.value = true
  error.value = null
  subsystem.value = null
  caps.value = null
  resetSectionData()
  if (!Number.isFinite(systemId) || systemId <= 0) {
    error.value = '系统不存在'
    loading.value = false
    return
  }
  try {
    const [view, capabilities, me] = await Promise.all([
      getSubsystem(systemId),
      getCapabilities(systemId),
      getMe()
    ])
    if (token !== loadToken) return
    subsystem.value = view
    caps.value = capabilities
    canManage.value = me.perms.includes('setting:manage')
    selectedSystemId.value = view.id
    ensureCurrentOption()
  } catch (e) {
    if (token !== loadToken) return
    error.value = e instanceof ApiError ? e.message : '加载失败'
    loading.value = false
    return
  }
  loading.value = false
  const tasks = [
    loadUnits(systemId, token),
    loadReleases(systemId, token),
    loadFreezes(systemId, token),
    loadWindowCheck(systemId, token)
  ]
  // PART-05: this system's connection override is best-effort and only read when the caller holds
  // `setting:manage` (a caller without it would get 403 and the block stays read-only).
  if (canManage.value) tasks.push(loadOverride(systemId, token))
  await Promise.all(tasks)
  // The status section is the only one whose table needs per-unit summaries; load them after the
  // unit list when the workspace opens directly on it.
  if (token === loadToken && section.value === 'status') {
    await ensureSummaries(token)
  }
}

/**
 * After a matrix-role, level or window change: refresh the caller's capabilities, the header's
 * lifecycle/level and the overview's window data without resetting the other sections.
 */
async function reloadCapsAndOverview() {
  const systemId = id.value
  if (!Number.isFinite(systemId) || systemId <= 0) return
  const token = loadToken
  try {
    const [view, capabilities] = await Promise.all([
      getSubsystem(systemId),
      getCapabilities(systemId)
    ])
    if (token !== loadToken) return
    subsystem.value = view
    caps.value = capabilities
  } catch {
    // Keep the last known values; the panel that triggered the change shows its own error.
  }
  await loadWindowCheck(systemId, token)
}

// ------------------------------------------------------- lifecycle actions
// Both buttons come from the server's capabilities (`canOnline` / `canOffline`). The server
// re-checks the role and state; a 40002 here means in-flight pipelines, and its message names
// them, so the page shows it instead of a generic failure.

async function online() {
  try {
    await ElMessageBox.confirm(
      '上线后窗口、封板、测试与安全检查将开始阻塞，确认上线？',
      '系统上线',
      { type: 'warning', confirmButtonText: '上线', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  try {
    await onlineSubsystem(id.value)
    ElMessage.success('系统已上线')
    await loadWorkspace()
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '上线失败')
  }
}

async function offline() {
  try {
    await ElMessageBox.confirm(
      '下线后该系统全部流水线动作冻结，且不可重新上线。确认下线？',
      '系统下线',
      { type: 'warning', confirmButtonText: '下线', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  try {
    await offlineSubsystem(id.value)
    ElMessage.success('系统已下线')
    await loadWorkspace()
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '下线失败')
  }
}

async function loadUnits(systemId: number, token: number) {
  unitsLoading.value = true
  unitsError.value = null
  try {
    const page = await listUnits({ pageNo: 1, pageSize: 100, subsystemId: systemId })
    if (token !== loadToken) return
    units.value = page.records
  } catch (e) {
    if (token !== loadToken) return
    unitsError.value = e instanceof ApiError ? e.message : '读取部署单元失败'
  } finally {
    if (token === loadToken) unitsLoading.value = false
  }
}

/**
 * Loads the per-unit summaries once per system. Called only from the 部署状态 section (first
 * visit and switches to it); the other four sections never issue the N summary requests.
 */
async function ensureSummaries(token: number) {
  // A section switch during the initial load waits for loadWorkspace's post-load call; the unit
  // list must be settled before the N summary reads start.
  if (unitsLoading.value) return
  const systemId = id.value
  if (summariesFor === systemId) return
  summariesFor = systemId
  if (!units.value.length) {
    summaries.value = new Map()
    summariesLoading.value = false
    return
  }
  await loadSummaries(units.value, token)
}

/**
 * One best-effort summary per unit with at most four requests in flight (design §「部署状态」).
 * A rejected read just leaves that row's dashes in place.
 */
async function loadSummaries(list: UnitView[], token: number) {
  summariesLoading.value = true
  summariesError.value = null
  const next = new Map<number, UnitReleaseSummaryView>()
  const queue = [...list]
  let failed = 0
  const workerCount = Math.min(4, queue.length)
  await Promise.all(
    Array.from({ length: workerCount }, async () => {
      while (queue.length) {
        const unit = queue.shift()
        if (!unit) break
        try {
          next.set(unit.id, await getUnitReleaseSummary(unit.id))
        } catch {
          failed += 1
        }
      }
    })
  )
  if (token !== loadToken) return
  summaries.value = next
  summariesLoading.value = false
  if (failed > 0) summariesError.value = `${failed} 个单元的发布摘要读取失败`
}

async function loadReleases(systemId: number, token: number) {
  releasesLoading.value = true
  releasesError.value = null
  try {
    const page = await listReleases({ systemId, size: 5 })
    if (token !== loadToken) return
    releases.value = page.records
    releaseTotal.value = page.total
  } catch (e) {
    if (token !== loadToken) return
    releasesError.value = e instanceof ApiError ? e.message : '读取发布记录失败'
  } finally {
    if (token === loadToken) releasesLoading.value = false
  }
}

async function loadFreezes(systemId: number, token: number) {
  freezesLoading.value = true
  freezesError.value = null
  try {
    const rows = await listFreezes({ active: true })
    if (token !== loadToken) return
    activeFreezes.value = rows.filter(
      (row) => row.scope === 'GLOBAL' || row.subsystemId === systemId
    )
  } catch (e) {
    if (token !== loadToken) return
    freezesError.value = e instanceof ApiError ? e.message : '读取封板信息失败'
  } finally {
    if (token === loadToken) freezesLoading.value = false
  }
}

async function loadWindowCheck(systemId: number, token: number) {
  windowLoading.value = true
  windowError.value = null
  try {
    const result = await checkWindow({ subsystemId: systemId })
    if (token !== loadToken) return
    windowCheck.value = result
  } catch (e) {
    if (token !== loadToken) return
    windowError.value = e instanceof ApiError ? e.message : '窗口试算失败'
  } finally {
    if (token === loadToken) windowLoading.value = false
  }
}

// PART-05: the system's own CODING connection override. The engine resolves GLOBAL→SUBSYSTEM per
// unit, so a system with its own tenant only overrides here. The unit job queries' project comes
// from this system's `codingProject`, never from the connection row.
async function loadOverride(systemId: number, token: number) {
  overrideError.value = null
  try {
    const view = await getCodingConn(systemId)
    if (token !== loadToken) return
    connOverride.value = view
    overrideForm.baseUrl = view.baseUrl ?? ''
    overrideForm.team = view.team ?? ''
    overrideForm.token = ''
  } catch (e) {
    if (token !== loadToken) return
    overrideError.value = e instanceof ApiError ? e.message : '读取连接覆盖失败'
  }
}

async function saveOverride() {
  if (!overrideForm.baseUrl.trim()) {
    ElMessage.warning('覆盖连接的地址必填')
    return
  }
  overrideSaving.value = true
  try {
    const view = await saveCodingConn(
      {
        baseUrl: overrideForm.baseUrl.trim(),
        team: overrideForm.team.trim(),
        token: overrideForm.token.trim() || undefined
      },
      id.value
    )
    connOverride.value = view
    ElMessage.success('CODING 连接覆盖已保存（引擎按 GLOBAL→系统 解析）')
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '保存失败')
  } finally {
    overrideSaving.value = false
  }
}

onMounted(() => {
  loadDicts()
  searchSystems('')
})

// Switching systems rewrites only the path; the section query is preserved. The watcher reloads
// the workspace without remounting the page.
watch(id, () => loadWorkspace(), { immediate: true })

// 部署状态 is the only section that needs the N per-unit summary reads, so they are loaded lazily
// on the first visit (or when switching to it) and never from the other four sections.
watch(section, (key) => {
  if (key === 'status' && !loading.value) void ensureSummaries(loadToken)
})

function onSystemChange(value: number | null) {
  if (value == null || value === id.value) return
  router.replace({ path: `/subsystems/${value}`, query: { ...route.query, section: section.value } })
}

function onSectionSelect(key: string) {
  if (key === section.value) return
  router.replace({ path: `/subsystems/${id.value}`, query: { ...route.query, section: key } })
}

// ------------------------------------------------------------ resources edit

const projectDialog = ref(false)
const projectDraft = ref('')
const savingProject = ref(false)
// Slice 4: the two attributes the edit dialog picks from the dictionary. The save always sends
// both because the backend replaces them as a whole — an omitted field would clear it.
const attrsDraft = reactive({
  deployEnvs: [] as string[],
  businessLine: ''
})

function editProject() {
  const view = subsystem.value
  projectDraft.value = view?.codingProject ?? ''
  attrsDraft.deployEnvs = view?.deployEnvs ? [...view.deployEnvs] : []
  attrsDraft.businessLine = view?.businessLine ?? ''
  projectDialog.value = true
}

async function saveProject() {
  const view = subsystem.value
  if (!view) return
  savingProject.value = true
  try {
    await updateSubsystem(id.value, {
      name: view.name,
      ownerId: view.ownerId,
      agentId: view.agentId ?? undefined,
      description: view.description ?? undefined,
      gitUrl: view.gitUrl ?? undefined,
      codingProject: projectDraft.value.trim(),
      // Level is deliberately absent: it has its own endpoint (OPS_MASTER) and is never part of
      // this whole-form replace.
      deployEnvs: attrsDraft.deployEnvs,
      businessLine: attrsDraft.businessLine || undefined
    })
    projectDialog.value = false
    ElMessage.success('系统属性与 CODING 项目已保存')
    await loadWorkspace()
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '保存失败')
  } finally {
    savingProject.value = false
  }
}

// -------------------------------------------------------------- unit create

const dialog = ref(false)
const form = reactive({
  name: '',
  ownerId: 'dev',
  type: 'UNIT',
  modulePath: '',
  frameworkTemplate: 'spring-boot',
  artifactGroupId: '',
  artifactArtifactId: '',
  // Task 10: an optional unit-scope release window created together with the unit. Off by default:
  // the unit then inherits the owning system's window instead of owning a possibly never-open one.
  windowEnabled: false,
  windowRules: [] as Array<{ dayOfWeek: number; start: string; end: string }>
})

/** The backend caps a create-form window at 16 rules (`UnitDtos`); mirror it here. */
const WINDOW_RULE_LIMIT = 16

function addWindowRule() {
  if (form.windowRules.length >= WINDOW_RULE_LIMIT) {
    ElMessage.warning(`窗口规则最多 ${WINDOW_RULE_LIMIT} 条`)
    return
  }
  form.windowRules.push({ dayOfWeek: 1, start: '22:00', end: '23:00' })
}

function removeWindowRule(index: number) {
  form.windowRules.splice(index, 1)
}

/** The create-form window body; `undefined` when the switch is off (the unit inherits). */
function buildWindow(): { enabled: boolean; timezone: string; rules: Array<{ dayOfWeek: number; start: string; end: string }> } | undefined {
  if (!form.windowEnabled) return undefined
  return {
    enabled: true,
    timezone: 'Asia/Shanghai',
    rules: form.windowRules.filter((rule) => rule.start && rule.end)
  }
}

// A UNIT has no artifact (P6-A design §1); switching back clears what was typed so the form never
// carries hidden coordinates into a UNIT create.
watch(
  () => form.type,
  (type) => {
    if (type !== 'LIB') {
      form.artifactGroupId = ''
      form.artifactArtifactId = ''
    }
  }
)

/** The LIB coordinate rule shared with the edit dialog; a UNIT is never checked. */
function libCoordinatesValid(): boolean {
  const error =
    artifactCoordinateError(form.artifactGroupId, '制品 groupId') ??
    artifactCoordinateError(form.artifactArtifactId, '制品 artifactId')
  if (error) {
    ElMessage.warning(error)
    return false
  }
  return true
}

async function submit() {
  if (!form.name.trim()) {
    ElMessage.warning('名称必填')
    return
  }
  if (form.type === 'LIB' && !libCoordinatesValid()) return
  // An enabled window with no complete rule would create a configured-but-never-open window, so the
  // form refuses it instead of letting the server store it (or send an empty `window: {}`).
  const windowInput = buildWindow()
  if (form.windowEnabled && (!windowInput || windowInput.rules.length === 0)) {
    ElMessage.warning('至少一条窗口规则，或关闭单独设置')
    return
  }
  try {
    await createUnit({
      subsystemId: id.value,
      name: form.name.trim(),
      ownerId: form.ownerId.trim() || 'dev',
      type: form.type,
      modulePath: form.modulePath || undefined,
      frameworkTemplate: form.frameworkTemplate || undefined,
      artifactGroupId: form.type === 'LIB' ? form.artifactGroupId.trim() : undefined,
      artifactArtifactId: form.type === 'LIB' ? form.artifactArtifactId.trim() : undefined,
      window: windowInput
    })
    dialog.value = false
    form.name = ''
    form.artifactGroupId = ''
    form.artifactArtifactId = ''
    form.windowEnabled = false
    form.windowRules = []
    ElMessage.success('部署单元已创建')
    await loadWorkspace()
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '创建失败')
  }
}
</script>

<template>
  <div>
    <PageHeader
      :title="subsystem?.name ?? '系统工作台'"
      description="系统概览、研发协同源、部署单元、职责矩阵与部署状态。"
    >
      <template v-if="subsystem">
        <span class="head-badge" title="系统生命周期">
          <span class="weak small">状态</span>
          <StatusDot :status="subsystem.status" />
        </span>
        <span class="head-badge" title="系统负责人">
          <span class="weak small">负责人</span>
          <span class="mono">{{ subsystem.ownerId || '—' }}</span>
        </span>
        <span class="head-badge" title="工具授权代理">
          <span class="weak small">代理</span>
          <span class="mono">{{ subsystem.agentId || '—' }}</span>
        </span>
        <el-tag class="head-level" title="在职责矩阵中配置" disable-transitions>
          级别 {{ subsystem.level || '—' }}
        </el-tag>
      </template>
      <el-button v-if="caps?.canOnline" type="primary" @click="online">上线</el-button>
      <el-button v-if="caps?.canOffline" type="danger" plain @click="offline">下线</el-button>
      <el-button v-if="caps?.canEditBaseInfo" @click="editProject">编辑</el-button>
      <el-button :loading="loading" @click="loadWorkspace">刷新</el-button>
    </PageHeader>

    <el-alert
      v-if="error"
      type="error"
      :closable="false"
      show-icon
      :title="error"
      style="margin-bottom: 16px"
    />

    <div class="workspace">
      <aside class="workspace-side">
        <el-select
          v-model="selectedSystemId"
          class="system-select"
          filterable
          remote
          :remote-method="searchSystems"
          :loading="systemsLoading"
          placeholder="切换系统"
          @change="onSystemChange"
        >
          <el-option
            v-for="item in systems"
            :key="item.id"
            :label="`${item.name} (#${item.id})`"
            :value="item.id"
          />
        </el-select>
        <el-menu mode="vertical" :default-active="section" class="section-menu" @select="onSectionSelect">
          <el-menu-item v-for="item in SECTIONS" :key="item.key" :index="item.key">
            {{ item.label }}
          </el-menu-item>
        </el-menu>
      </aside>

      <main class="workspace-main">
        <div v-if="loading" class="section-loading"><el-skeleton :rows="6" animated /></div>

        <template v-else>
          <!-- 概览: 系统摘要 + 发版信息 -->
          <div v-if="section === 'overview'" class="overview-grid">
            <DataSection title="系统摘要">
              <KeyValue label="系统 ID" :value="subsystem?.id" mono />
              <KeyValue label="负责人" :value="subsystem?.ownerId" />
              <KeyValue label="授权代理" :value="subsystem?.agentId" />
              <KeyValue label="部署环境">
                <span v-if="subsystem?.deployEnvs?.length" class="small">
                  {{ envLabelText(subsystem.deployEnvs) }}
                </span>
                <span v-else class="weak">—</span>
              </KeyValue>
              <KeyValue label="业务线">
                <span v-if="subsystem?.businessLine" class="small">
                  {{ lineLabelText(subsystem.businessLine) }}
                </span>
                <span v-else class="weak">—</span>
              </KeyValue>
              <KeyValue label="级别">
                <span :title="'在职责矩阵中配置'">{{ subsystem?.level || '—' }}</span>
              </KeyValue>
              <KeyValue label="状态">
                <StatusDot :status="subsystem?.status" />
              </KeyValue>
              <KeyValue label="CODING 项目">
                <span class="mono">{{ subsystem?.codingProject || '—' }}</span>
              </KeyValue>
              <KeyValue label="Git 仓库" :value="subsystem?.gitUrl" mono />
              <KeyValue label="描述" :value="subsystem?.description" />
            </DataSection>

            <DataSection
              title="发版信息"
              :subtitle="releaseTotal ? `最近 ${releases.length} / ${releaseTotal} 条发布` : '暂无发布'"
            >
              <el-alert
                v-if="windowError"
                type="error"
                :closable="false"
                show-icon
                :title="windowError"
                style="margin-bottom: 12px"
              />
              <KeyValue label="发版窗口">
                <span v-if="windowLoading" class="weak small">读取中…</span>
                <span v-else :class="{ 'text-ok': windowCheck?.configured && windowCheck?.inWindow }">
                  {{ windowText }}
                </span>
                <span
                  v-if="windowCheck?.configured && windowCheck?.next"
                  class="weak small"
                  style="display: block; margin-top: 2px"
                >
                  下一个窗口 {{ spanText(windowCheck.next) }}
                </span>
                <span class="weak small" style="display: block; margin-top: 2px">
                  在职责矩阵配置
                </span>
              </KeyValue>
              <KeyValue label="生效封板">
                <span v-if="freezesLoading" class="weak small">读取中…</span>
                <div v-else-if="activeFreezes.length" class="freeze-list">
                  <el-tag
                    v-for="freeze in activeFreezes"
                    :key="freeze.id"
                    type="warning"
                    disable-transitions
                  >
                    {{ freeze.scope === 'GLOBAL' ? '全局' : '本系统' }} · {{ freeze.reason }}
                    <template v-if="freeze.endAt">（至 {{ formatDateTime(freeze.endAt) }}）</template>
                  </el-tag>
                </div>
                <span v-else class="weak">无生效封板</span>
                <el-alert
                  v-if="freezesError"
                  type="error"
                  :closable="false"
                  show-icon
                  :title="freezesError"
                  style="margin-top: 8px"
                />
              </KeyValue>

              <div class="release-head">
                <span class="weak small">最近发布</span>
                <router-link :to="{ path: '/records', query: { systemId: id } }" class="small">
                  查看全部
                </router-link>
              </div>
              <el-alert
                v-if="releasesError"
                type="error"
                :closable="false"
                show-icon
                :title="releasesError"
                style="margin-bottom: 8px"
              />
              <div v-if="releasesLoading && !releases.length" class="release-loading">
                <el-skeleton :rows="3" animated />
              </div>
              <div v-else-if="releases.length" class="release-list">
                <div v-for="row in releases" :key="row.publishNo" class="release-line">
                  <router-link :to="`/releases/${row.publishNo}`" class="mono">
                    {{ row.publishNo }}
                  </router-link>
                  <span class="weak small release-item">
                    {{ row.unitName ?? row.unitId }} · {{ row.crid }} · {{ row.version }}
                  </span>
                  <StatusDot :status="row.orderStatus" />
                  <span class="weak small mono release-time">
                    {{ formatDateTime(row.createdAt) }}
                  </span>
                </div>
              </div>
              <EmptyState
                v-else-if="!releasesError"
                title="暂无发布记录"
                hint="该系统的变更项发布后，发布单会出现在这里。"
              />
            </DataSection>
          </div>

          <!-- 研发协同源 -->
          <div v-else-if="section === 'resources'" class="section-body">
            <DataSection title="研发协同源" subtitle="Git / CODING / 部署环境 / 业务线">
              <template #actions>
                <el-button
                  v-if="canEditBaseInfo"
                  type="primary"
                  size="small"
                  @click="editProject"
                >
                  编辑系统属性
                </el-button>
              </template>
              <KeyValue label="Git 仓库" :value="subsystem?.gitUrl" mono />
              <KeyValue label="CODING 项目">
                <span class="mono">{{ subsystem?.codingProject || '—' }}</span>
                <span class="weak small" style="display: block; margin-top: 2px">
                  唯一权威：单元构建/部署任务查询都用此项目；未绑定时单元侧查询会报错
                </span>
              </KeyValue>
              <KeyValue label="部署环境">
                <span v-if="subsystem?.deployEnvs?.length" class="small">
                  {{ envLabelText(subsystem.deployEnvs) }}
                </span>
                <span v-else class="weak">—</span>
              </KeyValue>
              <KeyValue label="业务线">
                <span v-if="subsystem?.businessLine" class="small">
                  {{ lineLabelText(subsystem.businessLine) }}
                </span>
                <span v-else class="weak">—</span>
              </KeyValue>
              <KeyValue label="描述" :value="subsystem?.description" />
              <p v-if="!canEditBaseInfo" class="weak small" style="margin: 12px 0 0">
                编辑基础信息需要本系统的运维组长（OPS_MASTER）权限。
              </p>
            </DataSection>

            <!-- PART-05: this system's CODING connection override (the engine resolves GLOBAL→系统). -->
            <DataSection
              class="coding-override"
              title="CODING 连接覆盖"
              :subtitle="connOverride && connOverride.configured ? '已配置' : '未配置（走全局连接）'"
            >
              <el-alert
                v-if="overrideError"
                type="error"
                :closable="false"
                show-icon
                :title="overrideError"
                style="margin-bottom: 12px"
              />
              <p class="weak small" style="margin: 0 0 12px">
                为本系统配置独立的 CODING 租户（地址 / 团队 / 凭证）；引擎调用按
                <b>全局 → 系统覆盖</b> 的顺序解析，本系统下所有部署单元的构建、部署与检查都优先走这份连接。
                单元任务查询的项目只取本系统的「CODING 项目」，不在此处设置。
                留空凭证表示沿用已保存的凭证；删除覆盖需管理员在数据库操作。
              </p>
              <div v-if="canManage" class="conn-grid">
                <label class="field span-2">
                  <span class="field-label">服务地址</span>
                  <input
                    v-model="overrideForm.baseUrl"
                    class="override-input"
                    placeholder="https://coding.example.com"
                    spellcheck="false"
                  />
                </label>
                <label class="field">
                  <span class="field-label">团队</span>
                  <input
                    v-model="overrideForm.team"
                    class="override-input"
                    placeholder="团队标识"
                    spellcheck="false"
                  />
                </label>
                <label class="field span-2">
                  <span class="field-label">
                    访问凭证
                    <span v-if="connOverride && connOverride.tokenHint" class="weak">
                      （已保存 {{ connOverride.tokenHint }}，留空不修改）
                    </span>
                  </span>
                  <input
                    v-model="overrideForm.token"
                    type="password"
                    class="override-input"
                    placeholder="留空沿用已保存凭证"
                    autocomplete="new-password"
                  />
                </label>
                <div class="span-2">
                  <el-button type="primary" :loading="overrideSaving" @click="saveOverride">
                    保存覆盖
                  </el-button>
                </div>
              </div>
              <div v-else class="weak small">
                需要 <code class="mono">setting:manage</code> 权限才能查看与修改连接覆盖。
              </div>
            </DataSection>
          </div>

          <!-- 部署单元: the existing table and create entry, unchanged -->
          <div v-else-if="section === 'units'" class="section-body">
            <DataSection title="部署单元" :subtitle="`${units.length} 个`" flush>
              <template #actions>
                <el-button v-if="canManageUnits" type="primary" size="small" @click="dialog = true">
                  新建部署单元
                </el-button>
              </template>
              <el-alert
                v-if="unitsError"
                type="error"
                :closable="false"
                show-icon
                :title="unitsError"
                style="margin: 12px 16px 0"
              />
              <el-table v-if="units.length" :data="units" row-key="id" style="width: 100%">
                <el-table-column prop="name" label="名称" min-width="160">
                  <template #default="{ row }">
                    <router-link :to="`/units/${row.id}`" class="strong">{{ row.name }}</router-link>
                    <div class="weak small">{{ row.modulePath || '—' }}</div>
                  </template>
                </el-table-column>
                <el-table-column prop="type" label="类型" width="100" />
                <el-table-column prop="ownerId" label="owner" width="110" />
                <el-table-column prop="frameworkTemplate" label="框架模板" width="120" />
                <el-table-column prop="branchMode" label="分支模式" width="110" />
                <el-table-column label="状态" width="100">
                  <template #default="{ row }">
                    <StatusDot :status="row.status" />
                  </template>
                </el-table-column>
              </el-table>
              <EmptyState
                v-else-if="!unitsLoading"
                title="还没有部署单元"
                hint="部署单元是构建与部署的最小单位。"
              />
              <div v-else style="padding: 24px"><el-skeleton :rows="4" animated /></div>
            </DataSection>
          </div>

          <!-- 职责矩阵: system config + the authority-aware role panel. -->
          <div v-else-if="section === 'matrix'" class="section-body">
            <MatrixPanel
              v-if="caps"
              :subsystem-id="id"
              :caps="caps"
              compact
              @changed="reloadCapsAndOverview"
            />
            <el-alert
              v-else
              type="error"
              :closable="false"
              show-icon
              title="无法读取当前用户在本系统的权限"
            />
          </div>

          <!-- 部署状态: units + release summary (bounded concurrency 4) -->
          <div v-else-if="section === 'status'" class="section-body">
            <DataSection title="部署状态" :subtitle="`${units.length} 个单元`" flush>
              <el-alert
                v-if="unitsError"
                type="error"
                :closable="false"
                show-icon
                :title="unitsError"
                style="margin: 12px 16px 0"
              />
              <el-alert
                v-else-if="summariesError"
                type="warning"
                :closable="false"
                show-icon
                :title="summariesError"
                style="margin: 12px 16px 0"
              />
              <div v-if="unitsLoading && !units.length" style="padding: 24px">
                <el-skeleton :rows="4" animated />
              </div>
              <el-table v-else-if="units.length" :data="units" row-key="id" style="width: 100%">
                <el-table-column label="部署单元" min-width="170">
                  <template #default="{ row }">
                    <router-link :to="`/units/${row.id}`" class="strong">{{ row.name }}</router-link>
                    <div class="weak small">{{ row.modulePath || '—' }}</div>
                  </template>
                </el-table-column>
                <el-table-column prop="type" label="类型" width="90" />
                <el-table-column label="最近发布版本" min-width="160">
                  <template #default="{ row }">
                    <template v-if="latestOf(row.id)">
                      <router-link
                        :to="`/releases/${latestOf(row.id)!.publishNo}`"
                        class="mono"
                      >
                        {{ shortSha(latestOf(row.id)!.digest) }}
                      </router-link>
                      <div class="weak small mono">{{ latestOf(row.id)!.publishNo }}</div>
                    </template>
                    <span v-else class="weak">—</span>
                  </template>
                </el-table-column>
                <el-table-column label="最近发布时间" width="180">
                  <template #default="{ row }">
                    <span class="mono weak">{{ formatDateTime(latestOf(row.id)?.finishedAt) }}</span>
                  </template>
                </el-table-column>
                <el-table-column label="占用锁" min-width="200">
                  <template #default="{ row }">
                    <template v-if="lockOf(row.id)">
                      <el-tag type="warning" disable-transitions>
                        实例 #{{ lockOf(row.id)!.instanceId }}
                      </el-tag>
                      <div class="weak small">
                        到期 {{ formatDateTime(lockOf(row.id)!.expireAt) }}
                      </div>
                    </template>
                    <span v-else class="weak">未占用</span>
                  </template>
                </el-table-column>
              </el-table>
              <div v-else-if="summariesLoading" style="padding: 24px">
                <el-skeleton :rows="4" animated />
              </div>
              <EmptyState
                v-else
                title="还没有部署单元"
                hint="部署单元是构建与部署的最小单位。"
              />
            </DataSection>
          </div>
        </template>
      </main>
    </div>

    <el-dialog v-model="dialog" title="新建部署单元" width="520px">
      <el-form label-position="top">
        <div class="grid grid-2">
          <el-form-item label="名称" required>
            <el-input v-model="form.name" class="unit-name-input" placeholder="例如 quota-api" maxlength="128" />
          </el-form-item>
          <el-form-item label="类型">
            <el-select v-model="form.type" class="unit-type-select" style="width: 100%">
              <el-option label="部署单元" value="UNIT" />
              <el-option label="二方库" value="LIB" />
            </el-select>
          </el-form-item>
          <el-form-item label="owner 工号">
            <el-input v-model="form.ownerId" maxlength="32" />
          </el-form-item>
          <el-form-item v-if="form.type === 'LIB'" label="制品 groupId" required class="lib-coord-group">
            <el-input v-model="form.artifactGroupId" class="lib-group-input" maxlength="128" placeholder="例如 com.sf.demo" />
          </el-form-item>
          <el-form-item v-if="form.type === 'LIB'" label="制品 artifactId" required class="lib-coord-artifact">
            <el-input v-model="form.artifactArtifactId" class="lib-artifact-input" maxlength="128" placeholder="例如 demo-sdk" />
          </el-form-item>
          <el-form-item label="模块路径（共库时用于 commit 比对）">
            <el-input v-model="form.modulePath" maxlength="255" />
          </el-form-item>
        </div>
        <p v-if="form.type === 'LIB'" class="weak small coord-hint">
          二方库必须填写制品坐标；groupId 与 artifactId 分别匹配 {{ ARTIFACT_COORDINATE_HINT }}。
        </p>
        <el-form-item label="框架模板">
          <el-input v-model="form.frameworkTemplate" maxlength="64" />
        </el-form-item>
        <el-divider content-position="left">发版窗口</el-divider>
        <div class="window-create">
          <div class="window-create-switch">
            <span class="weak small">单独设置发版窗口</span>
            <el-switch v-model="form.windowEnabled" class="unit-window-enabled" />
            <span class="weak small">
              {{ form.windowEnabled ? '按本单元规则判定' : '关闭时继承所属系统窗口' }}
            </span>
          </div>
          <template v-if="form.windowEnabled">
            <p class="weak small" style="margin: 8px 0 4px">
              时区 Asia/Shanghai；只有计划时间落在规则内才免审批。最多 {{ WINDOW_RULE_LIMIT }} 条规则。
            </p>
            <div
              v-for="(rule, index) in form.windowRules"
              :key="`wr-${index}`"
              class="window-rule-row"
            >
              <el-select v-model="rule.dayOfWeek" size="small" style="width: 96px">
                <el-option
                  v-for="day in WINDOW_DAYS"
                  :key="day.value"
                  :label="day.label"
                  :value="day.value"
                />
              </el-select>
              <el-time-picker
                v-model="rule.start"
                size="small"
                format="HH:mm"
                value-format="HH:mm"
                placeholder="开始"
                style="width: 110px"
              />
              <span class="weak">→</span>
              <el-time-picker
                v-model="rule.end"
                size="small"
                format="HH:mm"
                value-format="HH:mm"
                placeholder="结束"
                style="width: 110px"
              />
              <el-button link type="danger" size="small" @click="removeWindowRule(index)">删除</el-button>
            </div>
            <p v-if="!form.windowRules.length" class="weak small" style="margin: 6px 0 0">
              还没有规则；开启窗口时至少需要一条，或关闭单独设置。
            </p>
            <el-button
              size="small"
              class="unit-window-add"
              :disabled="form.windowRules.length >= WINDOW_RULE_LIMIT"
              @click="addWindowRule"
            >
              加一条规则
            </el-button>
          </template>
        </div>
      </el-form>
      <template #footer>
        <el-button @click="dialog = false">取消</el-button>
        <el-button type="primary" @click="submit">创建</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="projectDialog" title="编辑系统属性" width="620px">
      <el-form label-position="top">
        <p class="weak small" style="margin: 0 0 12px">
          保存是整体替换：环境 / 业务线与 CODING 项目一起保存。级别在职责矩阵中由运维组长维护。
        </p>
        <div class="grid grid-2">
          <el-form-item label="部署环境（可多选）">
            <el-select v-model="attrsDraft.deployEnvs" multiple collapse-tags style="width: 100%">
              <el-option v-for="o in envOptions" :key="o.code" :label="`${o.code} ${o.label}`" :value="o.code" />
            </el-select>
          </el-form-item>
          <el-form-item label="业务线（可空）">
            <el-select v-model="attrsDraft.businessLine" clearable style="width: 100%">
              <el-option v-for="o in lineOptions" :key="o.code" :label="`${o.code} ${o.label}`" :value="o.code" />
            </el-select>
          </el-form-item>
        </div>
        <el-form-item label="CODING 项目">
          <el-input v-model="projectDraft" placeholder="例如 SCC-QUOTA" maxlength="128" spellcheck="false" />
          <div class="weak small" style="margin-top: 4px; line-height: 1.5">
            单元构建/部署任务查询将使用此项目；未绑定时单元侧查询会报错。
          </div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="projectDialog = false">取消</el-button>
        <el-button type="primary" :loading="savingProject" @click="saveProject">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.workspace {
  display: grid;
  grid-template-columns: 220px minmax(0, 1fr);
  gap: 16px;
  align-items: start;
}

.workspace-side {
  position: sticky;
  top: 16px;
  display: flex;
  flex-direction: column;
  gap: 12px;
  padding: 12px;
  background: var(--surface-2);
  border: 1px solid var(--border);
  border-radius: var(--radius);
}

.system-select {
  width: 100%;
}

.section-menu {
  border-right: none;
  background: transparent;
}

.workspace-main {
  min-width: 0;
}

.section-loading {
  padding: 24px;
  background: var(--surface-2);
  border: 1px solid var(--border);
  border-radius: var(--radius);
}

.overview-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1.25fr);
  gap: 16px;
  align-items: start;
}

.section-body {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.head-badge {
  display: inline-flex;
  align-items: baseline;
  gap: 6px;
  padding: 2px 10px;
  border: 1px solid var(--border);
  border-radius: 999px;
  background: var(--surface);
}

.head-level {
  font-variant-numeric: tabular-nums;
}

.release-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin: 16px 0 8px;
  padding-top: 12px;
  border-top: 1px dashed var(--border);
}

.release-list {
  display: flex;
  flex-direction: column;
}

.release-line {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px 12px;
  padding: 7px 0;
  border-bottom: 1px dashed var(--border);
}

.release-line:last-child {
  border-bottom: none;
}

.release-item {
  flex: 1;
  min-width: 0;
}

.release-time {
  margin-left: auto;
}

.freeze-list {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.text-ok {
  color: var(--accent);
}

.coord-hint {
  margin: -2px 0 12px;
  line-height: 1.6;
}

/* Create-unit window (task 10): the optional rules next to the unit details. */
.window-create {
  padding: 0 0 4px;
}
.window-create-switch {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
}
.window-rule-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  padding: 4px 0;
}
.unit-window-add {
  margin-top: 8px;
}

.override-input {
  width: 100%;
  height: 32px;
  padding: 0 11px;
  border: 1px solid var(--border);
  border-radius: var(--radius);
  background: var(--bg);
  color: var(--text);
  font-size: 13px;
}
.override-input:focus {
  outline: none;
  border-color: var(--accent);
}
.conn-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px 18px;
}
.conn-grid .span-2 {
  grid-column: span 2;
}

@media (max-width: 960px) {
  .workspace {
    grid-template-columns: 1fr;
  }
  .workspace-side {
    position: static;
  }
  .overview-grid {
    grid-template-columns: 1fr;
  }
}
</style>

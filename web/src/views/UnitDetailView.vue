<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  addEnvDe,
  bindCodingTasks,
  deleteUnit,
  getCapabilities,
  getLibDependents,
  getPipelineConfig,
  getSubsystem,
  getUnit,
  getUnitReleaseSummary,
  listAudit,
  listCodingJobs,
  listCodingTasks,
  listEnvDes,
  savePipelineConfig,
  updateUnit
} from '../api'
import type {
  AuditRow,
  BindingView,
  CapabilitiesView,
  CodingJobView,
  EnvDeView,
  LibDependentsView,
  PipelineConfigView,
  UnitReleaseSummaryView,
  UnitView
} from '../api/types'
import { ApiError } from '../api/http'
import PageHeader from '../components/PageHeader.vue'
import DataSection from '../components/DataSection.vue'
import EmptyState from '../components/EmptyState.vue'
import KeyValue from '../components/KeyValue.vue'
import StatusDot from '../components/StatusDot.vue'
import { formatDateTime, shortSha } from '../utils/format'
import { shortTraceId } from '../utils/audit'
import { ARTIFACT_COORDINATE_HINT, artifactCoordinateError } from '../utils/artifact'

const route = useRoute()
const router = useRouter()
const id = Number(route.params.id)

const unit = ref<UnitView | null>(null)
const subsystemName = ref<string | null>(null)
const caps = ref<CapabilitiesView | null>(null)
const summary = ref<UnitReleaseSummaryView | null>(null)
/** The overview's 最近发布 block is loaded after the unit; start pending so it never claims "none". */
const summaryLoading = ref(true)
const summaryError = ref<string | null>(null)
const loading = ref(true)
const error = ref<string | null>(null)
const savingBindings = ref(false)

// Five tabs, synced with `?tab=` (default `overview`; an unknown value falls back to it).
const TABS = ['overview', 'pipeline', 'app', 'deploy', 'audit'] as const
type TabKey = (typeof TABS)[number]
const tab = ref<TabKey>('overview')

watch(
  () => route.query.tab,
  (raw) => {
    const key = Array.isArray(raw) ? raw[0] : raw
    if (key && TABS.includes(key as TabKey)) tab.value = key as TabKey
  },
  { immediate: true }
)
watch(tab, (value) => {
  if (route.query.tab === value) return
  router.replace({ query: { ...route.query, tab: value } })
})

const canManageUnits = computed(() => caps.value?.canManageUnits === true)

const envDes = ref<EnvDeView[]>([])
const savedBindings = ref<Record<string, BindingView>>({})

const KINDS = ['BUILD', 'TEST_DEPLOY', 'PROD_DEPLOY', 'DAILY_DEPLOY'] as const
type Kind = (typeof KINDS)[number] | 'LIB_PUBLISH'

const isLib = computed(() => unit.value?.type === 'LIB')

const bindings = reactive({
  BUILD: { taskId: '', branch: '' },
  TEST_DEPLOY: { taskId: '' },
  PROD_DEPLOY: { taskId: '' },
  DAILY_DEPLOY: { taskId: '' },
  // LIB only (P6-A design §3): the artifact upload task the 入库 node invokes.
  LIB_PUBLISH: { taskId: '' }
})

const hasBinding = (kind: Kind) => Boolean(savedBindings.value[kind]?.taskId)
const bindingSummary = computed(() => {
  // A library has no deployment bindings: only BUILD and the artifact upload apply (P6-A §1).
  if (isLib.value) {
    const bound = (['BUILD', 'LIB_PUBLISH'] as Kind[]).filter(hasBinding).length
    return bound ? `已绑定 ${bound} / 2` : '尚未绑定'
  }
  const bound = KINDS.filter(hasBinding).length
  return bound ? `已绑定 ${bound} / 4` : '尚未绑定'
})

// ---- second-party library (P6-A) ------------------------------------------
// A LIB unit additionally shows its artifact coordinates and the documented dependents heuristic.
// The dependents call is only made for a LIB; a UNIT keeps the page exactly as before.
const libInfo = ref<LibDependentsView | null>(null)
const libLoading = ref(false)
const libError = ref<string | null>(null)

const coordinateText = computed(() => {
  const group = unit.value?.artifactGroupId
  const artifact = unit.value?.artifactArtifactId
  return group && artifact ? `${group}:${artifact}` : '—'
})

async function loadLib() {
  if (!isLib.value) {
    libInfo.value = null
    libError.value = null
    return
  }
  libLoading.value = true
  libError.value = null
  try {
    libInfo.value = await getLibDependents(id)
  } catch (e) {
    libInfo.value = null
    libError.value = e instanceof ApiError ? e.message : '加载依赖单元失败'
  } finally {
    libLoading.value = false
  }
}

const deDialog = ref(false)
const deForm = reactive({ envKind: 'TEST', deName: '', envTag: '', codingDeployTarget: '', deployBatchNo: 0 })

// ---- CODING job candidates -------------------------------------------------
// The picker asks the engine which jobs the system's project has. When the connection is
// missing the lists stay empty and the selects keep allow-create, so an id can still be typed.
const jobOptions = reactive({ BUILD: [] as CodingJobView[], DEPLOY: [] as CodingJobView[] })
const jobsLoading = ref(false)
const jobsHint = ref<string | null>(null)

async function loadJobs() {
  jobsLoading.value = true
  jobsHint.value = null
  try {
    const [build, deploy] = await Promise.all([listCodingJobs(id, 'BUILD'), listCodingJobs(id, 'TEST_DEPLOY')])
    jobOptions.BUILD = build
    jobOptions.DEPLOY = deploy
  } catch (e) {
    jobOptions.BUILD = []
    jobOptions.DEPLOY = []
    jobsHint.value =
      e instanceof ApiError
        ? `读取 CODING 任务失败：${e.message} 可先手动填写任务 ID。`
        : '读取 CODING 任务失败，可先手动填写任务 ID。'
  } finally {
    jobsLoading.value = false
  }
}

const optionLabel = (job: CodingJobView) => (job.name ? `${job.name} · ${job.taskId}` : job.taskId)

// ---- pipeline configuration (P6-C) -----------------------------------------
// The unit-level safe subset of GAP-09 (design §4): environment checks, build/deploy timeouts and the
// batch order. The pane follows the same `canManageUnits` capability as the edit/delete buttons: the
// four operations matrix roles maintain it and platform ADMIN does not. A caller without it gets the
// neutral read-only branch and never calls the endpoint (the save would be 40009). The platform
// `setting:manage` permission no longer gates unit writes. `configured:false` means the unit never
// saved a row, so the form starts on the documented defaults and the page says so.
const pipelineView = ref<PipelineConfigView | null>(null)
const pipelineCanManage = computed(() => canManageUnits.value)
const pipelineLoading = ref(false)
const pipelineError = ref<string | null>(null)
const pipelineSaving = ref(false)
const pipelineForm = reactive({
  envChecksEnabled: true,
  buildTimeoutMinutes: '60',
  deployTimeoutMinutes: '8',
  batchOrder: 'FORWARD'
})

// Display-only names of the three environment checks (the same Chinese labels as the verification
// panel) and the bounds of the two timeout fields. The machine values are the API contract; the page
// keeps no copy of the check enum or of the batch-order enum (the server sends `batchOrderLabel`).
const ENV_CHECKS = [
  { value: 'SECURITY_DYNAMIC', label: '安全动态测试' },
  { value: 'AUTO_TEST', label: '自动化测试' },
  { value: 'DB_NORM', label: '数据库规范' }
] as const
const BUILD_LIMITS = { min: 5, max: 240 }
const DEPLOY_LIMITS = { min: 1, max: 120 }

const pipelineSubtitle = computed(() => {
  if (pipelineLoading.value) return '读取中…'
  if (!pipelineCanManage.value) return '只读'
  const view = pipelineView.value
  if (!view || !view.configured) return '当前为默认配置'
  const state = isLib.value
    ? `构建超时 ${view.buildTimeoutMinutes} 分钟`
    : `构建 ${view.buildTimeoutMinutes} / 部署 ${view.deployTimeoutMinutes} 分钟 · ${view.batchOrderLabel}`
  return view.updatedBy ? `${state} · ${view.updatedBy} 更新于 ${formatDateTime(view.updatedAt)}` : state
})

const pipelineStatus = computed(() => {
  if (pipelineLoading.value) return { label: '读取中…', tone: 'info' as const }
  if (!pipelineCanManage.value) return { label: '只读', tone: 'info' as const }
  return pipelineView.value?.configured
    ? { label: '已保存', tone: 'success' as const }
    : { label: '默认配置', tone: 'info' as const }
})

function fillPipeline(view: PipelineConfigView) {
  pipelineView.value = view
  pipelineForm.envChecksEnabled = view.envChecksEnabled
  pipelineForm.buildTimeoutMinutes = String(view.buildTimeoutMinutes)
  pipelineForm.deployTimeoutMinutes = String(view.deployTimeoutMinutes)
  pipelineForm.batchOrder = view.batchOrder
}

async function loadPipeline() {
  pipelineLoading.value = true
  pipelineError.value = null
  try {
    // The capabilities call may still be in flight when the page mounts, so resolve it here when
    // needed: the pane must not be driven by the platform `setting:manage` permission any more.
    if (!caps.value) {
      const current = unit.value ?? (await getUnit(id))
      if (current.subsystemId) {
        caps.value = await getCapabilities(current.subsystemId).catch(() => null)
      }
    }
    if (!pipelineCanManage.value) {
      // No unit-management authority: do not call the endpoint, show the neutral read-only branch.
      pipelineView.value = null
      return
    }
    fillPipeline(await getPipelineConfig(id))
  } catch (e) {
    pipelineError.value = e instanceof ApiError ? e.message : '读取流水线配置失败'
  } finally {
    pipelineLoading.value = false
  }
}

/** The client-side guard; the server repeats it and answers 40000 with the same Chinese message. */
function minutesError(raw: string, label: string, min: number, max: number): string | null {
  const value = raw.trim()
  if (!value) return `${label}不能为空`
  if (!/^\d+$/.test(value) || Number(value) < min || Number(value) > max) {
    return `${label}需为 ${min}–${max} 之间的整数分钟`
  }
  return null
}

async function savePipeline() {
  const buildError = minutesError(
    pipelineForm.buildTimeoutMinutes,
    '构建超时',
    BUILD_LIMITS.min,
    BUILD_LIMITS.max
  )
  if (buildError) {
    ElMessage.warning(buildError)
    return
  }
  if (!isLib.value) {
    const deployError = minutesError(
      pipelineForm.deployTimeoutMinutes,
      '部署超时',
      DEPLOY_LIMITS.min,
      DEPLOY_LIMITS.max
    )
    if (deployError) {
      ElMessage.warning(deployError)
      return
    }
    // Turning REVERSE on is the high-risk save (design §4): the highest batch deploys first. Ask once,
    // and only when the stored configuration was not already REVERSE — a save while it is on never
    // re-prompts.
    if (pipelineForm.batchOrder === 'REVERSE' && pipelineView.value?.batchOrder !== 'REVERSE') {
      try {
        await ElMessageBox.confirm(
          '逆序批次是高风险：先高批后低批，且只影响此后新建的生产实例；' +
            '测试部署不分批，回滚路径自带逆序、不受此项影响。',
          '保存流水线配置',
          { type: 'warning', confirmButtonText: '确认逆序', cancelButtonText: '取消' }
        )
      } catch {
        return
      }
    }
  }
  pipelineSaving.value = true
  try {
    // Full replacement: a LIB sends its current hidden values back unchanged, so saving the visible
    // build timeout never flips the switch or the batch order it cannot see.
    const view = await savePipelineConfig(id, {
      envChecksEnabled: String(pipelineForm.envChecksEnabled),
      buildTimeoutMinutes: pipelineForm.buildTimeoutMinutes.trim(),
      deployTimeoutMinutes: pipelineForm.deployTimeoutMinutes.trim(),
      batchOrder: pipelineForm.batchOrder
    })
    fillPipeline(view)
    ElMessage.success('流水线配置已保存')
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '保存流水线配置失败')
  } finally {
    pipelineSaving.value = false
  }
}

// ---- edit dialog -----------------------------------------------------------
const editDialog = ref(false)
const saving = ref(false)
const editForm = reactive({
  name: '',
  ownerId: '',
  type: 'UNIT',
  status: 'ACTIVE',
  du: '',
  frameworkTemplate: '',
  branchMode: 'STANDARD',
  description: '',
  module: '',
  tag: '',
  modulePath: '',
  deployType: '',
  imageType: '',
  imageName: '',
  artifactGroupId: '',
  artifactArtifactId: '',
  // Slice 4-2: the unit's own level; empty = inherit the owning subsystem's level.
  level: ''
})

// Switching the type to UNIT drops coordinates: the backend nulls them for a UNIT, so carrying a
// stale value here would only be misleading (P6-A design §4).
watch(
  () => editForm.type,
  (type) => {
    if (type !== 'LIB') {
      editForm.artifactGroupId = ''
      editForm.artifactArtifactId = ''
    }
  }
)

function openEdit() {
  const u = unit.value
  if (!u) return
  editForm.name = u.name ?? ''
  editForm.ownerId = u.ownerId ?? ''
  editForm.type = u.type ?? 'UNIT'
  editForm.status = u.status ?? 'ACTIVE'
  editForm.du = u.du ?? ''
  editForm.frameworkTemplate = u.frameworkTemplate ?? ''
  editForm.branchMode = u.branchMode ?? 'STANDARD'
  editForm.description = u.description ?? ''
  editForm.module = u.module ?? ''
  editForm.tag = u.tag ?? ''
  editForm.modulePath = u.modulePath ?? ''
  editForm.deployType = u.deployType ?? ''
  editForm.imageType = u.imageType ?? ''
  editForm.imageName = u.imageName ?? ''
  editForm.artifactGroupId = u.artifactGroupId ?? ''
  editForm.artifactArtifactId = u.artifactArtifactId ?? ''
  editForm.level = u.level ?? ''
  editDialog.value = true
}

async function submitEdit() {
  if (!editForm.name.trim()) {
    ElMessage.warning('名称必填')
    return
  }
  if (!editForm.ownerId.trim()) {
    ElMessage.warning('负责人必填')
    return
  }
  if (editForm.type === 'LIB') {
    const coordinateError =
      artifactCoordinateError(editForm.artifactGroupId, '制品 groupId') ??
      artifactCoordinateError(editForm.artifactArtifactId, '制品 artifactId')
    if (coordinateError) {
      ElMessage.warning(coordinateError)
      return
    }
  }
  saving.value = true
  try {
    await updateUnit(id, {
      name: editForm.name.trim(),
      ownerId: editForm.ownerId.trim(),
      type: editForm.type,
      status: editForm.status,
      du: editForm.du.trim() || undefined,
      frameworkTemplate: editForm.frameworkTemplate.trim() || undefined,
      branchMode: editForm.branchMode,
      description: editForm.description.trim() || undefined,
      module: editForm.module.trim() || undefined,
      tag: editForm.tag.trim() || undefined,
      modulePath: editForm.modulePath.trim() || undefined,
      deployType: editForm.deployType.trim() || undefined,
      imageType: editForm.imageType.trim() || undefined,
      imageName: editForm.imageName.trim() || undefined,
      artifactGroupId: editForm.type === 'LIB' ? editForm.artifactGroupId.trim() : undefined,
      artifactArtifactId: editForm.type === 'LIB' ? editForm.artifactArtifactId.trim() : undefined,
      // Slice 4-2: always sent — an empty value clears the own level so the unit inherits the
      // subsystem's again (the whole-form replace semantics).
      level: editForm.level || undefined
    })
    editDialog.value = false
    ElMessage.success('部署单元已保存')
    await load()
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '保存失败')
  } finally {
    saving.value = false
  }
}

function applyBindings(list: BindingView[]) {
  const map: Record<string, BindingView> = {}
  for (const b of list) map[b.taskKind] = b
  savedBindings.value = map

  for (const kind of KINDS) {
    bindings[kind].taskId = map[kind]?.taskId ?? ''
  }
  bindings.LIB_PUBLISH.taskId = map.LIB_PUBLISH?.taskId ?? ''
  bindings.BUILD.branch = ''
  try {
    const params = map.BUILD?.paramsJson ? JSON.parse(map.BUILD.paramsJson) : null
    if (params && typeof params.branch === 'string') bindings.BUILD.branch = params.branch
  } catch {
    // params_json is free-form; a non-object payload simply yields no branch hint
  }
}

async function load() {
  loading.value = true
  error.value = null
  try {
    const [u, des, bs] = await Promise.all([getUnit(id), listEnvDes(id), listCodingTasks(id)])
    unit.value = u
    envDes.value = des
    applyBindings(bs)
    await loadLib()
    if (u.subsystemId) {
      void loadContext(u.subsystemId)
    } else {
      // No owning system means no summary to read; stop the pending state instead of spinning.
      summaryLoading.value = false
    }
  } catch (e) {
    error.value = e instanceof ApiError ? e.message : '加载失败'
    summaryLoading.value = false
  } finally {
    loading.value = false
  }
}

/**
 * The header's edit/delete gate and the overview's release summary. The system name and the
 * capabilities are best-effort (a failed read only hides the entries or leaves dashes), but the
 * summary owns a block, so its failure is surfaced: an error must not render as 暂无生产发布.
 */
async function loadContext(subsystemId: number) {
  summaryLoading.value = true
  summaryError.value = null
  try {
    const [system, capabilities, releaseSummary] = await Promise.all([
      getSubsystem(subsystemId).catch(() => null),
      getCapabilities(subsystemId).catch(() => null),
      getUnitReleaseSummary(id).catch((e: unknown) => {
        summaryError.value = e instanceof ApiError ? e.message : '读取最近发布失败'
        return null
      })
    ])
    subsystemName.value = system?.name ?? null
    caps.value = capabilities
    summary.value = releaseSummary
  } finally {
    summaryLoading.value = false
  }
}

// ---- audit log (P4-C) ------------------------------------------------------
// The API's `unitId` filter is the convenience seam (audit design §4): it returns every row whose
// object belongs to this unit, so a release, a gate decision and a unit edit all land here.
const auditRows = ref<AuditRow[]>([])
const auditTotal = ref(0)
const auditPageNo = ref(1)
const auditPageSize = ref(10)
const auditLoading = ref(false)
const auditError = ref<string | null>(null)

async function loadAudit() {
  auditLoading.value = true
  auditError.value = null
  try {
    const page = await listAudit({
      unitId: id,
      page: auditPageNo.value,
      size: auditPageSize.value
    })
    auditRows.value = page.records
    auditTotal.value = page.total
  } catch (e) {
    auditError.value = e instanceof ApiError ? e.message : '加载操作日志失败'
    auditRows.value = []
    auditTotal.value = 0
  } finally {
    auditLoading.value = false
  }
}

function onAuditSizeChange() {
  auditPageNo.value = 1
  loadAudit()
}

function reloadAll() {
  load()
  loadPipeline()
  loadAudit()
}

/**
 * Deletes the unit and returns to the owning system's 部署单元 section (the `?section=units` deep
 * link). A rejection is shown with the server's own message — 40002 names the blocking in-flight
 * pipeline/item/lock, and 40009 explains the missing ops role or the OFFLINE system.
 */
async function removeUnit() {
  const subsystemId = unit.value?.subsystemId
  try {
    await ElMessageBox.confirm(
      '删除后不可恢复，历史记录只保留名称快照。确认删除？',
      '删除部署单元',
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  try {
    await deleteUnit(id)
    ElMessage.success('部署单元已删除')
    // `replace`: the deleted unit's page must not come back through the browser's Back button.
    if (subsystemId) {
      router.replace({ path: `/subsystems/${subsystemId}`, query: { section: 'units' } })
    } else {
      router.replace('/units')
    }
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '删除失败')
  }
}

onMounted(() => {
  load()
  loadJobs()
  loadPipeline()
  loadAudit()
})

async function saveBindings() {
  const list: Array<{ taskKind: string; taskId: string; paramsJson?: string }> = []
  if (bindings.BUILD.taskId.trim()) {
    const params = bindings.BUILD.branch.trim() ? JSON.stringify({ branch: bindings.BUILD.branch.trim() }) : undefined
    list.push({ taskKind: 'BUILD', taskId: bindings.BUILD.taskId.trim(), paramsJson: params })
  }
  for (const kind of ['TEST_DEPLOY', 'PROD_DEPLOY', 'DAILY_DEPLOY'] as const) {
    const taskId = bindings[kind].taskId.trim()
    if (taskId) {
      list.push({ taskKind: kind, taskId })
    }
  }
  if (isLib.value && bindings.LIB_PUBLISH.taskId.trim()) {
    list.push({ taskKind: 'LIB_PUBLISH', taskId: bindings.LIB_PUBLISH.taskId.trim() })
  }
  if (!list.length) {
    ElMessage.warning('至少填写一个 CODING 任务 ID')
    return
  }
  savingBindings.value = true
  try {
    await bindCodingTasks(id, list)
    ElMessage.success('CODING 任务绑定已保存')
    await load()
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '保存失败')
  } finally {
    savingBindings.value = false
  }
}

async function submitDe() {
  if (!deForm.deName.trim()) {
    ElMessage.warning('DE 名称必填')
    return
  }
  try {
    await addEnvDe(id, {
      envKind: deForm.envKind,
      deName: deForm.deName.trim(),
      envTag: deForm.envTag || undefined,
      // PART-05: the DE's explicit CODING-side deployment target; blank keeps the DE name.
      codingDeployTarget: deForm.codingDeployTarget.trim() || undefined,
      deployBatchNo: deForm.deployBatchNo
    })
    deDialog.value = false
    deForm.deName = ''
    deForm.codingDeployTarget = ''
    ElMessage.success('环境 DE 已添加')
    await load()
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '添加失败')
  }
}
</script>

<template>
  <div>
    <PageHeader
      :title="unit?.name ?? '部署单元'"
      :description="unit ? `${unit.type} · ${subsystemName ?? '系统 #' + unit.subsystemId} · owner ${unit.ownerId}` : ''"
    >
      <el-button v-if="canManageUnits" type="primary" @click="openEdit">编辑</el-button>
      <el-button v-if="canManageUnits" type="danger" plain @click="removeUnit">删除</el-button>
      <el-button @click="reloadAll">刷新</el-button>
    </PageHeader>

    <el-alert v-if="error" type="error" :closable="false" show-icon :title="error" style="margin-bottom: 16px" />

    <el-tabs v-model="tab" class="unit-tabs">
      <el-tab-pane label="概述" name="overview">
    <div class="grid" style="grid-template-columns: 360px minmax(0, 1fr)">
      <div class="stack">
        <DataSection title="基本信息">
          <KeyValue label="单元 ID" :value="unit?.id" mono />
          <KeyValue label="所属系统">
            <router-link :to="`/subsystems/${unit?.subsystemId}`">
              {{ subsystemName ?? `#${unit?.subsystemId}` }}
            </router-link>
          </KeyValue>
          <KeyValue label="类型" :value="unit?.type" />
          <KeyValue label="DU" :value="unit?.du" mono />
          <KeyValue label="框架模板" :value="unit?.frameworkTemplate" />
          <KeyValue label="分支模式" :value="unit?.branchMode" />
          <KeyValue label="模块" :value="unit?.module" />
          <KeyValue label="标签" :value="unit?.tag" />
          <KeyValue label="模块路径" :value="unit?.modulePath" mono />
          <KeyValue label="镜像" :value="unit?.imageName" mono />
          <KeyValue label="生效级别">
            <span v-if="unit?.effectiveLevel">{{ unit.effectiveLevel }}</span>
            <span v-else class="weak">—</span>
            <span v-if="unit && !unit.effectiveLevel" class="weak small" style="display: block; margin-top: 2px">
              所属系统不存在，无法继承级别
            </span>
            <span
              v-else-if="unit && !unit.level"
              class="weak small"
              style="display: block; margin-top: 2px"
            >
              单元未单独设置，继承所属系统的级别
            </span>
            <span v-else-if="unit" class="weak small" style="display: block; margin-top: 2px">单元单独设置</span>
          </KeyValue>
          <KeyValue label="状态">
            <StatusDot :status="unit?.status" />
          </KeyValue>
          <KeyValue label="创建时间" :value="formatDateTime(unit?.createdAt)" mono />
        </DataSection>

        <DataSection v-if="isLib" class="lib-coordinates" title="制品坐标" subtitle="Maven">
          <KeyValue label="groupId" :value="unit?.artifactGroupId" mono />
          <KeyValue label="artifactId" :value="unit?.artifactArtifactId" mono />
          <p class="lib-coordinate mono">{{ coordinateText }}</p>
          <p class="weak small lib-note">发布时版本取自变更项的 version；本阶段不接私服，只记录坐标与入库结果。</p>
        </DataSection>

        <DataSection
          v-if="isLib"
          class="lib-dependents"
          title="依赖单元"
          :subtitle="libInfo ? `${libInfo.dependents.length} 个` : undefined"
        >
          <p v-if="libError" class="lib-error small">{{ libError }}</p>
          <template v-else>
            <p class="weak small lib-source">
              依赖来源 <code class="mono">{{ libInfo?.source ?? 'MODULE_PATH' }}</code>：启发式，同系统内
              module_path 等于制品 artifactId 的部署单元；接口能力确定后替换实现不改契约。
            </p>
            <div v-if="libInfo && libInfo.dependents.length" class="lib-dependent-table">
              <el-table :data="libInfo.dependents" row-key="unitId" style="width: 100%">
                <el-table-column label="单元名" min-width="150">
                  <template #default="{ row }">
                    <router-link :to="`/units/${row.unitId}`" class="strong">{{ row.name }}</router-link>
                  </template>
                </el-table-column>
                <el-table-column label="module_path" min-width="150">
                  <template #default="{ row }">
                    <span class="mono">{{ row.modulePath || '—' }}</span>
                  </template>
                </el-table-column>
              </el-table>
            </div>
            <EmptyState
              v-else-if="!libLoading"
              title="暂无依赖单元"
              hint="同系统内没有 module_path 等于制品 artifactId 的部署单元。"
            />
            <div v-else class="loading-block"><el-skeleton :rows="2" animated /></div>
          </template>
        </DataSection>

        <DataSection v-if="!isLib" title="环境 DE" :subtitle="`${envDes.length} 个`">
          <template #actions>
            <el-button v-if="canManageUnits" text @click="deDialog = true">添加</el-button>
          </template>
          <div v-if="envDes.length" class="stack" style="gap: 10px">
            <div v-for="de in envDes" :key="de.id" class="de-row">
              <el-tag size="small" effect="plain">{{ de.envKind }}</el-tag>
              <span class="mono truncate">{{ de.deName }}</span>
              <span class="weak small">批次 {{ de.deployBatchNo }}</span>
            </div>
          </div>
          <EmptyState v-else title="未配置 DE" hint="发布需要至少 1 个测试 DE 与 1 个生产族 DE。" />
        </DataSection>
      </div>

      <div class="stack">
        <DataSection title="最近发布" subtitle="生产环境最近一次成功部署">
          <div v-if="summaryLoading" class="loading-block">
            <el-skeleton :rows="2" animated />
          </div>
          <template v-else-if="summaryError">
            <el-alert type="error" :closable="false" show-icon :title="summaryError" />
            <p class="weak small" style="margin: 8px 0 0">
              读取失败不代表没有发布记录；请使用页头「刷新」重试。
            </p>
          </template>
          <template v-else>
            <template v-if="summary?.latest">
              <KeyValue label="版本">
                <span class="mono" :title="summary.latest.digest">{{ shortSha(summary.latest.digest) }}</span>
              </KeyValue>
              <KeyValue label="发布单">
                <router-link :to="`/releases/${summary.latest.publishNo}`" class="mono">
                  {{ summary.latest.publishNo }}
                </router-link>
              </KeyValue>
              <KeyValue label="完成时间" :value="formatDateTime(summary.latest.finishedAt)" mono />
              <KeyValue label="执行人" :value="summary.latest.executedBy" />
            </template>
            <EmptyState
              v-else-if="!error"
              title="暂无生产发布"
              hint="该单元还没有成功的生产部署记录。"
            />
            <KeyValue v-if="summary?.lock" label="占用锁">
              <el-tag type="warning" disable-transitions>实例 #{{ summary.lock.instanceId }}</el-tag>
              <span class="weak small" style="margin-left: 8px">
                到期 {{ formatDateTime(summary.lock.expireAt) }}
              </span>
            </KeyValue>
          </template>
        </DataSection>
      </div>
    </div>
      </el-tab-pane>

      <el-tab-pane label="流水线配置" name="pipeline">
        <div class="stack">
        <DataSection title="CODING 任务绑定" :subtitle="bindingSummary">
          <template #actions>
            <el-button text :loading="jobsLoading" @click="loadJobs">刷新候选</el-button>
            <el-button v-if="canManageUnits" type="primary" :loading="savingBindings"
              @click="saveBindings">保存</el-button>
          </template>
          <el-form label-position="top">
            <div class="grid grid-2">
              <el-form-item>
                <template #label>
                  <span class="field-label">构建任务 <span class="req">*</span>
                    <span v-if="hasBinding('BUILD')" class="bound">已绑定</span>
                  </span>
                </template>
                <el-select
                  v-model="bindings.BUILD.taskId"
                  filterable
                  allow-create
                  default-first-option
                  :loading="jobsLoading"
                  placeholder="选择 CODING 构建任务"
                  style="width: 100%"
                >
                  <el-option
                    v-for="job in jobOptions.BUILD"
                    :key="job.taskId"
                    :label="optionLabel(job)"
                    :value="job.taskId"
                  />
                </el-select>
              </el-form-item>
              <el-form-item>
                <template #label>
                  <span class="field-label">只读分支
                    <span class="hint-mono">params_json.branch</span>
                  </span>
                </template>
                <el-input v-model="bindings.BUILD.branch" placeholder="release/202611" />
              </el-form-item>
              <el-form-item v-if="isLib">
                <template #label>
                  <span class="field-label">入库发布任务 <span class="req">*</span>
                    <span v-if="hasBinding('LIB_PUBLISH')" class="bound">已绑定</span>
                  </span>
                </template>
                <el-select
                  v-model="bindings.LIB_PUBLISH.taskId"
                  filterable
                  allow-create
                  default-first-option
                  :loading="jobsLoading"
                  placeholder="选择制品上传（publish.start）任务"
                  style="width: 100%"
                >
                  <el-option
                    v-for="job in jobOptions.DEPLOY"
                    :key="job.taskId"
                    :label="optionLabel(job)"
                    :value="job.taskId"
                  />
                </el-select>
              </el-form-item>
              <el-form-item v-if="!isLib">
                <template #label>
                  <span class="field-label">测试部署任务 <span class="req">*</span>
                    <span v-if="hasBinding('TEST_DEPLOY')" class="bound">已绑定</span>
                  </span>
                </template>
                <el-select
                  v-model="bindings.TEST_DEPLOY.taskId"
                  filterable
                  allow-create
                  default-first-option
                  :loading="jobsLoading"
                  placeholder="选择 CODING 部署任务"
                  style="width: 100%"
                >
                  <el-option
                    v-for="job in jobOptions.DEPLOY"
                    :key="job.taskId"
                    :label="optionLabel(job)"
                    :value="job.taskId"
                  />
                </el-select>
              </el-form-item>
              <el-form-item v-if="!isLib">
                <template #label>
                  <span class="field-label">生产部署任务 <span class="req">*</span>
                    <span v-if="hasBinding('PROD_DEPLOY')" class="bound">已绑定</span>
                  </span>
                </template>
                <el-select
                  v-model="bindings.PROD_DEPLOY.taskId"
                  filterable
                  allow-create
                  default-first-option
                  :loading="jobsLoading"
                  placeholder="选择 CODING 部署任务"
                  style="width: 100%"
                >
                  <el-option
                    v-for="job in jobOptions.DEPLOY"
                    :key="job.taskId"
                    :label="optionLabel(job)"
                    :value="job.taskId"
                  />
                </el-select>
              </el-form-item>
              <el-form-item v-if="!isLib">
                <template #label>
                  <span class="field-label">日常部署任务
                    <span v-if="hasBinding('DAILY_DEPLOY')" class="bound">已绑定</span>
                    <span v-else class="weak small">可选</span>
                  </span>
                </template>
                <el-select
                  v-model="bindings.DAILY_DEPLOY.taskId"
                  filterable
                  allow-create
                  default-first-option
                  clearable
                  :loading="jobsLoading"
                  placeholder="留空复用测试部署"
                  style="width: 100%"
                >
                  <el-option
                    v-for="job in jobOptions.DEPLOY"
                    :key="job.taskId"
                    :label="optionLabel(job)"
                    :value="job.taskId"
                  />
                </el-select>
              </el-form-item>
            </div>
          </el-form>
          <p v-if="jobsHint" class="jobs-hint small">{{ jobsHint }}</p>
          <p v-else class="weak small" style="margin: 4px 0 0">
            候选来自所属系统的 CODING 项目；列表里没有的任务可以直接输入任务 ID。
            <template v-if="isLib">二方库只有构建与制品上传（LIB_PUBLISH）两类绑定。</template>
            <template v-else>构建唯一、部署按环境分开；保存按类型覆盖，留空的类型保留原有绑定。</template>
          </p>
          <p class="weak small" style="margin: 4px 0 0">
            <template v-if="isLib">
              二方库发布需「制品坐标 + 构建任务 + 入库发布任务」齐全；缺少 BUILD 分支会在创建变更项时返回 40011。
            </template>
            <template v-else>缺少 BUILD 分支会在创建变更项时返回 40011；部署绑定按发布阶段校验。</template>
          </p>
        </DataSection>

        <DataSection class="unit-pipeline" title="流水线配置" :subtitle="pipelineSubtitle">
          <template #actions>
            <el-tag
              v-if="!pipelineLoading"
              class="pipeline-state"
              size="small"
              effect="plain"
              :type="pipelineStatus.tone"
            >{{ pipelineStatus.label }}</el-tag>
            <el-button
              v-if="pipelineCanManage"
              type="primary"
              class="pipeline-save"
              :disabled="pipelineSaving"
              :loading="pipelineSaving"
              @click="savePipeline"
            >保存</el-button>
          </template>

          <el-alert
            v-if="pipelineError"
            type="error"
            :closable="false"
            show-icon
            :title="pipelineError"
            style="margin-bottom: 12px"
          />

          <div v-if="!pipelineLoading && !pipelineCanManage" class="restricted">
            <span class="strong">只读</span>
            <span class="weak small">
              流水线配置由本系统的运维角色维护；当前账号无维护权限，面板为只读。
            </span>
          </div>

          <template v-else-if="pipelineCanManage">
            <p v-if="pipelineView && !pipelineView.configured" class="pipeline-default weak small">
              当前为默认配置（构建 60 分钟 / 部署 8 分钟 / 顺序 / 环境检查开），本单元尚未保存过。
            </p>

            <div class="pipeline-grid">
              <div v-if="!isLib" class="pipeline-field pipeline-env">
                <span class="pipeline-label">环境级检查</span>
                <span class="switch-row">
                  <el-switch
                    v-model="pipelineForm.envChecksEnabled"
                    class="pipeline-env-switch"
                    active-text="开启"
                    inactive-text="关闭"
                  />
                  <span class="weak small">关闭后新实例不再生成下列检查任务。</span>
                </span>
                <span class="env-checks">
                  <el-tag
                    v-for="check in ENV_CHECKS"
                    :key="check.value"
                    size="small"
                    effect="plain"
                    :type="pipelineForm.envChecksEnabled ? 'success' : 'info'"
                  >
                    {{ check.label }} <code class="mono">{{ check.value }}</code>
                  </el-tag>
                </span>
                <span class="weak small pipeline-env-note">
                  <b>停用对在途评估立即生效</b>：已停用的检查在评估时被忽略且不会补跑；与平台级门禁规则取交集。
                </span>
              </div>

              <label class="pipeline-field">
                <span class="pipeline-label">构建超时</span>
                <el-input
                  v-model="pipelineForm.buildTimeoutMinutes"
                  class="pipeline-build"
                  inputmode="numeric"
                  placeholder="60"
                >
                  <template #append>分钟</template>
                </el-input>
                <span class="weak small">5–240 分钟；BUILD 与 LIB_PUBLISH 的 deadline 取自此值，日常构建同用。</span>
              </label>

              <label v-if="!isLib" class="pipeline-field">
                <span class="pipeline-label">部署超时</span>
                <el-input
                  v-model="pipelineForm.deployTimeoutMinutes"
                  class="pipeline-deploy"
                  inputmode="numeric"
                  placeholder="8"
                >
                  <template #append>分钟</template>
                </el-input>
                <span class="weak small">1–120 分钟；测试 / 生产 / 日常部署共用，默认 8 分钟。</span>
              </label>

              <div v-if="!isLib" class="pipeline-field pipeline-order">
                <span class="pipeline-label">批次顺序</span>
                <el-radio-group v-model="pipelineForm.batchOrder" class="pipeline-order-group">
                  <el-radio-button label="FORWARD">顺序</el-radio-button>
                  <el-radio-button label="REVERSE">逆序</el-radio-button>
                </el-radio-group>
                <span class="weak small">
                  顺序：先低批后高批（默认）。逆序：先高批后低批（<b>高风险</b>，保存时二次确认）；只影响新建的
                  生产实例，测试部署不分批，回滚路径不受此项影响。
                </span>
              </div>
            </div>

            <p v-if="isLib" class="weak small pipeline-lib-note">
              二方库没有 VERIFY 节点与生产部署，环境级检查与批次顺序对它不适用，只保留构建超时（部署超时同样隐藏）。
            </p>
            <p v-if="pipelineView?.updatedBy" class="weak small pipeline-audit">
              最近保存：{{ pipelineView.updatedBy }} · {{ formatDateTime(pipelineView.updatedAt) }}
            </p>
          </template>
        </DataSection>
        </div>
      </el-tab-pane>

      <el-tab-pane label="应用配置" name="app">
        <EmptyState title="应用配置" hint="二期实现" />
      </el-tab-pane>

      <el-tab-pane label="部署配置" name="deploy">
        <EmptyState title="部署配置" hint="二期实现" />
      </el-tab-pane>

      <el-tab-pane label="操作日志" name="audit">
    <DataSection class="unit-audit" title="操作日志" :subtitle="`${auditTotal} 条`" flush>
      <template #actions>
        <span class="weak small">仅本单元</span>
        <el-button text :loading="auditLoading" @click="loadAudit">刷新</el-button>
      </template>

      <div v-if="auditError" class="audit-alert">
        <el-alert type="error" :closable="false" show-icon :title="auditError" />
      </div>

      <el-table v-else-if="auditRows.length" :data="auditRows" row-key="id" style="width: 100%">
        <el-table-column label="时间" width="150">
          <template #default="{ row }">
            <span class="mono weak">{{ formatDateTime(row.createdAt) }}</span>
          </template>
        </el-table-column>
        <el-table-column prop="actor" label="操作人" width="100" />
        <el-table-column label="动作" width="140">
          <template #default="{ row }">
            <el-tag size="small" effect="plain" type="info" :title="row.action">
              {{ row.actionLabel }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="摘要" min-width="260">
          <template #default="{ row }"><span class="summary-cell">{{ row.summary }}</span></template>
        </el-table-column>
        <el-table-column label="原因" min-width="160">
          <template #default="{ row }">
            <span v-if="row.reason">{{ row.reason }}</span>
            <span v-else class="weak">—</span>
          </template>
        </el-table-column>
        <el-table-column label="traceId" width="110">
          <template #default="{ row }">
            <span
              v-if="row.traceId"
              class="mono weak trace-id"
              :title="row.traceId"
            >{{ shortTraceId(row.traceId) }}</span>
            <span v-else class="weak">—</span>
          </template>
        </el-table-column>
      </el-table>

      <EmptyState
        v-else-if="!auditLoading"
        title="尚无操作日志"
        hint="发布、门禁、封板、回滚与本单元的配置变更都会记录在这里。"
      />
      <div v-else class="loading-block"><el-skeleton :rows="3" animated /></div>

      <div v-if="auditTotal > 0" class="pager">
        <el-pagination
          v-model:current-page="auditPageNo"
          v-model:page-size="auditPageSize"
          :total="auditTotal"
          :page-sizes="[10, 20, 50]"
          layout="total, sizes, prev, pager, next"
          background
          @current-change="loadAudit"
          @size-change="onAuditSizeChange"
        />
      </div>
    </DataSection>
      </el-tab-pane>
    </el-tabs>

    <p class="weak small footnote">
      CODING 连接在「设置 → CODING 对接」维护；任务候选只来自所属系统的 CODING 项目，系统未绑定时查询会报错（请先在系统详情绑定）。
      端点模板在 <code class="mono">coding-endpoints.yml</code>，改配置即可，不需要改代码。
    </p>

    <el-dialog v-model="editDialog" title="编辑部署单元" width="640px" top="6vh">
      <div class="dialog-scroll">
        <el-form label-position="top">
        <div class="grid grid-2">
          <el-form-item label="名称" required>
            <el-input v-model="editForm.name" placeholder="例如 quota-api" />
          </el-form-item>
          <el-form-item label="负责人" required>
            <el-input v-model="editForm.ownerId" placeholder="工号，需为在职员工" />
          </el-form-item>
          <el-form-item label="类型">
            <el-select v-model="editForm.type" style="width: 100%">
              <el-option label="部署单元" value="UNIT" />
              <el-option label="二方库" value="LIB" />
            </el-select>
          </el-form-item>
          <el-form-item label="状态">
            <el-select v-model="editForm.status" style="width: 100%">
              <el-option label="ACTIVE" value="ACTIVE" />
              <el-option label="INACTIVE" value="INACTIVE" />
            </el-select>
          </el-form-item>
          <el-form-item v-if="editForm.type === 'LIB'" label="制品 groupId" required class="lib-coord-group">
            <el-input v-model="editForm.artifactGroupId" class="lib-group-input" maxlength="128" placeholder="例如 com.sf.demo" />
          </el-form-item>
          <el-form-item v-if="editForm.type === 'LIB'" label="制品 artifactId" required class="lib-coord-artifact">
            <el-input v-model="editForm.artifactArtifactId" class="lib-artifact-input" maxlength="128" placeholder="例如 demo-sdk" />
          </el-form-item>
          <el-form-item label="模块（仅筛选/标签）">
            <el-input v-model="editForm.module" placeholder="例如 配额、计费" />
          </el-form-item>
          <el-form-item label="标签（仅筛选/标签）">
            <el-input v-model="editForm.tag" placeholder="单个值，例如 core" />
          </el-form-item>
          <el-form-item label="DU">
            <el-input v-model="editForm.du" placeholder="DU-QUOTA" />
          </el-form-item>
          <el-form-item label="框架模板">
            <el-input v-model="editForm.frameworkTemplate" placeholder="spring-boot" />
          </el-form-item>
          <el-form-item label="分支模式">
            <el-select v-model="editForm.branchMode" style="width: 100%">
              <el-option label="STANDARD" value="STANDARD" />
              <el-option label="COMPATIBLE" value="COMPATIBLE" />
            </el-select>
          </el-form-item>
          <el-form-item label="模块路径（共库 commit 比对）">
            <el-input v-model="editForm.modulePath" placeholder="outbound-os" />
          </el-form-item>
          <el-form-item label="部署类型">
            <el-input v-model="editForm.deployType" placeholder="K8S" />
          </el-form-item>
          <el-form-item label="镜像类型">
            <el-input v-model="editForm.imageType" placeholder="IMAGE" />
          </el-form-item>
          <!-- Slice 4-2: the unit's own level; clearing it makes the unit inherit the subsystem's. -->
          <el-form-item label="级别（留空继承系统）">
            <el-select v-model="editForm.level" clearable style="width: 100%">
              <el-option v-for="l in ['L1', 'L2', 'L3']" :key="l" :label="l" :value="l" />
            </el-select>
          </el-form-item>
        </div>
        <p v-if="editForm.type === 'LIB'" class="weak small coord-hint">
          二方库必须填写制品坐标；groupId 与 artifactId 分别匹配 {{ ARTIFACT_COORDINATE_HINT }}。
        </p>
        <el-form-item label="镜像名称">
          <el-input v-model="editForm.imageName" placeholder="quota-api:latest" />
        </el-form-item>
        <el-form-item label="描述">
          <el-input v-model="editForm.description" type="textarea" :rows="2" placeholder="一句话说明这个单元" />
        </el-form-item>
        </el-form>
        <p class="weak small" style="margin: -4px 0 0">
          保存是整体替换：留空的可选字段会被清空。模块与标签只用于筛选和展示，不进入构建/部署参数。
          <template v-if="editForm.type === 'LIB'">二方库的制品坐标必填；切回 UNIT 时坐标会被清空。</template>
        </p>
      </div>
      <template #footer>
        <el-button @click="editDialog = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submitEdit">保存</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="deDialog" title="添加环境 DE" width="480px">
      <el-form label-position="top">
        <div class="grid grid-2">
          <el-form-item label="环境类型" required>
            <el-select v-model="deForm.envKind" style="width: 100%">
              <el-option v-for="k in ['TEST', 'DAILY', 'PROD', 'DR', 'BLUE']" :key="k" :label="k" :value="k" />
            </el-select>
          </el-form-item>
          <el-form-item label="批次号">
            <el-input-number v-model="deForm.deployBatchNo" :min="0" style="width: 100%" />
          </el-form-item>
        </div>
        <el-form-item label="DE 名称" required>
          <el-input v-model="deForm.deName" placeholder="例如 cwsp-quota-api-sit" />
        </el-form-item>
        <el-form-item label="环境标签">
          <el-input v-model="deForm.envTag" placeholder="例如 sit2 / prod2" />
        </el-form-item>
        <!-- PART-05: the explicit CODING-side deployment target of this DE. -->
        <el-form-item label="CODING 部署目标">
          <el-input v-model="deForm.codingDeployTarget" placeholder="留空则用 DE 名称" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="deDialog = false">取消</el-button>
        <el-button type="primary" @click="submitDe">添加</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.de-row {
  display: flex;
  align-items: center;
  gap: 10px;
}

.field-label {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}
.req {
  color: var(--danger);
  font-weight: 600;
}
.hint-mono {
  font-family: ui-monospace, 'JetBrains Mono', Consolas, 'Courier New', monospace;
  font-size: 11px;
  color: var(--text-3);
  font-weight: 400;
}
.bound {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 11px;
  font-weight: 400;
  color: var(--text-3);
}
.bound::before {
  content: '';
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--accent);
}

.footnote {
  margin: 16px 2px 0;
  line-height: 1.7;
}
.footnote code {
  color: var(--text-2);
}
.jobs-hint {
  margin: 4px 0 0;
  color: var(--warn);
}
.dialog-scroll {
  max-height: 62vh;
  overflow-y: auto;
  padding-right: 6px;
}

/* LIB blocks (P6-A): coordinates and the heuristic dependents table. */
.lib-coordinate {
  margin: 10px 0 0;
  padding: 8px 10px;
  border: 1px solid var(--border);
  border-radius: 6px;
  background: var(--surface-3);
  color: var(--text);
  font-size: 13px;
  word-break: break-all;
}
.lib-note,
.lib-source {
  margin: 8px 0 0;
  line-height: 1.6;
}
.lib-source code {
  color: var(--text-2);
}
.lib-dependent-table {
  margin-top: 8px;
}
.lib-error {
  margin: 4px 0;
  color: var(--danger);
}
.coord-hint {
  margin: -2px 0 12px;
  line-height: 1.6;
}

/* 流水线配置 (P6-C): the safe subset of GAP-09, a field grid like the settings-page blocks. */
.pipeline-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 14px 18px;
}
.pipeline-env {
  grid-column: 1 / -1;
}
.pipeline-field {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.pipeline-label {
  font-size: 12px;
  color: var(--text-2);
}
.switch-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
}
.env-checks {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
.env-checks code {
  color: var(--text-3);
}
.pipeline-env-note {
  line-height: 1.7;
}
.pipeline-default {
  margin: 0 0 12px;
  padding: 8px 10px;
  border: 1px solid var(--border);
  border-left: 3px solid var(--text-3);
  border-radius: var(--radius-sm);
  background: var(--surface-3);
}
.pipeline-order-group {
  align-self: flex-start;
}
.pipeline-audit,
.pipeline-lib-note {
  margin: 10px 0 0;
  line-height: 1.6;
}
.restricted {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 12px 14px;
  border: 1px dashed var(--border-strong);
  border-radius: var(--radius-sm);
  background: var(--surface);
}

/* 操作日志: a full-width table under the two-column overview, matching the records page. */
.unit-audit {
  margin-top: 16px;
}
.audit-alert {
  padding: 14px 18px;
}
.summary-cell {
  line-height: 1.5;
}
.trace-id {
  cursor: help;
}
.loading-block {
  padding: 24px;
}
.pager {
  display: flex;
  justify-content: flex-end;
  padding: 12px 18px;
  border-top: 1px solid var(--border);
}

@media (max-width: 960px) {
  .grid {
    grid-template-columns: 1fr !important;
  }
  .pipeline-grid {
    grid-template-columns: 1fr !important;
  }
}
</style>
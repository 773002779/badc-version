<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  getCapabilities,
  getMatrix,
  getSubsystem,
  listUnitWindows,
  saveLevel,
  saveMatrixRole,
  searchUsers
} from '../api'
import type {
  CapabilitiesView,
  MatrixRowView,
  UnitWindowEffectiveView,
  UnitWindowView,
  UserBriefView
} from '../api/types'
import { ApiError, currentUser } from '../api/http'
import DataSection from './DataSection.vue'
import EmptyState from './EmptyState.vue'
import WindowPanel from './WindowPanel.vue'
import { MATRIX_ROLES, type MatrixRoleName } from '../utils/matrix'
import { windowRuleSummary } from '../utils/window'

/**
 * 职责矩阵 panel, shared by the system workspace and `/matrix`.
 *
 * The caller's capabilities decide each underlying role's mode:
 *   * FULL — `editableRoles`: add/remove members and save the role;
 *   * SELF — `selfRoles`: the caller holds the role and may only hand it over;
 *   * READ — everything else: chips plus the manager that can maintain it.
 *
 * A per-role save is immediate and notifies the role's current members, so any save that removes
 * someone first asks for confirmation. Business rejections are shown inline and never disable the
 * other rows.
 */
const props = withDefaults(
  defineProps<{
    subsystemId: number
    caps: CapabilitiesView
    /** Tighter rows for the workspace section; the system config stays visible either way. */
    compact?: boolean
  }>(),
  { compact: false }
)

const emit = defineEmits<{ changed: [] }>()

interface Member {
  userId: string
  userName: string
}

type RoleDef = (typeof MATRIX_ROLES)[number]

const LEVELS = ['L1', 'L2', 'L3'] as const
const CHANGE_CONFIRM = '变更立即生效，并将通知该角色的当前成员'

/**
 * The manager that owns one role when the caller can neither edit nor hand it over.
 *
 * This must mirror the backend `SubsystemAuthority.MANAGERS` map
 * (`server/src/main/java/com/sf/release/application/SubsystemAuthority.java`): target role → the
 * roles that may fully replace it. Keep both in sync whenever the authority contract changes.
 */
const MANAGER_OF: Record<MatrixRoleName, MatrixRoleName> = {
  PM: 'PRIMARY_OPS',
  PRODUCT: 'DEV_LEAD',
  DEV_LEAD: 'PRIMARY_OPS',
  DEV: 'DEV_LEAD',
  TEST: 'DEV_LEAD',
  OPS_LEAD: 'PRIMARY_OPS',
  OPS_MASTER: 'OPS_LEAD',
  PRIMARY_OPS: 'OPS_MASTER',
  BACKUP_OPS: 'OPS_MASTER'
}

const PLAIN_ROLES: RoleDef[] = MATRIX_ROLES.filter(
  (role) => role.role !== 'PRIMARY_OPS' && role.role !== 'BACKUP_OPS'
)
const OPS_ROLES: RoleDef[] = MATRIX_ROLES.filter(
  (role) => role.role === 'PRIMARY_OPS' || role.role === 'BACKUP_OPS'
)

/** Seven single roles, then the one 「运维」 group with its 主/备 sub-blocks. */
const GROUPS = [
  { key: 'plain', label: '', roles: PLAIN_ROLES },
  { key: 'ops', label: '运维', roles: OPS_ROLES }
]

const currentCaps = ref<CapabilitiesView>(props.caps)

// ------------------------------------------------------------------ matrix state

const draft = ref<Record<string, Member[]>>(emptyDraft())
/** The last persisted matrix; confirmations compare against this, not unsaved edits. */
const serverMembers = ref<Record<string, Member[]>>(emptyDraft())
const dirtyRoles = ref(new Set<string>())
const savingRoles = ref<string[]>([])
const matrixReady = ref(false)
const matrixLoading = ref(false)
const matrixError = ref<string | null>(null)

let matrixToken = 0

/** Every role rendered even when it has no holder; the API only returns filled rows. */
function emptyDraft(): Record<string, Member[]> {
  return Object.fromEntries(MATRIX_ROLES.map((role) => [role.role, [] as Member[]]))
}

function applyMatrix(rows: MatrixRowView[], preserveDirty = false) {
  const next = emptyDraft()
  const persisted = emptyDraft()
  for (const row of rows) {
    const member = { userId: row.userId, userName: row.userName || row.userId }
    if (next[row.role]) next[row.role].push(member)
    if (persisted[row.role]) persisted[row.role].push(member)
  }
  if (preserveDirty) {
    for (const role of dirtyRoles.value) next[role] = draft.value[role] ?? []
  }
  draft.value = next
  serverMembers.value = persisted
  matrixReady.value = true
}

async function loadMatrix(preserveDirty = false) {
  const systemId = props.subsystemId
  const token = ++matrixToken
  matrixLoading.value = true
  matrixError.value = null
  try {
    const rows = await getMatrix(systemId)
    if (token !== matrixToken || props.subsystemId !== systemId) return
    applyMatrix(rows, preserveDirty)
  } catch (e) {
    if (token !== matrixToken || props.subsystemId !== systemId) return
    matrixError.value = e instanceof ApiError ? e.message : '读取职责矩阵失败'
    matrixReady.value = false
  } finally {
    if (token === matrixToken) matrixLoading.value = false
  }
}

const filledRoleCount = computed(
  () => Object.values(draft.value).filter((members) => members.length > 0).length
)

const matrixSubtitle = computed(() => {
  if (matrixError.value) return '读取失败'
  if (!matrixReady.value) return '读取中…'
  return `已设置 ${filledRoleCount.value} / ${MATRIX_ROLES.length} 个角色`
})

function roleLabel(role: string): string {
  return MATRIX_ROLES.find((item) => item.role === role)?.label ?? role
}

function membersOf(role: string): Member[] {
  return draft.value[role] ?? []
}

function sameUser(a: string, b: string): boolean {
  return a.toLowerCase() === b.toLowerCase()
}

function hasMember(role: string, userId: string): boolean {
  return membersOf(role).some((member) => sameUser(member.userId, userId))
}

function memberIds(role: string): string[] {
  return membersOf(role).map((member) => member.userId)
}

function modeOf(role: string): 'full' | 'self' | 'read' {
  if (currentCaps.value.editableRoles.includes(role)) return 'full'
  if (currentCaps.value.selfRoles.includes(role)) return 'self'
  return 'read'
}

function readonlyReason(role: string): string {
  const manager = MANAGER_OF[role as MatrixRoleName]
  const label = manager ? roleLabel(manager) : '上级角色'
  return `需要${label}维护`
}

function isDirty(role: string): boolean {
  return dirtyRoles.value.has(role)
}

function markDirty(role: string) {
  const next = new Set(dirtyRoles.value)
  next.add(role)
  dirtyRoles.value = next
}

function markClean(role: string) {
  const next = new Set(dirtyRoles.value)
  next.delete(role)
  dirtyRoles.value = next
}

function isSaving(role: string): boolean {
  return savingRoles.value.includes(role)
}

function setSaving(role: string, on: boolean) {
  const next = new Set(savingRoles.value)
  if (on) next.add(role)
  else next.delete(role)
  savingRoles.value = [...next]
}

// ---------------------------------------------------------- unsaved role edits

function removeMember(role: string, userId: string) {
  draft.value = {
    ...draft.value,
    [role]: membersOf(role).filter((member) => !sameUser(member.userId, userId))
  }
  markDirty(role)
}

function addMember(role: string, userId: string) {
  const id = (userId ?? '').trim()
  if (!id) return
  if (hasMember(role, id)) {
    ElMessage.warning('该成员已在此角色下')
  } else {
    const user = userCache.get(id)
    draft.value = {
      ...draft.value,
      [role]: [...membersOf(role), { userId: id, userName: user?.name || id }]
    }
    markDirty(role)
  }
  pick.value = { ...pick.value, [role]: '' }
}

// ------------------------------------------------------ member type-ahead

/**
 * One shared option list: Element Plus renders only one dropdown at a time, so the last search
 * feeds whichever role row (or the handover dialog) the operator is typing in.
 */
const userOptions = ref<UserBriefView[]>([])
const userLoading = ref(false)
const userCache = new Map<string, UserBriefView>()
const pick = ref<Record<string, string>>({})

async function searchUserOptions(keyword: string) {
  const term = keyword.trim()
  if (!term) {
    userOptions.value = []
    return
  }
  userLoading.value = true
  try {
    userOptions.value = await searchUsers(term)
    for (const user of userOptions.value) userCache.set(user.id, user)
  } catch {
    userOptions.value = []
  } finally {
    userLoading.value = false
  }
}

function pickLabel(user: UserBriefView): string {
  return user.name ? `${user.id} ${user.name}` : user.id
}

function optionDisabled(role: string, userId: string): boolean {
  return hasMember(role, userId)
}

// --------------------------------------------------------------- save a role

async function confirmChange(title: string): Promise<boolean> {
  try {
    await ElMessageBox.confirm(CHANGE_CONFIRM, title, {
      type: 'warning',
      confirmButtonText: '确认变更',
      cancelButtonText: '取消'
    })
    return true
  } catch {
    return false
  }
}

/**
 * True when the desired members drop one of the persisted holders (a real removal).
 *
 * Only a successful matrix read fills `serverMembers`; before that an empty map is not the server
 * truth. Fail safe by treating the change as a removal so no caller can silently drop holders.
 */
function removesAnyone(role: string, desired: string[]): boolean {
  if (!matrixReady.value) return true
  const current = serverMembers.value[role] ?? []
  const wanted = new Set(desired.map((id) => id.toLowerCase()))
  return current.some((member) => !wanted.has(member.userId.toLowerCase()))
}

async function saveFull(role: string) {
  // Hard gate: without a loaded matrix the draft is empty, so a save would replace the whole role.
  if (!matrixReady.value || matrixLoading.value || isSaving(role)) return
  const systemId = props.subsystemId
  const desired = memberIds(role)
  // Mark saving before the confirm so a second click cannot open a duplicate request window.
  setSaving(role, true)
  if (removesAnyone(role, desired)) {
    const confirmed = await confirmChange(`保存${roleLabel(role)}`)
    if (!confirmed) {
      setSaving(role, false)
      return
    }
  }
  if (!matrixReady.value || props.subsystemId !== systemId) {
    setSaving(role, false)
    return
  }
  try {
    const saved = await saveMatrixRole(systemId, role, desired)
    if (props.subsystemId !== systemId) return
    markClean(role)
    applyMatrix(saved, true)
    ElMessage.success(`${roleLabel(role)}已保存`)
    await refreshAfterChange()
    if (props.subsystemId === systemId) emit('changed')
  } catch (e) {
    if (props.subsystemId === systemId) {
      ElMessage.error(e instanceof ApiError ? e.message : '保存失败')
    }
  } finally {
    setSaving(role, false)
  }
}

async function refreshAfterChange() {
  await Promise.all([loadMatrix(true), loadCaps()])
}

// ------------------------------------------------------------- self handover

const handoverOpen = ref(false)
const handoverRole = ref('')
const handoverPick = ref('')
const handoverSaving = ref(false)

const handoverRoleLabel = computed(() => (handoverRole.value ? roleLabel(handoverRole.value) : ''))

function openHandover(role: string) {
  handoverRole.value = role
  handoverPick.value = ''
  userOptions.value = []
  handoverOpen.value = true
}

async function submitHandover() {
  // Hard gate: without a loaded matrix `serverMembers` is empty and the handover math is wrong.
  if (!matrixReady.value || matrixLoading.value || handoverSaving.value) return
  const role = handoverRole.value
  if (!role) return
  const picked = handoverPick.value.trim()
  if (!picked) {
    ElMessage.warning('请选择接收该角色的人员')
    return
  }
  const systemId = props.subsystemId
  const me = currentUser()
  const current = serverMembers.value[role] ?? []
  const others = current.filter((member) => !sameUser(member.userId, me))
  if (others.some((member) => sameUser(member.userId, picked))) {
    ElMessage.warning('该人员已在当前角色中')
    return
  }
  const desired = [...others.map((member) => member.userId), picked]
  // Mark saving before the confirm so a second click cannot issue a duplicate handover.
  handoverSaving.value = true
  if (!(await confirmChange(`移交${handoverRoleLabel.value}`))) {
    handoverSaving.value = false
    return
  }
  if (!matrixReady.value || props.subsystemId !== systemId) {
    handoverSaving.value = false
    return
  }

  try {
    await saveMatrixRole(systemId, role, desired)
    if (props.subsystemId !== systemId) return
    handoverOpen.value = false
    markClean(role)
    ElMessage.success(`${handoverRoleLabel.value}已移交`)
    await refreshAfterChange()
    if (props.subsystemId === systemId) emit('changed')
  } catch (e) {
    if (props.subsystemId === systemId) {
      ElMessage.error(e instanceof ApiError ? e.message : '移交失败')
    }
  } finally {
    handoverSaving.value = false
  }
}

// ------------------------------------------------------------ system level

const levelValue = ref('')
const levelDraft = ref('L3')
const levelLoading = ref(false)
const levelLoaded = ref(false)
const levelSaving = ref(false)
const levelError = ref<string | null>(null)
let levelToken = 0

async function loadLevel() {
  const systemId = props.subsystemId
  const token = ++levelToken
  levelLoading.value = true
  levelError.value = null
  levelLoaded.value = false
  try {
    const view = await getSubsystem(systemId)
    if (token !== levelToken || props.subsystemId !== systemId) return
    levelValue.value = view.level ?? ''
    levelDraft.value = view.level || 'L3'
    levelLoaded.value = true
  } catch (e) {
    if (token !== levelToken || props.subsystemId !== systemId) return
    levelError.value = e instanceof ApiError ? e.message : '读取系统级别失败'
  } finally {
    if (token === levelToken) levelLoading.value = false
  }
}

async function saveLevelChange() {
  if (!currentCaps.value.canEditLevel || !levelDraft.value) return
  const systemId = props.subsystemId
  levelSaving.value = true
  try {
    await saveLevel(systemId, levelDraft.value)
    if (props.subsystemId !== systemId) return
    levelValue.value = levelDraft.value
    ElMessage.success('系统级别已保存')
    await loadCaps()
    // `loadCaps` may have spanned a system switch; never emit for the previous system.
    if (props.subsystemId !== systemId) return
    emit('changed')
  } catch (e) {
    if (props.subsystemId === systemId) {
      ElMessage.error(e instanceof ApiError ? e.message : '保存系统级别失败')
    }
  } finally {
    levelSaving.value = false
  }
}

// ------------------------------------------------------------------ loading

let capsToken = 0

async function loadCaps() {
  const systemId = props.subsystemId
  const token = ++capsToken
  try {
    const capabilities = await getCapabilities(systemId)
    if (token !== capsToken || props.subsystemId !== systemId) return
    currentCaps.value = capabilities
  } catch {
    // Keep the last known capabilities; the parent still owns the page-level error.
  }
}

function resetPanel() {
  draft.value = emptyDraft()
  serverMembers.value = emptyDraft()
  dirtyRoles.value = new Set()
  savingRoles.value = []
  matrixReady.value = false
  matrixError.value = null
  handoverOpen.value = false
  handoverRole.value = ''
  handoverPick.value = ''
  userOptions.value = []
  levelValue.value = ''
  levelDraft.value = 'L3'
  levelLoaded.value = false
  levelError.value = null
  currentCaps.value = props.caps
  unitWindows.value = []
  unitWindowsLoading.value = false
  unitWindowsError.value = null
  unitDrawerOpen.value = false
  editingUnitId.value = null
  editingUnitName.value = ''
  unitWindowsToken += 1
}

async function loadPanel() {
  const systemId = props.subsystemId
  resetPanel()
  if (!Number.isFinite(systemId) || systemId <= 0) {
    matrixError.value = '系统不存在'
    return
  }
  await Promise.all([loadMatrix(false), loadCaps(), loadLevel(), reloadUnitWindows()])
}

async function retryLoad() {
  await loadPanel()
}

function onWindowChanged() {
  // Inherited rows display the system window, so a system-window save must refresh the unit list
  // too — otherwise every `configured: false` row keeps showing the previous effective window.
  void reloadUnitWindows()
  emit('changed')
}

// ------------------------------------------------- unit windows (task 10)
// The effective window of every unit of the system, plus whether the unit has its own override
// (`configured`). Editing one opens the shared `WindowPanel` for that unit in a drawer, so the
// editor here is the same component as the unit page used to show — no second implementation.
const unitWindows = ref<UnitWindowView[]>([])
const unitWindowsLoading = ref(false)
const unitWindowsError = ref<string | null>(null)
const unitDrawerOpen = ref(false)
const editingUnitId = ref<number | null>(null)
const editingUnitName = ref('')
let unitWindowsToken = 0

/** One line per unit: the effective window, or why every planned time is outside it. */
function windowSummary(window: UnitWindowEffectiveView | null): string {
  if (!window) return '未配置（任何时间都在窗口外）'
  if (!window.enabled) return '限制已关闭（恒在窗口内）'
  return windowRuleSummary(window)
}

function openUnitWindow(row: UnitWindowView) {
  editingUnitId.value = row.unitId
  editingUnitName.value = row.unitName
  unitDrawerOpen.value = true
}

function closeUnitWindow() {
  unitDrawerOpen.value = false
  editingUnitId.value = null
  editingUnitName.value = ''
}

async function reloadUnitWindows() {
  const systemId = props.subsystemId
  const token = ++unitWindowsToken
  unitWindowsLoading.value = true
  unitWindowsError.value = null
  try {
    const rows = await listUnitWindows(systemId)
    if (token !== unitWindowsToken || props.subsystemId !== systemId) return
    unitWindows.value = rows
  } catch (e) {
    if (token !== unitWindowsToken || props.subsystemId !== systemId) return
    // Keep the last good rows instead of blanking the table: the banner above it says the refresh
    // failed, so stale rows are flagged rather than silently presented as current — or as "no units".
    unitWindowsError.value = e instanceof ApiError ? e.message : '读取部署单元窗口失败'
  } finally {
    if (token === unitWindowsToken) unitWindowsLoading.value = false
  }
}

watch(
  () => props.subsystemId,
  () => {
    void loadPanel()
  },
  { immediate: true }
)

// The parent replaces `caps` after a `changed` event (and on a system switch). Keep the local copy
// in sync without taking ownership of the prop.
watch(
  () => props.caps,
  (value) => {
    currentCaps.value = value
  }
)

defineExpose({ reload: loadPanel })
</script>

<template>
  <div class="matrix-panel" :class="{ 'matrix-panel-compact': compact }">
    <!-- 系统发布配置: level + the system's release window. -->
    <DataSection title="系统发布配置" subtitle="级别由运维组长维护；发版窗口沿用 window:manage">
      <div class="matrix-config-row">
        <span class="matrix-config-key">系统级别</span>
        <template v-if="currentCaps.canEditLevel">
          <el-select
            v-model="levelDraft"
            class="matrix-level-select"
            size="small"
            style="width: 110px"
            :loading="levelLoading"
            :disabled="levelLoading"
          >
            <el-option v-for="level in LEVELS" :key="level" :label="level" :value="level" />
          </el-select>
          <el-button
            class="matrix-level-save"
            type="primary"
            size="small"
            :loading="levelSaving"
            :disabled="levelLoading || !levelLoaded || levelDraft === levelValue"
            @click="saveLevelChange"
          >
            保存
          </el-button>
          <span class="weak small">变更立即生效并写入审计</span>
        </template>
        <template v-else>
          <el-tag disable-transitions>{{ levelLoading ? '读取中…' : levelValue || '—' }}</el-tag>
          <span class="weak small">需要运维组长（OPS_MASTER）维护</span>
        </template>
      </div>
      <el-alert
        v-if="levelError"
        type="error"
        :closable="false"
        show-icon
        :title="levelError"
        style="margin-top: 10px"
      />
    </DataSection>

    <WindowPanel
      class="matrix-window"
      scope="SUBSYSTEM"
      :scope-id="subsystemId"
      :can-edit="currentCaps.canEditWindow"
      @changed="onWindowChanged"
    />

    <!-- 部署单元窗口 (task 10): each unit's effective window, with the shared editor in a drawer. -->
    <DataSection
      class="matrix-unit-windows"
      title="部署单元窗口"
      :subtitle="
        unitWindowsError ? '读取失败' : unitWindowsLoading ? '读取中…' : `${unitWindows.length} 个单元`
      "
      flush
    >
      <div v-if="unitWindowsError" class="matrix-error">
        <el-alert type="error" :closable="false" show-icon :title="unitWindowsError" />
        <el-button size="small" :loading="unitWindowsLoading" @click="reloadUnitWindows">
          重试
        </el-button>
      </div>
      <div v-if="unitWindowsLoading && !unitWindows.length" class="matrix-loading">
        <el-skeleton :rows="3" animated />
      </div>
      <el-table v-else-if="unitWindows.length" :data="unitWindows" row-key="unitId" style="width: 100%">
        <el-table-column prop="unitName" label="部署单元" min-width="160">
          <template #default="{ row }">
            <span class="strong">{{ row.unitName }}</span>
            <span class="weak small mono" style="margin-left: 8px">{{ row.type }}</span>
          </template>
        </el-table-column>
        <el-table-column label="生效窗口" min-width="260">
          <template #default="{ row }">
            <span class="matrix-window-summary">{{ windowSummary(row.window) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="来源" width="110">
          <template #default="{ row }">
            <el-tag v-if="row.configured" size="small" effect="plain" type="success">单元覆盖</el-tag>
            <el-tag v-else-if="row.window" size="small" effect="plain" type="info">继承系统</el-tag>
            <el-tag v-else size="small" effect="plain" type="warning">未配置</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="100">
          <template #default="{ row }">
            <el-button
              v-if="currentCaps.canEditWindow"
              text
              class="matrix-unit-window-edit"
              @click="openUnitWindow(row)"
            >
              配置
            </el-button>
          </template>
        </el-table-column>
      </el-table>
      <EmptyState
        v-else-if="!unitWindowsError"
        title="还没有部署单元"
        hint="部署单元创建后会出现在这里。"
      />
    </DataSection>

    <el-drawer
      v-model="unitDrawerOpen"
      :title="editingUnitName ? `部署单元窗口 · ${editingUnitName}` : '部署单元窗口'"
      size="720px"
      @closed="closeUnitWindow"
    >
      <WindowPanel
        v-if="editingUnitId"
        scope="UNIT"
        :scope-id="editingUnitId"
        :can-edit="currentCaps.canEditWindow"
        @changed="reloadUnitWindows"
      />
    </el-drawer>

    <!-- 九角色矩阵: seven single roles + the 运维 group (主/备). -->
    <DataSection title="职责矩阵" :subtitle="matrixSubtitle" flush>
      <div class="matrix-intro">
        <p class="weak small">
          九角色驱动操作权限：研发负责人提流水线/测试开发发布，测试管门禁，运维角色做生产发布/回滚，
          其余只读。提交生产前每个角色至少 1 人。主/备运维在系统中统一视为运维，主备是系统内标识。
          保存按角色进行，立即生效。
        </p>
      </div>

      <div v-if="matrixError" class="matrix-error">
        <el-alert type="error" :closable="false" show-icon :title="matrixError" />
        <el-button size="small" @click="retryLoad">重试</el-button>
      </div>

      <div v-else-if="!matrixReady" class="matrix-loading">
        <el-skeleton :rows="6" animated />
      </div>

      <div v-else class="matrix-role-list">
        <div
          v-for="group in GROUPS"
          :key="group.key"
          class="matrix-role-group"
          :class="{ 'matrix-ops-group': Boolean(group.label) }"
        >
          <div v-if="group.label" class="matrix-ops-head">
            <span class="matrix-role-label">{{ group.label }}</span>
            <span class="weak small">主/备为系统内标识，发布权限一致</span>
          </div>

          <div
            v-for="roleDef in group.roles"
            :key="roleDef.role"
            class="matrix-row"
            :class="[`matrix-mode-${modeOf(roleDef.role)}`, `matrix-role-${roleDef.role}`]"
            :data-mode="modeOf(roleDef.role)"
          >
            <div class="matrix-role">
              <div class="matrix-role-head">
                <span v-if="group.label" class="matrix-ops-badge">
                  {{ roleDef.role === 'PRIMARY_OPS' ? '主' : '备' }}
                </span>
                <span class="matrix-role-label">{{ roleDef.label }}</span>
              </div>
              <div class="weak small mono">{{ roleDef.role }}</div>
            </div>

            <div class="matrix-role-main">
              <div class="matrix-members">
                <el-tag
                  v-for="member in membersOf(roleDef.role)"
                  :key="member.userId"
                  class="matrix-member"
                  :closable="modeOf(roleDef.role) === 'full'"
                  disable-transitions
                  @close="removeMember(roleDef.role, member.userId)"
                >
                  {{ member.userName }}
                  <span class="matrix-member-id mono">{{ member.userId }}</span>
                </el-tag>
                <span v-if="!membersOf(roleDef.role).length" class="weak small">未设置</span>
              </div>
              <p
                v-if="modeOf(roleDef.role) === 'read'"
                class="matrix-readonly-reason"
              >
                {{ readonlyReason(roleDef.role) }}
              </p>
              <p
                v-else-if="modeOf(roleDef.role) === 'self'"
                class="weak small matrix-self-note"
              >
                本人持有该角色，只能移交给他人。
              </p>
            </div>

            <div class="matrix-role-actions">
              <template v-if="modeOf(roleDef.role) === 'full'">
                <el-select
                  :model-value="pick[roleDef.role] ?? ''"
                  class="matrix-add"
                  :class="`matrix-add-${roleDef.role}`"
                  size="small"
                  filterable
                  remote
                  clearable
                  placeholder="工号或姓名检索"
                  :remote-method="searchUserOptions"
                  :loading="userLoading"
                  style="width: 200px"
                  @update:model-value="(value: string) => addMember(roleDef.role, value)"
                >
                  <el-option
                    v-for="u in userOptions"
                    :key="u.id"
                    :label="pickLabel(u)"
                    :value="u.id"
                    :disabled="optionDisabled(roleDef.role, u.id)"
                  />
                  <template #empty>
                    <span class="weak small">输入工号前缀或姓名</span>
                  </template>
                </el-select>
                <el-button
                  class="matrix-save"
                  :class="`matrix-save-${roleDef.role}`"
                  type="primary"
                  size="small"
                  :loading="isSaving(roleDef.role)"
                  :disabled="!isDirty(roleDef.role) || matrixLoading"
                  @click="saveFull(roleDef.role)"
                >
                  保存
                </el-button>
              </template>
              <template v-else-if="modeOf(roleDef.role) === 'self'">
                <el-button
                  class="matrix-handover"
                  :class="`matrix-handover-${roleDef.role}`"
                  size="small"
                  :disabled="matrixLoading"
                  @click="openHandover(roleDef.role)"
                >
                  移交
                </el-button>
              </template>
            </div>
          </div>
        </div>
      </div>
    </DataSection>

    <el-dialog v-model="handoverOpen" :title="`移交${handoverRoleLabel}`" width="480px">
      <p class="small" style="margin: 0 0 12px">
        选择接收该角色的人员。保存后你将退出该角色，矩阵变更立即生效并通知该角色的当前成员。
      </p>
      <el-select
        v-model="handoverPick"
        class="matrix-handover-picker"
        filterable
        remote
        clearable
        placeholder="工号或姓名检索"
        :remote-method="searchUserOptions"
        :loading="userLoading"
        style="width: 100%"
      >
        <el-option
          v-for="u in userOptions"
          :key="u.id"
          :label="pickLabel(u)"
          :value="u.id"
          :disabled="optionDisabled(handoverRole, u.id)"
        />
        <template #empty>
          <span class="weak small">输入工号前缀或姓名</span>
        </template>
      </el-select>
      <template #footer>
        <el-button @click="handoverOpen = false">取消</el-button>
        <el-button
          type="primary"
          :loading="handoverSaving"
          :disabled="!handoverPick"
          @click="submitHandover"
        >
          确认移交
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.matrix-panel {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.matrix-config-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
}

.matrix-config-key {
  min-width: 64px;
  font-size: 13px;
  color: var(--text-2);
}

.matrix-intro {
  padding: 12px 18px 6px;
}

.matrix-intro p {
  margin: 0;
  line-height: 1.7;
}

.matrix-error {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 12px 18px;
}

.matrix-error .el-alert {
  flex: 1;
}

.matrix-loading {
  padding: 20px 18px;
}

.matrix-window-summary {
  font-size: 12px;
  color: var(--text-2);
  line-height: 1.6;
  word-break: break-word;
}

.matrix-role-list {
  display: flex;
  flex-direction: column;
}

.matrix-role-group {
  display: flex;
  flex-direction: column;
}

.matrix-ops-group {
  border-top: 1px solid var(--border);
  background: var(--surface);
}

.matrix-ops-head {
  display: flex;
  align-items: baseline;
  gap: 10px;
  padding: 10px 18px 2px;
}

.matrix-row {
  display: grid;
  grid-template-columns: 150px minmax(0, 1fr) auto;
  gap: 8px 16px;
  align-items: start;
  padding: 12px 18px;
  border-bottom: 1px dashed var(--border);
}

.matrix-row:last-child {
  border-bottom: none;
}

.matrix-role {
  min-width: 0;
}

.matrix-role-head {
  display: flex;
  align-items: center;
  gap: 6px;
}

.matrix-ops-badge {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 18px;
  height: 18px;
  border: 1px solid var(--border);
  border-radius: 4px;
  background: var(--surface-3);
  color: var(--text-2);
  font-size: 11px;
  line-height: 1;
}

.matrix-role-main {
  min-width: 0;
}

.matrix-members {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.matrix-member-id {
  margin-left: 4px;
  opacity: 0.7;
  font-size: 11px;
}

.matrix-readonly-reason {
  margin: 6px 0 0;
  font-size: 12px;
  color: var(--text-3);
}

.matrix-self-note {
  margin: 6px 0 0;
}

.matrix-role-actions {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  flex-wrap: wrap;
  gap: 8px;
}

.matrix-panel-compact .matrix-row {
  padding: 9px 14px;
}

.matrix-panel-compact .matrix-ops-head {
  padding: 8px 14px 2px;
}

.matrix-panel-compact .matrix-intro {
  padding: 10px 14px 4px;
}

@media (max-width: 960px) {
  .matrix-row {
    grid-template-columns: 1fr;
  }

  .matrix-role-actions {
    justify-content: flex-start;
  }
}
</style>

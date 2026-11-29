<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage } from 'element-plus'
import {
  getMatrix,
  getMe,
  getSubsystem,
  listSubsystems,
  matrixByUser,
  saveMatrix,
  searchUsers
} from '../api'
import type {
  MatrixRowView,
  MatrixUserRowView,
  SubsystemView,
  UserBriefView
} from '../api/types'
import { ApiError } from '../api/http'
import PageHeader from '../components/PageHeader.vue'
import DataSection from '../components/DataSection.vue'
import EmptyState from '../components/EmptyState.vue'
import { MATRIX_ROLES as ROLES } from '../utils/matrix'

/**
 * 职责矩阵 (slice ③): maintain the nine-role matrix of one subsystem, and look up the systems
 * one person serves on. The matrix is the source of the operation permissions, so editing it
 * needs platform `setting:manage` (design §「职责矩阵」); reading one system needs the caller's
 * data scope and the by-person directory is open to every logged-in caller.
 */

interface MemberDraft {
  userId: string
  userName: string
}

const route = useRoute()
const tab = ref<'system' | 'person'>('system')
const canManage = ref(false)

// ------------------------------------------------------------------ 按系统

const systems = ref<SubsystemView[]>([])
const systemLoading = ref(false)
const selectedSystemId = ref<number | null>(null)
const matrixLoading = ref(false)
const matrixSaving = ref(false)
const matrixError = ref<string | null>(null)
/** True only after a successful GET for the current system; guards save against a blank draft. */
const matrixReady = ref(false)
const draft = ref<Record<string, MemberDraft[]>>(emptyDraft())

/** Discards a late response when the operator has already picked another system. */
let matrixLoadToken = 0

/** Every role rendered even when it has no holder; the API only returns filled rows. */
function emptyDraft(): Record<string, MemberDraft[]> {
  return Object.fromEntries(ROLES.map((r) => [r.role, [] as MemberDraft[]]))
}

const selectedSystem = computed(
  () => systems.value.find((s) => s.id === selectedSystemId.value) ?? null
)

async function loadSystems(keyword = '') {
  systemLoading.value = true
  try {
    const page = await listSubsystems({ keyword: keyword.trim() || undefined, pageSize: 50 })
    systems.value = page.records
  } catch {
    // The picker stays as it is; the page-level error below explains a failed matrix load.
  } finally {
    systemLoading.value = false
  }
}

function applyMatrix(rows: MatrixRowView[]) {
  const next = emptyDraft()
  for (const row of rows) {
    if (next[row.role]) {
      next[row.role].push({ userId: row.userId, userName: row.userName || row.userId })
    }
  }
  draft.value = next
}

async function loadMatrix(subsystemId: number) {
  const token = ++matrixLoadToken
  matrixLoading.value = true
  matrixError.value = null
  matrixReady.value = false
  try {
    const rows = await getMatrix(subsystemId)
    // Drop an out-of-order answer: another system was selected while this request was in flight.
    if (token !== matrixLoadToken || selectedSystemId.value !== subsystemId) return
    applyMatrix(rows)
    matrixReady.value = true
  } catch (e) {
    if (token !== matrixLoadToken || selectedSystemId.value !== subsystemId) return
    matrixError.value = e instanceof ApiError ? e.message : '读取职责矩阵失败'
    draft.value = emptyDraft()
    matrixReady.value = false
  } finally {
    if (token === matrixLoadToken) matrixLoading.value = false
  }
}

async function onSystemChange(value: number | null) {
  selectedSystemId.value = value
  if (value == null) {
    matrixLoadToken++ // invalidate any in-flight load of the deselected system
    matrixLoading.value = false
    draft.value = emptyDraft()
    matrixError.value = null
    matrixReady.value = false
    return
  }
  await loadMatrix(value)
}

async function retryLoad() {
  if (selectedSystemId.value != null) {
    await loadMatrix(selectedSystemId.value)
  }
}

async function searchSystems(keyword: string) {
  await loadSystems(keyword)
}

function removeMember(role: string, userId: string) {
  draft.value[role] = (draft.value[role] ?? []).filter((m) => m.userId !== userId)
}

// ------------------------------------------------------ member type-ahead

/**
 * One shared option list: Element Plus renders only one dropdown at a time, so the last search
 * feeds whichever role row the operator is typing in. The cache keeps the display name of a
 * picked user until the server answers the saved matrix.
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

function addMember(role: string, userId: string) {
  if (!userId) return
  const members = draft.value[role] ?? []
  if (members.some((m) => m.userId === userId)) {
    ElMessage.warning('该成员已在此角色下')
  } else {
    const user = userCache.get(userId)
    draft.value[role] = [...members, { userId, userName: user?.name || userId }]
  }
  pick.value[role] = ''
}

function pickLabel(user: UserBriefView): string {
  return user.name ? `${user.id} ${user.name}` : user.id
}

function memberIds(role: string): string[] {
  return (draft.value[role] ?? []).map((m) => m.userId)
}

async function save() {
  const subsystemId = selectedSystemId.value
  if (subsystemId == null) {
    ElMessage.warning('请先选择系统')
    return
  }
  // Never save a blank placeholder draft: the button is hidden unless a GET succeeded, but keep the
  // guard here so a programmatic call cannot wipe the matrix.
  if (!matrixReady.value || matrixLoading.value) return
  matrixSaving.value = true
  try {
    const rows = ROLES.flatMap((r) =>
      (draft.value[r.role] ?? []).map((m) => ({ role: r.role, userId: m.userId }))
    )
    await saveMatrix(subsystemId, rows)
    ElMessage.success('职责矩阵已保存')
    // Reload from the server so the page shows exactly what was persisted (and the member names
    // the backend resolves), not the local draft.
    await loadMatrix(subsystemId)
  } catch (e) {
    // 40002「主运维至多配置 1 人」/ 40000 未知角色或用户 arrive as the backend's Chinese message.
    ElMessage.error(e instanceof ApiError ? e.message : '保存职责矩阵失败')
  } finally {
    matrixSaving.value = false
  }
}

// ------------------------------------------------------------------- 按人

const personKeyword = ref('')
const personRole = ref('')
const personRows = ref<MatrixUserRowView[]>([])
const personLoading = ref(false)
const personError = ref<string | null>(null)
const personQueried = ref(false)

/** One person may hold several roles in the same system; subsystem + role is the unique row key. */
function personRowKey(row: MatrixUserRowView): string {
  return `${row.subsystemId}-${row.role}`
}

async function queryByPerson() {
  const keyword = personKeyword.value.trim()
  personQueried.value = true
  personError.value = null
  if (!keyword) {
    personRows.value = []
    return
  }
  personLoading.value = true
  try {
    personRows.value = await matrixByUser(keyword, personRole.value || undefined)
  } catch (e) {
    personError.value = e instanceof ApiError ? e.message : '按人查询失败'
    personRows.value = []
  } finally {
    personLoading.value = false
  }
}

// --------------------------------------------------------------------- init

async function init() {
  try {
    const me = await getMe()
    canManage.value = me.perms.includes('setting:manage')
  } catch {
    canManage.value = false
  }

  await loadSystems()

  const queryId = Number(route.query.subsystemId)
  if (Number.isFinite(queryId) && queryId > 0) {
    selectedSystemId.value = queryId
    if (!systems.value.some((s) => s.id === queryId)) {
      try {
        const exact = await getSubsystem(queryId)
        systems.value = [exact, ...systems.value]
      } catch {
        // Unknown id: leave the select empty and let the matrix load answer the real error.
      }
    }
    await loadMatrix(queryId)
  }
}

onMounted(init)
</script>

<template>
  <div class="matrix-page">
    <PageHeader
      title="职责矩阵"
      description="研发负责人：提流水线/测试开发发布；测试：门禁；运维角色：生产发布/回滚；其余只读。"
    />

    <el-tabs v-model="tab" class="matrix-tabs">
      <el-tab-pane label="按系统" name="system">
        <DataSection
          title="系统职责矩阵"
          subtitle="九个角色；主运维每系统至多 1 人；提交生产前每个角色至少 1 人"
        >
          <div class="matrix-picker">
            <el-select
              v-model="selectedSystemId"
              class="matrix-system-select"
              filterable
              remote
              clearable
              placeholder="输入系统名称检索"
              :remote-method="searchSystems"
              :loading="systemLoading"
              style="width: 340px"
              @change="onSystemChange"
            >
              <el-option v-for="s in systems" :key="s.id" :label="s.name" :value="s.id" />
            </el-select>
            <span v-if="selectedSystem" class="weak small">
              系统 #{{ selectedSystem.id }} · {{ selectedSystem.name }}
            </span>
            <span v-else class="weak small">选择系统后查看并维护其九角色成员。</span>
          </div>

          <div v-if="matrixError" class="matrix-error">
            <el-alert
              type="error"
              :closable="false"
              show-icon
              :title="matrixError"
            />
            <el-button class="matrix-retry" @click="retryLoad">重试</el-button>
          </div>

          <div v-if="matrixLoading" style="padding: 24px"><el-skeleton :rows="6" animated /></div>
          <template v-else-if="matrixReady">
            <el-table :data="ROLES" row-key="role" class="matrix-table" style="width: 100%">
              <el-table-column label="角色" width="170">
                <template #default="{ row }">
                  <span class="matrix-role-label">{{ row.label }}</span>
                  <div class="weak small mono">{{ row.role }}</div>
                </template>
              </el-table-column>

              <el-table-column label="成员" min-width="320">
                <template #default="{ row }">
                  <div class="matrix-members">
                    <el-tag
                      v-for="m in draft[row.role]"
                      :key="m.userId"
                      class="matrix-member"
                      :closable="canManage"
                      disable-transitions
                      @close="removeMember(row.role, m.userId)"
                    >
                      {{ m.userName }}
                      <span class="matrix-member-id mono">{{ m.userId }}</span>
                    </el-tag>
                    <span v-if="!(draft[row.role] ?? []).length" class="weak small">未设置</span>
                  </div>
                </template>
              </el-table-column>

              <el-table-column v-if="canManage" label="添加成员" width="260">
                <template #default="{ row }">
                  <el-select
                    :model-value="pick[row.role] ?? ''"
                    :class="`matrix-add matrix-add-${row.role}`"
                    filterable
                    remote
                    clearable
                    placeholder="工号或姓名检索"
                    :remote-method="searchUserOptions"
                    :loading="userLoading"
                    style="width: 220px"
                    @update:model-value="(value: string) => addMember(row.role, value)"
                  >
                    <el-option
                      v-for="u in userOptions"
                      :key="u.id"
                      :label="pickLabel(u)"
                      :value="u.id"
                      :disabled="memberIds(row.role).includes(u.id)"
                    />
                    <template #empty>
                      <span class="weak small">输入工号前缀或姓名</span>
                    </template>
                  </el-select>
                </template>
              </el-table-column>
            </el-table>

            <div v-if="canManage" class="matrix-actions">
              <el-button
                type="primary"
                :loading="matrixSaving"
                :disabled="!matrixReady || matrixLoading"
                @click="save"
              >
                保存矩阵
              </el-button>
              <span class="weak small">保存是整体替换：删除的成员会从该系统的矩阵中移除。</span>
            </div>
            <p v-else class="weak small matrix-readonly">
              只读：维护职责矩阵需要 <code class="mono">setting:manage</code> 权限。
            </p>
          </template>
          <EmptyState
            v-else-if="selectedSystemId == null"
            class="matrix-no-system"
            title="请选择系统"
            hint="选择系统后查看并维护其九角色成员。"
          />
        </DataSection>
      </el-tab-pane>

      <el-tab-pane label="按人" name="person">
        <DataSection title="按人查询" subtitle="工号前缀或姓名模糊匹配，可选角色过滤">
          <div class="matrix-picker">
            <el-input
              v-model="personKeyword"
              class="matrix-person-keyword"
              placeholder="输入工号或姓名"
              clearable
              style="width: 260px"
              @keyup.enter="queryByPerson"
            />
            <el-select
              v-model="personRole"
              class="matrix-person-role"
              clearable
              placeholder="全部角色"
              style="width: 180px"
            >
              <el-option
                v-for="r in ROLES"
                :key="r.role"
                :label="`${r.label}（${r.role}）`"
                :value="r.role"
              />
            </el-select>
            <el-button type="primary" class="matrix-person-query" :loading="personLoading" @click="queryByPerson">
              查询
            </el-button>
          </div>

          <el-alert
            v-if="personError"
            type="error"
            :closable="false"
            show-icon
            :title="personError"
            style="margin: 12px 0"
          />

          <el-table
            v-if="personRows.length"
            :data="personRows"
            :row-key="personRowKey"
            class="matrix-person-table"
            style="width: 100%; margin-top: 12px"
          >
            <el-table-column label="系统" min-width="200">
              <template #default="{ row }">
                <router-link :to="`/subsystems/${row.subsystemId}`" class="strong">
                  {{ row.subsystemName || `系统 #${row.subsystemId}` }}
                </router-link>
                <div class="weak small mono">#{{ row.subsystemId }}</div>
              </template>
            </el-table-column>
            <el-table-column label="角色" width="180">
              <template #default="{ row }">
                <span>{{ row.roleLabel }}</span>
                <div class="weak small mono">{{ row.role }}</div>
              </template>
            </el-table-column>
            <el-table-column label="工号" width="160">
              <template #default="{ row }"><span class="mono">{{ row.userId }}</span></template>
            </el-table-column>
            <el-table-column prop="userName" label="姓名" width="160" />
          </el-table>
          <EmptyState
            v-else-if="personQueried && !personLoading"
            title="没有命中"
            hint="换一个工号或姓名再试；矩阵为空时也不会返回结果。"
          />
        </DataSection>
      </el-tab-pane>
    </el-tabs>
  </div>
</template>

<style scoped>
.matrix-picker {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
}

.matrix-members {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.matrix-member-id {
  margin-left: 4px;
  opacity: 0.7;
  font-size: 11px;
}

.matrix-actions {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-top: 14px;
}

.matrix-error {
  display: flex;
  align-items: center;
  gap: 12px;
  margin: 12px 0;
}

.matrix-error .el-alert {
  flex: 1;
}

.matrix-no-system {
  margin-top: 12px;
}

.matrix-readonly {
  margin: 14px 0 0;
}
</style>

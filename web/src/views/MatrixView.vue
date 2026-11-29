<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute } from 'vue-router'
import {
  getCapabilities,
  getSubsystem,
  listSubsystems,
  matrixByUser
} from '../api'
import type {
  CapabilitiesView,
  MatrixUserRowView,
  SubsystemView
} from '../api/types'
import { ApiError } from '../api/http'
import PageHeader from '../components/PageHeader.vue'
import DataSection from '../components/DataSection.vue'
import EmptyState from '../components/EmptyState.vue'
import MatrixPanel from '../components/MatrixPanel.vue'
import { MATRIX_ROLES as ROLES } from '../utils/matrix'

/**
 * 职责矩阵: maintain a subsystem's nine-role matrix through the shared `MatrixPanel` (the panel
 * itself enforces the caller's full/self/read authority and saves one role at a time), and look up
 * the systems one person serves on. The 按人 tab is unchanged.
 */
const route = useRoute()
const tab = ref<'system' | 'person'>('system')

// ------------------------------------------------------------------ 按系统

const systems = ref<SubsystemView[]>([])
const systemLoading = ref(false)
const selectedSystemId = ref<number | null>(null)

const caps = ref<CapabilitiesView | null>(null)
const capsLoading = ref(false)
const capsError = ref<string | null>(null)

/** Discards a late capabilities answer when the operator has already picked another system. */
let capsToken = 0

const selectedSystem = computed(
  () => systems.value.find((s) => s.id === selectedSystemId.value) ?? null
)

async function loadSystems(keyword = '') {
  systemLoading.value = true
  try {
    const page = await listSubsystems({ keyword: keyword.trim() || undefined, pageSize: 50 })
    systems.value = page.records
  } catch {
    // The picker stays as it is; the capabilities error below explains a failed load.
  } finally {
    systemLoading.value = false
  }
}

async function loadCaps(systemId: number) {
  const token = ++capsToken
  capsLoading.value = true
  capsError.value = null
  caps.value = null
  try {
    const result = await getCapabilities(systemId)
    if (token !== capsToken || selectedSystemId.value !== systemId) return
    caps.value = result
  } catch (e) {
    if (token !== capsToken || selectedSystemId.value !== systemId) return
    capsError.value = e instanceof ApiError ? e.message : '读取系统权限失败'
  } finally {
    if (token === capsToken) capsLoading.value = false
  }
}

/** A matrix save refreshes the caller's modes (a handover can remove their own role). */
async function onPanelChanged() {
  const systemId = selectedSystemId.value
  if (systemId == null) return
  const token = ++capsToken
  try {
    const result = await getCapabilities(systemId)
    if (token !== capsToken || selectedSystemId.value !== systemId) return
    caps.value = result
  } catch {
    // Keep the panel's own refreshed capabilities; no page-level error is needed.
  }
}

async function onSystemChange(value: number | null) {
  selectedSystemId.value = value
  if (value == null) {
    capsToken++ // invalidate any in-flight load of the deselected system
    capsLoading.value = false
    capsError.value = null
    caps.value = null
    return
  }
  await loadCaps(value)
}

async function retryCaps() {
  if (selectedSystemId.value != null) {
    await loadCaps(selectedSystemId.value)
  }
}

async function searchSystems(keyword: string) {
  await loadSystems(keyword)
}

// ------------------------------------------------------------------- 按人

const personKeyword = ref('')
const personRole = ref('')
const personRows = ref<MatrixUserRowView[]>([])
const personLoading = ref(false)
const personError = ref<string | null>(null)
const personQueried = ref(false)

/** Several people may hold the same role in one system; subsystem + role + user is the unique row key. */
function personRowKey(row: MatrixUserRowView): string {
  return `${row.subsystemId}-${row.role}-${row.userId}`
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
  await loadSystems()

  const queryId = Number(route.query.subsystemId)
  if (Number.isFinite(queryId) && queryId > 0) {
    selectedSystemId.value = queryId
    if (!systems.value.some((s) => s.id === queryId)) {
      try {
        const exact = await getSubsystem(queryId)
        systems.value = [exact, ...systems.value]
      } catch {
        // Unknown id: leave the select empty and let the capabilities load answer the real error.
      }
    }
    await loadCaps(queryId)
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
          subtitle="九个角色；主运维/备运维合并为「运维」；保存按角色立即生效"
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
          </div>

          <p class="weak small matrix-hint">
            选择系统后按你的权限维护：可编辑的角色可增删成员并逐角色保存；本人持有的角色只能移交；
            其余角色只读，并标出可以维护它的上级角色。
          </p>

          <div v-if="capsError" class="matrix-caps-error">
            <el-alert type="error" :closable="false" show-icon :title="capsError" />
            <el-button size="small" @click="retryCaps">重试</el-button>
          </div>

          <div v-if="capsLoading" class="matrix-caps-loading">
            <el-skeleton :rows="4" animated />
          </div>
          <EmptyState
            v-else-if="selectedSystemId == null"
            class="matrix-no-system"
            title="请选择系统"
            hint="选择系统后按权限查看并维护其九角色成员。"
          />
        </DataSection>

        <div v-if="selectedSystemId != null && caps && !capsLoading" class="matrix-panel-holder">
          <MatrixPanel
            :subsystem-id="selectedSystemId"
            :caps="caps"
            @changed="onPanelChanged"
          />
        </div>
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

.matrix-hint {
  margin: 12px 0 0;
  line-height: 1.7;
}

.matrix-caps-error {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-top: 12px;
}

.matrix-caps-error .el-alert {
  flex: 1;
}

.matrix-caps-loading {
  padding: 20px 0;
}

.matrix-no-system {
  margin-top: 12px;
}

.matrix-panel-holder {
  margin-top: 16px;
}
</style>

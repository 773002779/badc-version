<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { createFreeze, getMe, listFreezes, listSubsystems, releaseFreeze } from '../api'
import type { FreezeView, SubsystemView } from '../api/types'
import { ApiError } from '../api/http'
import PageHeader from '../components/PageHeader.vue'
import DataSection from '../components/DataSection.vue'
import EmptyState from '../components/EmptyState.vue'
import { formatDateTime } from '../utils/format'

const tab = ref<'freezes'>('freezes')
const me = ref<{ perms: string[]; roles: string[]; userId: string } | null>(null)
// The freeze dialog's 「指定系统」 picker (the window tab no longer uses this list).
const subsystems = ref<SubsystemView[]>([])
const error = ref<string | null>(null)

const canFreeze = computed(() => has('control:freeze'))
const canUnfreeze = computed(() => has('control:unfreeze'))

function has(perm: string) {
  return !!me.value?.perms.includes(perm)
}

// ------------------------------------------------------------------ freezes
const freezes = ref<FreezeView[]>([])
const freezeLoading = ref(false)
const freezeDialog = ref(false)
const savingFreeze = ref(false)

/**
 * The page lists every ACTIVE freeze, not only the ones in force: a scheduled freeze is recorded
 * immediately (`FreezeService.create`), and the 运维部门经理 (OPS_LEAD) who mis-set its start time
 * must still be able to lift it (independent review M3). The history rows are shown last, capped, so
 * the list stays readable.
 */
const inForceFreezes = computed(() => freezes.value.filter((f) => f.status === 'ACTIVE' && f.active))
const scheduledFreezes = computed(
  () => freezes.value.filter((f) => f.status === 'ACTIVE' && !f.active)
)
const historyFreezes = computed(() => freezes.value.filter((f) => f.status !== 'ACTIVE'))
const recentHistory = computed(() => historyFreezes.value.slice(0, 10))

const freezeForm = reactive({
  scope: 'GLOBAL',
  subsystemId: null as number | null,
  reason: '',
  impact: '',
  startAt: null as Date | null,
  endAt: null as Date | null
})

async function loadFreezes() {
  freezeLoading.value = true
  try {
    // active=false is the history/newest-first list; it includes the ACTIVE rows, so one call
    // feeds all three sections below.
    freezes.value = await listFreezes({ active: false })
    error.value = null
  } catch (e) {
    error.value = e instanceof ApiError ? e.message : '读取封板失败'
  } finally {
    freezeLoading.value = false
  }
}

function openFreeze() {
  freezeForm.scope = 'GLOBAL'
  freezeForm.subsystemId = null
  freezeForm.reason = ''
  freezeForm.impact = ''
  freezeForm.startAt = new Date()
  freezeForm.endAt = null
  freezeDialog.value = true
}

async function submitFreeze() {
  if (!freezeForm.reason.trim()) {
    ElMessage.warning('事由必填')
    return
  }
  if (!freezeForm.endAt) {
    ElMessage.warning('请选择结束时间')
    return
  }
  if (freezeForm.scope === 'SUBSYSTEM' && !freezeForm.subsystemId) {
    ElMessage.warning('请选择系统')
    return
  }
  savingFreeze.value = true
  try {
    await createFreeze({
      scope: freezeForm.scope,
      subsystemId: freezeForm.scope === 'SUBSYSTEM' ? freezeForm.subsystemId : null,
      reason: freezeForm.reason.trim(),
      impact: freezeForm.impact.trim() || undefined,
      startAt: freezeForm.startAt ? freezeForm.startAt.toISOString() : null,
      endAt: freezeForm.endAt.toISOString()
    })
    freezeDialog.value = false
    ElMessage.success('封板已生效')
    await loadFreezes()
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '封板失败')
  } finally {
    savingFreeze.value = false
  }
}

async function doUnfreeze(freeze: FreezeView) {
  let reason: string
  try {
    const result = await ElMessageBox.prompt(
      `解除封板「${freeze.reason}」。解除后受影响发布单会重算审批链（已完成的会签保留）。`,
      '解除封板',
      {
        confirmButtonText: '解除',
        cancelButtonText: '取消',
        inputType: 'textarea',
        inputValidator: (v: string) => (v && v.trim() ? true : '必须填写解除原因')
      }
    )
    reason = (result.value ?? '').trim()
  } catch {
    return
  }
  try {
    await releaseFreeze(freeze.id, reason)
    ElMessage.success('封板已解除')
    await loadFreezes()
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '解除失败')
  }
}

// ------------------------------------------------------------------ window
// The release window moved to the subsystem and unit detail pages (slice ①), each editing its
// own scope through WindowPanel. This page keeps only 封板.

onMounted(async () => {
  try {
    const [myself, page] = await Promise.all([
      getMe().catch(() => null),
      listSubsystems({ pageNo: 1, pageSize: 100 }).catch(() => null)
    ])
    me.value = myself
    subsystems.value = page?.records ?? []
  } catch {
    subsystems.value = []
  }
  await loadFreezes()
})
</script>

<template>
  <div>
    <PageHeader title="生产管控" description="封板及其对生产准入的影响；发版窗口已移到系统详情与单元详情维护。" />

    <el-alert v-if="error" type="error" :closable="false" show-icon :title="error" style="margin-bottom: 16px" />

    <el-tabs v-model="tab">
      <el-tab-pane label="封板" name="freezes">
        <DataSection title="生效中的封板" :subtitle="`${inForceFreezes.length} 条`">
          <template #actions>
            <el-button :loading="freezeLoading" @click="loadFreezes">刷新</el-button>
            <el-button v-if="canFreeze" type="primary" @click="openFreeze">发起封板</el-button>
            <span v-else class="weak small">需要权限 control:freeze</span>
          </template>

          <div v-if="inForceFreezes.length" class="freeze-list">
            <div v-for="f in inForceFreezes" :key="f.id" class="freeze-row">
              <div class="freeze-main">
                <div class="row" style="gap: 8px">
                  <span class="chip chip-danger">封板中</span>
                  <span class="strong">{{ f.reason }}</span>
                </div>
                <div class="weak small freeze-meta">
                  范围 {{ f.scope === 'GLOBAL' ? '全局' : `系统 #${f.subsystemId}` }}
                  · {{ formatDateTime(f.startAt) }} → {{ formatDateTime(f.endAt) }}
                  · 发起人 {{ f.initiator }}
                </div>
                <div v-if="f.impact" class="weak small">影响：{{ f.impact }}</div>
              </div>
              <el-button v-if="canUnfreeze" :title="'解除封板'" @click="doUnfreeze(f)">解除</el-button>
              <span v-else class="weak small">需要 control:unfreeze</span>
            </div>
          </div>
          <EmptyState v-else-if="!freezeLoading" title="当前没有生效中的封板" hint="封板期内的生产发布需要运维部门经理 + 部门经理双签，构建与测试部署不受影响。" />
          <div v-else style="padding: 24px"><el-skeleton :rows="3" animated /></div>
        </DataSection>

        <DataSection
          v-if="scheduledFreezes.length"
          title="待生效的封板"
          :subtitle="`${scheduledFreezes.length} 条 · 已登记，到达开始时间后生效`"
        >
          <div class="freeze-list">
            <div v-for="f in scheduledFreezes" :key="f.id" class="freeze-row">
              <div class="freeze-main">
                <div class="row" style="gap: 8px">
                  <span class="chip chip-neutral">待生效</span>
                  <span class="strong">{{ f.reason }}</span>
                </div>
                <div class="weak small freeze-meta">
                  范围 {{ f.scope === 'GLOBAL' ? '全局' : `系统 #${f.subsystemId}` }}
                  · {{ formatDateTime(f.startAt) }} → {{ formatDateTime(f.endAt) }}
                  · 发起人 {{ f.initiator }}
                </div>
                <div v-if="f.impact" class="weak small">影响：{{ f.impact }}</div>
              </div>
              <el-button v-if="canUnfreeze" :title="'解除这条尚未生效的封板'" @click="doUnfreeze(f)">
                解除
              </el-button>
              <span v-else class="weak small">需要 control:unfreeze</span>
            </div>
          </div>
        </DataSection>

        <DataSection
          v-if="recentHistory.length"
          title="历史封板"
          :subtitle="`最近 ${recentHistory.length} 条 / 共 ${historyFreezes.length} 条`"
        >
          <div class="freeze-list">
            <div v-for="f in recentHistory" :key="f.id" class="freeze-row">
              <div class="freeze-main">
                <div class="row" style="gap: 8px">
                  <span class="chip chip-neutral">{{ f.statusLabel }}</span>
                  <span class="strong">{{ f.reason }}</span>
                </div>
                <div class="weak small freeze-meta">
                  范围 {{ f.scope === 'GLOBAL' ? '全局' : `系统 #${f.subsystemId}` }}
                  · {{ formatDateTime(f.startAt) }} → {{ formatDateTime(f.endAt) }}
                  · 发起人 {{ f.initiator }}
                  <template v-if="f.releasedBy"> · {{ f.releasedBy }} 于 {{ formatDateTime(f.releasedAt) }} 解除</template>
                </div>
              </div>
            </div>
          </div>
        </DataSection>
      </el-tab-pane>
    </el-tabs>

    <el-dialog v-model="freezeDialog" title="发起封板" width="560px">
      <p class="weak small" style="margin-top: 0">
        封板生效后，范围内所有生产发布转入双签（拦而不拒）；构建、测试环境与日常发布不受影响。
      </p>
      <el-form label-position="top">
        <el-form-item label="范围">
          <el-radio-group v-model="freezeForm.scope">
            <el-radio-button label="GLOBAL">全局</el-radio-button>
            <el-radio-button label="SUBSYSTEM">指定系统</el-radio-button>
          </el-radio-group>
        </el-form-item>
        <el-form-item v-if="freezeForm.scope === 'SUBSYSTEM'" label="系统">
          <el-select v-model="freezeForm.subsystemId" placeholder="选择系统" style="width: 100%">
            <el-option v-for="s in subsystems" :key="s.id" :label="s.name" :value="s.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="事由" required>
          <el-input v-model="freezeForm.reason" maxlength="512" placeholder="例如 双十一大促封板" />
        </el-form-item>
        <el-form-item label="影响说明">
          <el-input v-model="freezeForm.impact" type="textarea" :rows="2" maxlength="1024" />
        </el-form-item>
        <div class="grid grid-2">
          <el-form-item label="开始时间">
            <el-date-picker v-model="freezeForm.startAt" type="datetime" format="YYYY-MM-DD HH:mm" style="width: 100%" />
          </el-form-item>
          <el-form-item label="结束时间" required>
            <el-date-picker v-model="freezeForm.endAt" type="datetime" format="YYYY-MM-DD HH:mm" style="width: 100%" />
          </el-form-item>
        </div>
      </el-form>
      <template #footer>
        <el-button @click="freezeDialog = false">取消</el-button>
        <el-button type="primary" :loading="savingFreeze" @click="submitFreeze">生效</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.freeze-list {
  display: flex;
  flex-direction: column;
}
.freeze-row {
  display: flex;
  align-items: center;
  gap: 16px;
  padding: 12px 0;
  border-bottom: 1px dashed var(--border);
}
.freeze-row:last-child {
  border-bottom: none;
}
.freeze-main {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.freeze-meta {
  padding-top: 2px;
}
.chip {
  display: inline-flex;
  align-items: center;
  height: 22px;
  padding: 0 8px;
  border-radius: 999px;
  border: 1px solid var(--border);
  font-size: 12px;
  color: var(--text-2);
  background: var(--surface-3);
}
.chip-danger {
  color: var(--danger);
  border-color: color-mix(in srgb, var(--danger) 35%, var(--border));
  background: var(--danger-weak);
}
</style>
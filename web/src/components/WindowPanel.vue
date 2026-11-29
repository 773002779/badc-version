<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  checkWindow,
  deleteUnitWindow,
  getMe,
  getUnitWindow,
  getWindow,
  saveUnitWindow,
  saveWindow
} from '../api'
import type { WindowCheckView, WindowView } from '../api/types'
import { ApiError } from '../api/http'
import DataSection from './DataSection.vue'
import KeyValue from './KeyValue.vue'

/**
 * One 「发版窗口」 block, shared by the subsystem and the unit detail pages.
 *
 * Scope SUBSYSTEM edits the system's own window (`GET/PUT /api/v1/windows`). Scope UNIT edits the
 * unit's override through `/api/v1/windows/unit/{id}` and additionally shows the effective window:
 * when the unit has no override the system's window applies (`inherited:true`) and the editor
 * starts empty — seeding it with the inherited rules would silently turn the fallback into an
 * override on the first save.
 *
 * Reading and the试算 are open to every logged-in user; the save and the row editors only appear
 * with `window:manage` (`/me` perms).
 *
 * <p>A save is only possible after a successful read: a failed load clears the draft and disables
 * the button, so a stale/empty editor can never overwrite the stored window. Saving an empty
 * inherited UNIT draft first asks for confirmation, because it creates the unit's own window (and
 * then "no rules" means "always outside"). A unit with an override offers 「恢复继承」, which
 * deletes the override through {@code DELETE /api/v1/windows/unit/{id}}.
 *
 * <p>`canEdit` lets a caller that already knows the permission (the workspace passes its
 * `CapabilitiesView.canEditWindow`) override the `/me` probe. Leaving it undefined keeps the old
 * behaviour for the unit page, which has no capabilities response.
 */
// `default: undefined` is required: without it Vue's Boolean casting turns an absent prop into
// `false`, which would disable the `/me` probe for callers that do not pass `can-edit` at all.
const props = withDefaults(
  defineProps<{
    scope: 'SUBSYSTEM' | 'UNIT'
    scopeId: number
    /** `undefined` = probe `/me`; a boolean is the caller's already-known `window:manage` answer. */
    canEdit?: boolean
  }>(),
  { canEdit: undefined }
)

const emit = defineEmits<{ changed: [] }>()

const DAYS = [
  { value: 1, label: '周一' },
  { value: 2, label: '周二' },
  { value: 3, label: '周三' },
  { value: 4, label: '周四' },
  { value: 5, label: '周五' },
  { value: 6, label: '周六' },
  { value: 7, label: '周日' }
]

const loading = ref(true)
const saving = ref(false)
const canManage = ref(false)
const error = ref<string | null>(null)
const view = ref<WindowView | null>(null)
const warnings = ref<string[]>([])

const draft = reactive({
  enabled: true,
  timezone: 'Asia/Shanghai',
  rules: [] as Array<{ dayOfWeek: number; start: string; end: string }>,
  exceptions: [] as Array<{
    date: string
    mode: string
    start?: string | null
    end?: string | null
  }>
})

const checkAt = ref<Date | null>(new Date())
const checkResult = ref<WindowCheckView | null>(null)
const checkError = ref<string | null>(null)

/** True when this entity has its own window (UNIT: override, not the inherited system one). */
function owns(window: WindowView | null): boolean {
  if (!window || !window.configured) return false
  return props.scope === 'SUBSYSTEM' || (window.scope === 'UNIT' && !window.inherited)
}

const ownWindow = computed(() => owns(view.value))

const subtitle = computed(() => {
  if (loading.value) return '读取中…'
  const current = view.value
  if (!ownWindow.value) {
    if (props.scope === 'UNIT') {
      return current?.configured
        ? '未设置 · 沿用所属系统窗口'
        : '未配置（所属系统也未配置窗口，发布需审批）'
    }
    return '未配置'
  }
  return current?.enabled ? '已配置' : '已配置 · 限制已关闭'
})

const effectiveSummary = computed(() => {
  const current = view.value
  if (!current || !current.configured) {
    return '未配置：任何时间都在窗口外，提交需要审批'
  }
  const prefix = current.inherited
    ? `沿用所属系统窗口（系统 #${current.scopeId}）：`
    : `本${props.scope === 'UNIT' ? '单元' : '系统'}窗口：`
  if (!current.enabled) {
    return `${prefix}限制已关闭 · 恒在窗口内`
  }
  const rules = current.rules.length
    ? current.rules.map((rule) => ruleText(rule)).join('、')
    : '没有星期规则（任何时间都在窗口外）'
  const exceptions = current.exceptions.length
    ? `；${current.exceptions.length} 条例外`
    : ''
  return `${prefix}${rules}${exceptions}`
})

const enabledHint = computed(() =>
  draft.enabled
    ? '只有计划时间落在窗口内才免审批'
    : '已关闭限制：提交即免审批（谨慎）'
)

function dayLabel(day: number): string {
  return DAYS.find((d) => d.value === day)?.label ?? `星期 ${day}`
}

function ruleText(rule: { dayOfWeek: number; start: string; end: string }): string {
  return `${dayLabel(rule.dayOfWeek)} ${rule.start.slice(0, 5)}–${rule.end.slice(0, 5)}`
}

function spanText(span?: { start: string; end: string } | null): string {
  return span ? `${span.start.replace('T', ' ')} → ${span.end.replace('T', ' ')}` : '—'
}

function sourceText(result: WindowCheckView): string {
  if (!result.configured) return '未配置窗口'
  if (!result.enabled) return '窗口限制已关闭'
  if (result.scope === 'UNIT') return '本单元覆盖'
  return result.inherited ? '沿用所属系统窗口' : '系统窗口'
}

function fillDraft(window: WindowView | null) {
  const source = owns(window) ? window : null
  draft.enabled = source ? source.enabled : true
  draft.timezone = source?.timezone ?? 'Asia/Shanghai'
  draft.rules = (source?.rules ?? []).map((rule) => ({
    dayOfWeek: rule.dayOfWeek,
    start: rule.start.slice(0, 5),
    end: rule.end.slice(0, 5)
  }))
  draft.exceptions = (source?.exceptions ?? []).map((exception) => ({
    date: exception.date,
    mode: exception.mode,
    start: exception.start ? exception.start.slice(0, 5) : null,
    end: exception.end ? exception.end.slice(0, 5) : null
  }))
}

async function load() {
  loading.value = true
  error.value = null
  warnings.value = []
  try {
    const current =
      props.scope === 'UNIT' ? await getUnitWindow(props.scopeId) : await getWindow(props.scopeId)
    view.value = current
    fillDraft(current)
    await runCheck()
  } catch (e) {
    // Drop the previous window and its draft so the block cannot save stale rules after a failed read.
    view.value = null
    checkResult.value = null
    fillDraft(null)
    error.value = e instanceof ApiError ? e.message : '读取发版窗口失败'
  } finally {
    loading.value = false
  }
}

async function runCheck() {
  checkError.value = null
  try {
    checkResult.value = await checkWindow({
      ...(props.scope === 'UNIT' ? { unitId: props.scopeId } : { subsystemId: props.scopeId }),
      at: checkAt.value ? checkAt.value.toISOString() : null
    })
  } catch (e) {
    checkResult.value = null
    checkError.value = e instanceof ApiError ? e.message : '窗口试算失败'
  }
}

function addRule() {
  draft.rules.push({ dayOfWeek: 1, start: '22:00', end: '23:00' })
}

function addException() {
  const today = new Date().toISOString().slice(0, 10)
  draft.exceptions.push({ date: today, mode: 'CLOSED', start: null, end: null })
}

function timePayload(value?: string | null): string | null {
  if (!value) return null
  return value.length === 5 ? `${value}:00` : value
}

function rulesPayload() {
  return draft.rules.map((rule) => ({
    dayOfWeek: rule.dayOfWeek,
    start: timePayload(rule.start) ?? '00:00:00',
    end: timePayload(rule.end) ?? '00:00:00'
  }))
}

function exceptionsPayload() {
  return draft.exceptions.map((exception) => ({
    date: exception.date,
    mode: exception.mode,
    start: exception.mode === 'OPEN' ? timePayload(exception.start) : null,
    end: exception.mode === 'OPEN' ? timePayload(exception.end) : null
  }))
}

async function save() {
  if (!canManage.value) {
    ElMessage.warning('需要 window:manage 权限')
    return
  }
  if (!view.value) {
    ElMessage.warning('窗口尚未成功加载，不能保存')
    return
  }
  if (draft.rules.some((rule) => !rule.start || !rule.end)) {
    ElMessage.warning('每条规则都需要起止时间')
    return
  }
  if (draft.exceptions.some((exception) =>
    exception.mode === 'OPEN' && Boolean(exception.start) !== Boolean(exception.end))) {
    ElMessage.warning('临时开放的例外需要同时填写起止时间（或都不填表示全天）')
    return
  }
  // A UNIT still inheriting the system window has an empty editor on purpose (the inherited rules
  // are not copied in). Saving it creates the unit's own window, which then no longer follows the
  // system — say so before the click that makes the fallback an override.
  if (props.scope === 'UNIT' && !ownWindow.value &&
    draft.rules.length === 0 && draft.exceptions.length === 0) {
    try {
      await ElMessageBox.confirm(
        '保存将创建该单元自己的窗口并覆盖系统窗口；没有规则时任何时间都在窗口外。确定保存？',
        '覆盖系统窗口',
        { type: 'warning', confirmButtonText: '保存', cancelButtonText: '取消' }
      )
    } catch {
      return
    }
  }
  saving.value = true
  try {
    const body = {
      enabled: draft.enabled,
      timezone: draft.timezone || 'Asia/Shanghai',
      rules: rulesPayload(),
      exceptions: exceptionsPayload()
    }
    const saved =
      props.scope === 'UNIT'
        ? await saveUnitWindow(props.scopeId, body)
        : await saveWindow({ scope: 'SUBSYSTEM', scopeId: props.scopeId, ...body })
    view.value = saved
    fillDraft(saved)
    warnings.value = saved.warnings ?? []
    ElMessage.success(
      warnings.value.length ? `已保存，${warnings.value.length} 条提醒` : '发版窗口已保存'
    )
    emit('changed')
    await runCheck()
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '保存失败')
  } finally {
    saving.value = false
  }
}

/** Removes the unit's own window so the subsystem window applies again. */
async function resetInherited() {
  if (!canManage.value) {
    ElMessage.warning('需要 window:manage 权限')
    return
  }
  try {
    await ElMessageBox.confirm(
      '删除本单元的窗口覆盖后，将重新沿用所属系统窗口。确定恢复继承？',
      '恢复继承',
      { type: 'warning', confirmButtonText: '恢复继承', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  saving.value = true
  try {
    await deleteUnitWindow(props.scopeId)
    ElMessage.success('已恢复继承所属系统窗口')
    emit('changed')
    await load()
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '恢复继承失败')
  } finally {
    saving.value = false
  }
}

watch(
  () => props.canEdit,
  (value) => {
    if (value !== undefined) canManage.value = value
  }
)

onMounted(async () => {
  if (props.canEdit !== undefined) {
    canManage.value = props.canEdit
  } else {
    try {
      const me = await getMe()
      canManage.value = me.perms.includes('window:manage')
    } catch {
      canManage.value = false
    }
  }
  await load()
})
</script>

<template>
  <DataSection
    class="window-panel"
    :data-scope="scope"
    title="发版窗口"
    :subtitle="subtitle"
  >
    <template #actions>
      <el-button :loading="loading" @click="load">重新读取</el-button>
      <el-button
        v-if="canManage && scope === 'UNIT' && ownWindow"
        class="window-reset-inherit"
        :loading="saving"
        @click="resetInherited"
      >
        恢复继承
      </el-button>
      <el-button
        v-if="canManage"
        class="window-save"
        type="primary"
        :loading="saving"
        :disabled="!view"
        @click="save"
      >
        保存窗口
      </el-button>
    </template>

    <el-alert
      v-if="error"
      type="error"
      :closable="false"
      show-icon
      :title="error"
      style="margin-bottom: 12px"
    />
    <el-alert
      v-if="!canManage && !loading"
      class="window-readonly"
      type="info"
      :closable="false"
      show-icon
      title="只读：维护发版窗口需要 window:manage 权限"
      style="margin-bottom: 12px"
    />

    <p v-if="scope === 'UNIT'" class="weak small window-inherit-note">
      未设置时沿用所属系统窗口；保存后就按本单元的规则判定，不再随系统窗口变化。
    </p>

    <div class="window-effective">
      <div class="window-effective-line">
        <span class="weak small">当前生效</span>
        <span class="window-effective-text">{{ effectiveSummary }}</span>
      </div>
      <span v-if="view?.inherited" class="chip window-source">
        来源：所属系统窗口 #{{ view.scopeId }}
      </span>
      <span v-else-if="view?.configured && scope === 'UNIT'" class="chip window-source">
        来源：本单元覆盖
      </span>
    </div>

    <div class="row window-enabled">
      <span class="weak small">启用窗口限制</span>
      <el-switch v-model="draft.enabled" :disabled="!canManage" />
      <span class="weak small">{{ enabledHint }}</span>
    </div>

    <div class="rule-head">
      <span class="weak small">星期规则</span>
      <el-button
        v-if="canManage"
        size="small"
        class="window-add-rule"
        @click="addRule"
      >
        加一条规则
      </el-button>
    </div>
    <div
      v-for="(rule, index) in draft.rules"
      :key="`r-${index}`"
      class="window-rule-row"
    >
      <el-select
        v-model="rule.dayOfWeek"
        class="window-rule-day"
        :disabled="!canManage"
        style="width: 100px"
      >
        <el-option v-for="day in DAYS" :key="day.value" :label="day.label" :value="day.value" />
      </el-select>
      <el-time-picker
        v-model="rule.start"
        class="window-rule-start"
        format="HH:mm"
        value-format="HH:mm"
        :disabled="!canManage"
        placeholder="开始"
        style="width: 110px"
      />
      <span class="weak">→</span>
      <el-time-picker
        v-model="rule.end"
        class="window-rule-end"
        format="HH:mm"
        value-format="HH:mm"
        :disabled="!canManage"
        placeholder="结束"
        style="width: 110px"
      />
      <span class="weak small">跨零点按区间判定</span>
      <el-button
        v-if="canManage"
        link
        type="danger"
        @click="draft.rules.splice(index, 1)"
      >
        删除
      </el-button>
    </div>
    <p v-if="!draft.rules.length" class="weak small" style="margin: 6px 0 0">
      没有星期规则时，任何时间都不在窗口内（提交需要审批）。
    </p>

    <div class="rule-head" style="margin-top: 16px">
      <span class="weak small">日期例外</span>
      <el-button
        v-if="canManage"
        size="small"
        class="window-add-exception"
        @click="addException"
      >
        加一条例外
      </el-button>
    </div>
    <div
      v-for="(exception, index) in draft.exceptions"
      :key="`x-${index}`"
      class="window-exception-row"
    >
      <el-date-picker
        v-model="exception.date"
        type="date"
        value-format="YYYY-MM-DD"
        :disabled="!canManage"
        style="width: 140px"
      />
      <el-select
        v-model="exception.mode"
        class="window-exception-mode"
        :disabled="!canManage"
        style="width: 110px"
      >
        <el-option label="关闭整天" value="CLOSED" />
        <el-option label="临时开放" value="OPEN" />
      </el-select>
      <template v-if="exception.mode === 'OPEN'">
        <el-time-picker
          v-model="exception.start"
          format="HH:mm"
          value-format="HH:mm"
          :disabled="!canManage"
          placeholder="开始（可空）"
          style="width: 140px"
        />
        <el-time-picker
          v-model="exception.end"
          format="HH:mm"
          value-format="HH:mm"
          :disabled="!canManage"
          placeholder="结束（可空）"
          style="width: 140px"
        />
      </template>
      <el-button
        v-if="canManage"
        link
        type="danger"
        @click="draft.exceptions.splice(index, 1)"
      >
        删除
      </el-button>
    </div>

    <el-alert
      v-for="(warning, index) in warnings"
      :key="`w-${index}`"
      type="warning"
      :closable="false"
      :title="warning"
      style="margin-top: 8px"
    />

    <p class="weak small window-timezone">时区 {{ draft.timezone }}</p>

    <div class="window-check">
      <span class="weak small">窗口试算</span>
      <div class="row window-check-controls">
        <el-date-picker
          v-model="checkAt"
          class="window-check-input"
          type="datetime"
          format="YYYY-MM-DD HH:mm"
          placeholder="选择计划生产时间"
          style="width: 220px"
        />
        <el-button class="window-check-run" @click="runCheck">试算</el-button>
      </div>
      <div v-if="checkResult" class="window-check-result">
        <KeyValue label="判定">
          <span :style="{ color: checkResult.inWindow ? 'var(--accent)' : 'var(--warn)' }">
            {{ checkResult.inWindow ? '窗口内 · 免审批' : '窗口外 · 需运维部门经理（OPS_LEAD）审批' }}
          </span>
          <span v-if="!checkResult.configured" class="weak small">
            （未配置窗口：任何时间都在窗口外）
          </span>
          <span v-else-if="!checkResult.enabled" class="weak small">
            （窗口限制已关闭：任何时间都在窗口内）
          </span>
        </KeyValue>
        <KeyValue label="命中区间" :value="spanText(checkResult.span)" mono />
        <KeyValue label="下一个窗口" :value="spanText(checkResult.next)" mono />
        <KeyValue label="规则来源" :value="sourceText(checkResult)" />
      </div>
      <p v-if="checkError" class="small window-check-error">{{ checkError }}</p>
      <p class="weak small window-check-note">
        判定以开发提交时填写的计划生产时间为准；执行时只复核封板 / 豁免 / 镜像，不重算窗口。
      </p>
    </div>
  </DataSection>
</template>

<style scoped>
.window-inherit-note {
  margin: 0 0 10px;
  line-height: 1.7;
}
.window-effective {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 8px 12px;
  padding: 10px 12px;
  border: 1px solid var(--border);
  border-left: 3px solid var(--accent);
  border-radius: var(--radius-sm);
  background: var(--surface-3);
}
.window-effective-line {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 8px;
  min-width: 0;
}
.window-effective-text {
  font-size: 13px;
  color: var(--text);
  line-height: 1.6;
}
.window-source {
  display: inline-flex;
  align-items: center;
  height: 22px;
  padding: 0 8px;
  border-radius: 999px;
  border: 1px solid var(--border);
  font-size: 12px;
  color: var(--text-2);
  background: var(--surface);
}
.window-enabled {
  gap: 12px;
  margin: 14px 0 4px;
}
.rule-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin: 12px 0 6px;
}
.window-rule-row,
.window-exception-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  padding: 4px 0;
}
.window-timezone {
  margin: 12px 0 0;
}
.window-check {
  margin-top: 18px;
  padding-top: 14px;
  border-top: 1px dashed var(--border);
}
.window-check-controls {
  gap: 8px;
  margin-top: 8px;
}
.window-check-result {
  margin-top: 10px;
}
.window-check-error {
  margin: 8px 0 0;
  color: var(--danger);
}
.window-check-note {
  margin: 10px 0 0;
  line-height: 1.7;
}
</style>

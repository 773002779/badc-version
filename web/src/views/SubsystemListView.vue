<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { createSubsystem, getMe, listDicts, listSubsystems, searchUsers } from '../api'
import type { DictView, PageResult, SubsystemStatus, SubsystemView, UserBriefView } from '../api/types'
import { ApiError } from '../api/http'
import { statusLabel } from '../utils/format'
import PageHeader from '../components/PageHeader.vue'
import DataSection from '../components/DataSection.vue'
import EmptyState from '../components/EmptyState.vue'
import StatusDot from '../components/StatusDot.vue'

const router = useRouter()

const rows = ref<PageResult<SubsystemView> | null>(null)
const loading = ref(false)
const error = ref<string | null>(null)
const keyword = ref('')
const dialog = ref(false)
const saving = ref(false)
// Creating a system is a global capability (`system:create`), not the per-system `setting:manage`.
const canCreate = ref(false)

// Slice 4: the three subsystem attributes on the create form — deployEnvs is the
// multi-select whose options come from the DEPLOY_ENV dictionary, businessLine a
// clearable single select of BUSINESS_LINE, level the closed L1/L2/L3 vocabulary.
const LEVELS = ['L1', 'L2', 'L3'] as const

// The four roles the create form may seed; the creator is always added as 主运维 server-side.
const INITIAL_ROLE_FIELDS = [
  { role: 'PM', label: '项管' },
  { role: 'DEV_LEAD', label: '研发负责人' },
  { role: 'OPS_LEAD', label: '运维部门经理' },
  { role: 'OPS_MASTER', label: '运维组长' }
] as const
type InitialRoleName = (typeof INITIAL_ROLE_FIELDS)[number]['role']

const initialRoles = reactive<Record<InitialRoleName, string[]>>({
  PM: [],
  DEV_LEAD: [],
  OPS_LEAD: [],
  OPS_MASTER: []
})
const roleOptions = reactive<Record<InitialRoleName, UserBriefView[]>>({
  PM: [],
  DEV_LEAD: [],
  OPS_LEAD: [],
  OPS_MASTER: []
})
const roleLoading = reactive<Record<InitialRoleName, boolean>>({
  PM: false,
  DEV_LEAD: false,
  OPS_LEAD: false,
  OPS_MASTER: false
})
// Selected users must stay resolvable after the next search replaces the option list.
const userCache = new Map<string, UserBriefView>()

const envOptions = ref<DictView[]>([])
const lineOptions = ref<DictView[]>([])
const envLoading = ref(false)
const envError = ref<string | null>(null)

const draft = reactive({
  name: '',
  ownerId: 'dev',
  agentId: '',
  description: '',
  gitUrl: '',
  codingProject: '',
  deployEnvs: [] as string[],
  businessLine: '',
  level: 'L3'
})

// The env text of one row: each CSV code joined with its dict label ("ALI 阿里云 / ...").
const envLabel = computed(() => {
  const map = new Map(envOptions.value.map((o) => [o.code, o.label]))
  return (row: SubsystemView) =>
    (row.deployEnvs ?? [])
      .map((code) => `${code} ${map.get(code) ?? ''}`.trim())
      .join(' / ')
})

// List filters: one env code, one business line, the level dropdown and the three-state
// lifecycle (empty = 全部). The labels come from the shared status vocabulary.
const envFilter = ref('')
const lineFilter = ref('')
const levelFilter = ref('')
const statusFilter = ref<SubsystemStatus | ''>('')
const STATUS_OPTIONS: SubsystemStatus[] = ['DRAFT', 'ONLINE', 'OFFLINE']

async function loadDicts() {
  envLoading.value = true
  envError.value = null
  try {
    const [envs, lines] = await Promise.all([listDicts('DEPLOY_ENV'), listDicts('BUSINESS_LINE')])
    envOptions.value = envs
    lineOptions.value = lines
  } catch (e) {
    envError.value = e instanceof ApiError ? e.message : '读取字典失败'
  } finally {
    envLoading.value = false
  }
}

async function loadPermissions() {
  try {
    const me = await getMe()
    canCreate.value = me.perms.includes('system:create')
  } catch {
    // The list itself still renders; without the permission the create entry stays hidden.
    canCreate.value = false
  }
}

function pickLabel(user: UserBriefView): string {
  return user.name ? `${user.id} ${user.name}` : user.id
}

function selectedUsers(role: InitialRoleName): UserBriefView[] {
  return initialRoles[role]
    .map((id) => userCache.get(id))
    .filter((user): user is UserBriefView => !!user)
}

/** Restore the tags' labels when the dropdown reopens after its options were reset. */
function seedRoleOptions(role: InitialRoleName) {
  if (!roleOptions[role].length && initialRoles[role].length) {
    roleOptions[role] = selectedUsers(role)
  }
}

async function searchRoleUsers(role: InitialRoleName, keyword: string) {
  const term = keyword.trim()
  if (!term) {
    roleOptions[role] = selectedUsers(role)
    return
  }
  roleLoading[role] = true
  try {
    const users = await searchUsers(term)
    for (const user of users) userCache.set(user.id, user)
    const seen = new Set(users.map((user) => user.id))
    for (const user of selectedUsers(role)) {
      if (!seen.has(user.id)) users.unshift(user)
    }
    roleOptions[role] = users
  } catch {
    roleOptions[role] = selectedUsers(role)
  } finally {
    roleLoading[role] = false
  }
}

async function load() {
  loading.value = true
  error.value = null
  try {
    rows.value = await listSubsystems({
      pageNo: 1,
      pageSize: 100,
      keyword: keyword.value || undefined,
      env: envFilter.value || undefined,
      businessLine: lineFilter.value || undefined,
      level: levelFilter.value || undefined,
      status: statusFilter.value || undefined
    })
  } catch (e) {
    error.value = e instanceof ApiError ? e.message : '加载失败'
  } finally {
    loading.value = false
  }
}

onMounted(() => {
  loadPermissions()
  loadDicts()
  load()
})

async function submit() {
  if (!draft.name.trim() || !draft.ownerId.trim()) {
    ElMessage.warning('名称与负责人必填')
    return
  }
  saving.value = true
  try {
    const initialRoleAssignments = INITIAL_ROLE_FIELDS.flatMap(({ role }) =>
      initialRoles[role].map((userId) => ({ role, userId }))
    )
    const id = await createSubsystem({
      name: draft.name.trim(),
      ownerId: draft.ownerId.trim(),
      agentId: draft.agentId || undefined,
      description: draft.description || undefined,
      gitUrl: draft.gitUrl || undefined,
      codingProject: draft.codingProject || undefined,
      deployEnvs: draft.deployEnvs,
      businessLine: draft.businessLine || undefined,
      level: draft.level,
      initialRoles: initialRoleAssignments.length ? initialRoleAssignments : undefined
    })
    dialog.value = false
    draft.name = ''
    for (const { role } of INITIAL_ROLE_FIELDS) {
      initialRoles[role] = []
      roleOptions[role] = []
    }
    ElMessage.success('系统已创建')
    await router.push(`/subsystems/${id}?section=overview`)
  } catch (e) {
    ElMessage.error(e instanceof ApiError ? e.message : '创建失败')
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <div>
    <PageHeader title="系统" description="研发组织单元，下挂部署单元与二方库。">
      <el-button v-if="canCreate" type="primary" @click="dialog = true">新建系统</el-button>
    </PageHeader>

    <el-alert v-if="error" type="error" :closable="false" show-icon :title="error" style="margin-bottom: 16px" />

    <DataSection title="全部系统" :subtitle="`${rows?.total ?? 0} 个`" flush>
      <template #actions>
        <el-input v-model="keyword" placeholder="名称" clearable style="width: 140px" @keyup.enter="load" @clear="load" />
        <el-select v-model="envFilter" clearable placeholder="环境" style="width: 150px" @change="load">
          <el-option v-for="o in envOptions" :key="o.code" :label="`${o.code} ${o.label}`" :value="o.code" />
        </el-select>
        <el-select v-model="lineFilter" clearable placeholder="业务线" style="width: 180px" @change="load">
          <el-option v-for="o in lineOptions" :key="o.code" :label="`${o.code} ${o.label}`" :value="o.code" />
        </el-select>
        <el-select v-model="levelFilter" clearable placeholder="级别" style="width: 110px" @change="load">
          <el-option v-for="l in LEVELS" :key="l" :label="l" :value="l" />
        </el-select>
        <el-select v-model="statusFilter" clearable placeholder="全部状态" style="width: 120px" @change="load">
          <el-option v-for="s in STATUS_OPTIONS" :key="s" :label="statusLabel(s)" :value="s" />
        </el-select>
        <el-button @click="load">查询</el-button>
      </template>

      <el-table v-if="rows && rows.records.length" :data="rows.records" row-key="id" style="width: 100%">
        <el-table-column prop="name" label="系统" min-width="180">
          <template #default="{ row }">
            <router-link :to="`/subsystems/${row.id}`" class="strong">{{ row.name }}</router-link>
            <div class="weak small">{{ row.description || '—' }}</div>
          </template>
        </el-table-column>
        <el-table-column prop="ownerId" label="负责人" width="110" />
        <el-table-column label="环境" min-width="170">
          <template #default="{ row }">
            <span v-if="row.deployEnvs && row.deployEnvs.length" class="small">{{ envLabel(row) }}</span>
            <span v-else class="weak">—</span>
          </template>
        </el-table-column>
        <el-table-column label="业务线" min-width="130">
          <template #default="{ row }">
            <span v-if="row.businessLine" class="small">
              {{ row.businessLine }}
              {{ lineOptions.find((o) => o.code === row.businessLine)?.label ?? '' }}
            </span>
            <span v-else class="weak">—</span>
          </template>
        </el-table-column>
        <el-table-column label="级别" width="80">
          <template #default="{ row }">
            <el-tag size="small" effect="plain">{{ row.level || 'L3' }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="agentId" label="授权代理" width="110">
          <template #default="{ row }"><span>{{ row.agentId || '—' }}</span></template>
        </el-table-column>
        <el-table-column prop="codingProject" label="CODING 项目" min-width="130">
          <template #default="{ row }"><span class="mono">{{ row.codingProject || '—' }}</span></template>
        </el-table-column>
        <el-table-column label="状态" width="90">
          <template #default="{ row }">
            <StatusDot :status="row.status" />
          </template>
        </el-table-column>
      </el-table>
      <EmptyState v-else-if="!loading" title="还没有系统" hint="先建系统，再建部署单元。" />
      <div v-else style="padding: 24px"><el-skeleton :rows="4" animated /></div>
    </DataSection>

    <el-dialog v-model="dialog" title="新建系统" width="640px">
      <el-form label-position="top">
        <div class="grid grid-2">
          <el-form-item label="名称" required>
            <el-input v-model="draft.name" placeholder="例如 SCC-PORTAL-CORE-OS" maxlength="128" />
          </el-form-item>
          <el-form-item label="负责人工号" required>
            <el-input v-model="draft.ownerId" maxlength="32" />
          </el-form-item>
          <el-form-item label="工具授权代理">
            <el-input v-model="draft.agentId" maxlength="32" />
          </el-form-item>
          <el-form-item label="CODING 项目">
            <el-input v-model="draft.codingProject" maxlength="128" />
            <div class="weak small" style="margin-top: 4px; line-height: 1.5">
              单元构建/部署任务查询将使用此项目；未绑定时单元侧查询会报错。
            </div>
          </el-form-item>
          <!-- Slice 4: the dictionary-driven attributes. el-select keeps the multi-reactive
               TS2339 pitfall away (PART-05), so no override-input fallback is needed. -->
          <el-form-item label="部署环境（可多选）">
            <el-select v-model="draft.deployEnvs" multiple collapse-tags style="width: 100%">
              <el-option v-for="o in envOptions" :key="o.code" :label="`${o.code} ${o.label}`" :value="o.code" />
            </el-select>
          </el-form-item>
          <el-form-item label="业务线（可空）">
            <el-select v-model="draft.businessLine" clearable style="width: 100%">
              <el-option v-for="o in lineOptions" :key="o.code" :label="`${o.code} ${o.label}`" :value="o.code" />
            </el-select>
          </el-form-item>
          <el-form-item label="级别">
            <el-select v-model="draft.level" style="width: 100%">
              <el-option v-for="l in LEVELS" :key="l" :value="l">
                <span>{{ l }}</span>
              </el-option>
            </el-select>
          </el-form-item>
        </div>
        <!-- Optional initial duty matrix: the creator is always added as 主运维 by the backend. -->
        <el-form-item label="初始职责（选填）">
          <div class="weak small" style="line-height: 1.5">
            创建人自动成为主运维（PRIMARY_OPS）；以下几项可留空，稍后在职责矩阵中维护。
          </div>
        </el-form-item>
        <div class="grid grid-2">
          <el-form-item v-for="field in INITIAL_ROLE_FIELDS" :key="field.role" :label="field.label">
            <el-select
              v-model="initialRoles[field.role]"
              multiple
              filterable
              remote
              reserve-keyword
              :remote-method="(term: string) => searchRoleUsers(field.role, term)"
              :loading="roleLoading[field.role]"
              placeholder="输入工号或姓名搜索"
              style="width: 100%"
              @focus="seedRoleOptions(field.role)"
            >
              <el-option
                v-for="user in roleOptions[field.role]"
                :key="user.id"
                :label="pickLabel(user)"
                :value="user.id"
              />
            </el-select>
          </el-form-item>
        </div>
        <el-form-item label="Git 仓库地址">
          <el-input v-model="draft.gitUrl" placeholder="git url" />
        </el-form-item>
        <el-form-item label="描述">
          <el-input v-model="draft.description" type="textarea" :rows="2" />
        </el-form-item>
      </el-form>
      <p class="weak small" style="margin: -4px 0 0">
        环境与业务线的选项来自「设置 → 部署环境 / 业务线」字典；级别默认 L3。提交时后端按字典校验。
      </p>
      <template #footer>
        <el-button @click="dialog = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submit">创建</el-button>
      </template>
    </el-dialog>
  </div>
</template>

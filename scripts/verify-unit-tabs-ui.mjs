// Asserts the five-tab deployment-unit page in a real browser, in both themes, against the dev
// database. `scripts/demo-lifecycle.sql` seeds unit 98011 (DRAFT system 98001) with one PENDING
// pipeline; the probe's finally block deletes exactly those rows again.
//
// Covered assertions:
//
//   * the five tabs (概述 / 流水线配置 / 应用配置 / 部署配置 / 操作日志) switch and keep
//     `?tab=` in sync;
//   * 概述 carries neither 发版窗口 nor 发布前置条件;
//   * 应用配置 / 部署配置 are placeholders (`二期实现`);
//   * 流水线配置 is editable (save action) for a matrix ops member (lc-primary, PRIMARY_OPS) and
//     read-only with a neutral message for platform ADMIN (lc-admin, no matrix row);
//   * 流水线配置 shows the CODING binding fields plus the build timeout and batch-order controls;
//   * a matrix ops member (lc-primary, PRIMARY_OPS) sees 编辑/删除, while platform ADMIN
//     (lc-admin, no matrix row) sees neither;
//   * deleting the unit with an in-flight pipeline surfaces the server's 40002 conflict message
//     「该单元有发布中的流水线…」;
//   * 0 console errors.
//
//   node scripts/verify-unit-tabs-ui.mjs http://127.0.0.1:5173
//   node scripts/verify-unit-tabs-ui.mjs http://127.0.0.1:5173 --shots docs/design/shots
//
// --shots writes unit-tabs-{light,dark}.png and unit-delete-{light,dark}.png.
//
// Where to run it: ESM resolution needs a package context, so copy this file into an empty
// scratch directory (the task uses %TEMP%\rp-shot-tools) and run it from there. This repository
// copy keeps the seed path relative to the repository root; from the scratch copy set
//   LIFECYCLE_SEED=D:/develop/workspace/version-pipeline/scripts/demo-lifecycle.sql
// and point EDGE at the installed browser with forward slashes, e.g.
//   C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe
import puppeteer from 'puppeteer-core'
import { spawnSync } from 'node:child_process'
import { mkdir } from 'node:fs/promises'
import { join, resolve } from 'node:path'

const EDGE = 'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe'
const BASE = process.argv[2] ?? 'http://127.0.0.1:5173'
const SHOTS_FLAG = process.argv.indexOf('--shots')
const SHOTS = SHOTS_FLAG > 0 ? resolve(process.argv[SHOTS_FLAG + 1]) : null

const UNIT = 98011
const SEED = process.env.LIFECYCLE_SEED ?? 'scripts/demo-lifecycle.sql'
const WRITER = 'lc-primary'
const ADMIN = 'lc-admin'

const TABS = ['概述', '流水线配置', '应用配置', '部署配置', '操作日志']
const TAB_KEYS = ['overview', 'pipeline', 'app', 'deploy', 'audit']
const PROBE_USERS = ['lc-primary', 'lc-master', 'lc-dev', 'lc-admin']
const PROBE_USER_LIST = PROBE_USERS.map((id) => `'${id}'`).join(', ')

const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
const appendTheme = (path, theme) => `${path}${path.includes('?') ? '&' : '?'}theme=${theme}`
const flat = (text) => (text ?? '').replace(/\s+/g, ' ').trim()

// ---------------------------------------------------------------- mysql helpers

function mysql(statements) {
  return spawnSync('mysql', [
    '--host=127.0.0.1',
    '--user=root',
    '--default-character-set=utf8mb4',
    '--database=release_pipeline',
    `--execute=${statements}`
  ], {
    encoding: 'utf8',
    timeout: 30000,
    env: { ...process.env, MYSQL_PWD: 'root' }
  })
}

function runSql(statements, label) {
  const res = mysql(statements)
  if (res.error || res.status !== 0) {
    throw new Error(`${label} failed: ${res.stderr || res.error?.message}`)
  }
}

function seed() {
  const res = mysql(`source ${SEED}`)
  if (res.error || res.status !== 0) {
    throw new Error(`seed failed: ${res.stderr || res.error?.message}`)
  }
}

/** Deletes exactly the demo rows; safe when a theme failed half-way. */
function cleanup() {
  runSql(
    'DELETE FROM window_rule WHERE window_id IN ' +
      "(SELECT id FROM release_window WHERE scope = 'SUBSYSTEM' AND scope_id IN (98001, 98002, 98003)); " +
      'DELETE FROM window_exception WHERE window_id IN ' +
      "(SELECT id FROM release_window WHERE scope = 'SUBSYSTEM' AND scope_id IN (98001, 98002, 98003)); " +
      "DELETE FROM release_window WHERE scope = 'SUBSYSTEM' AND scope_id IN (98001, 98002, 98003); " +
      'DELETE FROM approval WHERE order_id = 98023; ' +
      'DELETE FROM admission_snapshot WHERE order_id = 98023 OR item_id IN (98022, 98033); ' +
      'DELETE FROM pipeline_node WHERE instance_id = 98024; ' +
      'DELETE FROM pipeline_instance WHERE id = 98024 OR order_id = 98023; ' +
      'DELETE FROM gate_check WHERE item_id IN (98022, 98033); ' +
      "DELETE FROM release_order WHERE id = 98023 OR publish_no = 'PO-LC-DRAFT'; " +
      'DELETE FROM release_item WHERE id IN (98022, 98033); ' +
      'DELETE FROM release_task WHERE id IN (98021, 98032); ' +
      "DELETE FROM freeze_event WHERE id = 98025 OR reason = 'LC-DEMO-封板'; " +
      "DELETE FROM notification WHERE object_type = 'SUBSYSTEM' AND object_id IN " +
      "('98001', '98002', '98003'); " +
      'DELETE FROM audit_log WHERE scope_subsystem_id IN (98001, 98002, 98003) ' +
      'OR scope_unit_id IN (98011, 98012, 98013) ' +
      "OR object_id IN ('98001', '98002', '98003', '98011', '98012', '98013'); " +
      'DELETE FROM subsystem_role WHERE subsystem_id IN (98001, 98002, 98003); ' +
      'DELETE FROM deploy_unit WHERE id IN (98011, 98012, 98013); ' +
      'DELETE FROM subsystem WHERE id IN (98001, 98002, 98003); ' +
      `DELETE FROM user_role WHERE user_id IN (${PROBE_USER_LIST}); ` +
      `DELETE FROM user_scope WHERE user_id IN (${PROBE_USER_LIST}); ` +
      `DELETE FROM app_user WHERE id IN (${PROBE_USER_LIST});`,
    'cleanup'
  )
}

// ---------------------------------------------------------------------- page helpers

async function setUser(page, userId) {
  if (!page.url().startsWith(BASE)) {
    await page.goto(BASE, { waitUntil: 'domcontentloaded', timeout: 30000 })
  }
  await page.evaluate((id) => localStorage.setItem('rp.userId', id), userId)
}

async function open(page, path, theme) {
  await page.goto(appendTheme(`${BASE}${path}`, theme), {
    waitUntil: 'networkidle2',
    timeout: 30000
  })
}

/** Waits until some visible ElMessage contains `text`; false when it never appears. */
async function waitMessage(page, text, timeout = 10000) {
  try {
    await page.waitForFunction(
      (wanted) =>
        Array.from(document.querySelectorAll('.el-message')).some(
          (n) => n.getBoundingClientRect().width > 0 && (n.textContent ?? '').includes(wanted)
        ),
      { timeout, polling: 100 },
      text
    )
    return true
  } catch {
    return false
  }
}

async function visibleActions(page) {
  return page.evaluate(() => {
    const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
    return Array.from(document.querySelectorAll('.page-actions button'))
      .filter((b) => b.getBoundingClientRect().width > 0)
      .map((b) => clean(b.textContent))
  })
}

/** Whether the 流水线配置 pane offers its save action (i.e. the caller may maintain units). */
async function pipelineEditable(page) {
  return page.evaluate(() => {
    const button = document.querySelector('.unit-pipeline .pipeline-save')
    return Boolean(button && button.getBoundingClientRect().width > 0)
  })
}

/** Clicks an active tab by its exact label and returns the resulting `?tab=` value. */
async function clickTab(page, label) {  const clicked = await page.evaluate((label) => {
    const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
    const tab = Array.from(document.querySelectorAll('.unit-tabs .el-tabs__item')).find(
      (n) => clean(n.textContent) === label && n.getBoundingClientRect().width > 0
    )
    if (!tab) return false
    tab.click()
    return true
  }, label)
  if (!clicked) return null
  await sleep(400)
  return page.evaluate(() => new URLSearchParams(location.search).get('tab'))
}

async function waitTab(page, key, timeout = 10000) {
  try {
    await page.waitForFunction(
      (wanted) => new URLSearchParams(location.search).get('tab') === wanted,
      { timeout, polling: 100 },
      key
    )
    return true
  } catch {
    return false
  }
}

async function activePaneText(page) {
  return page.evaluate(() => {
    const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
    // innerText excludes the inactive panes (Element Plus hides them with display: none).
    return clean(document.querySelector('.unit-tabs')?.innerText)
  })
}

/** Clicks a PageHeader action by exact text. */
async function clickAction(page, text) {
  return page.evaluate((text) => {
    const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
    const button = Array.from(document.querySelectorAll('.page-actions button')).find(
      (b) => clean(b.textContent) === text && b.getBoundingClientRect().width > 0
    )
    if (!button) return false
    button.click()
    return true
  }, text)
}

/** Confirms the open ElMessageBox by its exact confirm-button text. */
async function confirmBox(page, text) {
  return page.evaluate((text) => {
    const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
    const box = Array.from(document.querySelectorAll('.el-message-box')).find(
      (n) => n.getBoundingClientRect().width > 0
    )
    const button = Array.from(box?.querySelectorAll('.el-message-box__btns button') ?? []).find(
      (b) => clean(b.textContent) === text
    )
    if (!button) return false
    button.click()
    return true
  }, text)
}

async function tabLabels(page) {
  return page.evaluate(() =>
    Array.from(document.querySelectorAll('.unit-tabs .el-tabs__item')).map((n) =>
      (n.textContent ?? '').replace(/\s+/g, ' ').trim()
    )
  )
}

// ---------------------------------------------------------------------------- main run

if (SHOTS) await mkdir(SHOTS, { recursive: true })

const browser = await puppeteer.launch({
  executablePath: EDGE,
  headless: 'new',
  args: ['--disable-gpu', '--hide-scrollbars', '--no-first-run', '--window-size=1440,900']
})

let failures = 0
const lines = []
try {
  seed()
  console.log('seeded: unit 98011 on LC-DRAFT (98001) with PO-LC-DRAFT in flight')

  for (const theme of ['light', 'dark']) {
    const page = await browser.newPage()
    await page.setViewport({ width: 1440, height: 900 })
    const errors = []
    page.on('console', (m) => m.type() === 'error' && errors.push(m.text()))
    page.on('pageerror', (e) => errors.push(e.message))
    const fails = []
    const expect = (ok, message) => {
      if (!ok) fails.push(message)
    }

    seed()
    await setUser(page, WRITER)

    // ------------------------------------------------ five tabs + overview content
    await open(page, `/units/${UNIT}?tab=overview`, theme)
    await page.waitForSelector('.unit-tabs', { timeout: 20000 })
    await sleep(500)
    const labels = await tabLabels(page)
    expect(
      JSON.stringify(labels) === JSON.stringify(TABS),
      `the tab labels are ${labels.join('/')} (expected ${TABS.join('/')})`
    )
    const overviewText = await activePaneText(page)
    expect(
      !overviewText.includes('发版窗口'),
      `概述 must not carry 发版窗口 (${overviewText.slice(0, 160)})`
    )
    expect(
      !overviewText.includes('发布前置条件'),
      `概述 must not carry 发布前置条件 (${overviewText.slice(0, 160)})`
    )
    expect(overviewText.includes('基本信息'), `概述 should render 基本信息 (${overviewText.slice(0, 160)})`)

    if (SHOTS) {
      await page.screenshot({ path: join(SHOTS, `unit-tabs-${theme}.png`) })
    }

    // ------------------------------------------------ tab switches keep ?tab= in sync
    // The pipeline pane follows the unit's `canManageUnits` capability (the four operations matrix
    // roles), not the platform `setting:manage` permission. A matrix ops member must get the
    // editable pane; platform ADMIN (no matrix row) must get the neutral read-only block.
    await setUser(page, WRITER)
    await open(page, `/units/${UNIT}?tab=pipeline`, theme)
    await page.waitForSelector('.unit-tabs', { timeout: 20000 })
    await sleep(700)
    const pipelineText = await activePaneText(page)
    const pipelineTab = await page.evaluate(() => new URLSearchParams(location.search).get('tab'))
    const pipelineSynced = await waitTab(page, 'pipeline')
    expect(pipelineTab === 'pipeline' && pipelineSynced, `流水线配置 tab query (${pipelineTab})`)
    const writerPipelineEditable = await pipelineEditable(page)
    expect(
      writerPipelineEditable,
      `a matrix ops member (${WRITER}) should be able to edit 流水线配置`
    )
    expect(
      pipelineText.includes('CODING 任务绑定'),
      `流水线配置 misses the CODING binding block (${pipelineText.slice(0, 160)})`
    )
    expect(
      pipelineText.includes('构建任务') &&
        pipelineText.includes('测试部署任务') &&
        pipelineText.includes('生产部署任务'),
      `流水线配置 misses the binding fields (${pipelineText.slice(0, 200)})`
    )
    expect(
      pipelineText.includes('构建超时') && pipelineText.includes('批次顺序'),
      `流水线配置 misses timeout/batch controls (${pipelineText.slice(0, 200)})`
    )

    // Platform ADMIN does not maintain units after Task 6: the pane must be read-only, and the old
    // "需要平台管理员权限" copy must be gone (it was backwards).
    await setUser(page, ADMIN)
    await open(page, `/units/${UNIT}?tab=pipeline`, theme)
    await page.waitForSelector('.unit-tabs', { timeout: 20000 })
    await sleep(700)
    const adminPipelineEditable = await pipelineEditable(page)
    const adminPipelineText = await activePaneText(page)
    expect(
      !adminPipelineEditable,
      `platform ADMIN (no matrix row) must not edit 流水线配置 (save button visible)`
    )
    expect(
      adminPipelineText.includes('只读') && !adminPipelineText.includes('需要平台管理员权限'),
      `ADMIN pipeline pane should show a neutral read-only block (${adminPipelineText.slice(0, 200)})`
    )

    const appTab = await clickTab(page, '应用配置')
    const appSynced = await waitTab(page, 'app')
    await sleep(400)
    const appText = await activePaneText(page)
    expect(appTab === 'app' && appSynced, `应用配置 tab query (${appTab})`)
    expect(
      appText.includes('应用配置') && appText.includes('二期实现'),
      `应用配置 placeholder (${appText.slice(0, 160)})`
    )

    const deployTab = await clickTab(page, '部署配置')
    const deploySynced = await waitTab(page, 'deploy')
    await sleep(400)
    const deployText = await activePaneText(page)
    expect(deployTab === 'deploy' && deploySynced, `部署配置 tab query (${deployTab})`)
    expect(
      deployText.includes('部署配置') && deployText.includes('二期实现'),
      `部署配置 placeholder (${deployText.slice(0, 160)})`
    )

    const auditTab = await clickTab(page, '操作日志')
    const auditSynced = await waitTab(page, 'audit')
    await sleep(400)
    expect(auditTab === 'audit' && auditSynced, `操作日志 tab query (${auditTab})`)

    const backTab = await clickTab(page, '概述')
    const backSynced = await waitTab(page, 'overview')
    expect(backTab === 'overview' && backSynced, `概述 tab query (${backTab})`)

    // ------------------------------------------------ matrix ops sees edit/delete, ADMIN does not
    await setUser(page, WRITER)
    await open(page, `/units/${UNIT}?tab=overview`, theme)
    await page.waitForSelector('.unit-tabs', { timeout: 20000 })
    await sleep(400)
    const writerActions = await visibleActions(page)
    expect(
      writerActions.includes('编辑') && writerActions.includes('删除'),
      `the matrix ops member should see 编辑/删除 (${writerActions.join('/')})`
    )

    await setUser(page, ADMIN)
    await open(page, `/units/${UNIT}?tab=overview`, theme)
    await page.waitForSelector('.unit-tabs', { timeout: 20000 })
    await sleep(400)
    const adminActions = await visibleActions(page)
    expect(
      !adminActions.includes('编辑') && !adminActions.includes('删除'),
      `platform ADMIN (no matrix row) must not manage units (${adminActions.join('/')})`
    )

    // ------------------------------------------------ delete conflict with in-flight pipeline
    // The rejection is asserted on the wire first: a toast is transient chrome, the response
    // envelope is the contract, and waiting on it removes the timing flake the toast-only check
    // had (it used to pass in one theme and fail in the other on alternating runs).
    const deleteCodes = []
    const onDeleteResponse = async (res) => {
      if (res.request().method() === 'DELETE' && res.url().includes(`/units/${UNIT}`)) {
        const body = await res.json().catch(() => null)
        deleteCodes.push(body?.code)
      }
    }
    page.on('response', onDeleteResponse)

    await setUser(page, WRITER)
    await open(page, `/units/${UNIT}?tab=overview`, theme)
    await page.waitForSelector('.unit-tabs', { timeout: 20000 })
    await sleep(400)
    expect(await clickAction(page, '删除'), 'the 删除 action was not clickable')
    await sleep(400)
    expect(await confirmBox(page, '删除'), 'the delete confirmation was not shown')

    const rejectionDeadline = Date.now() + 12000
    while (!deleteCodes.length && Date.now() < rejectionDeadline) await sleep(150)
    page.off('response', onDeleteResponse)
    expect(
      deleteCodes[0] === 40002,
      `the delete must be rejected with 40002, got ${JSON.stringify(deleteCodes)}`
    )
    const conflict = await waitMessage(page, '发布中的流水线', 8000)
    expect(conflict, 'the 40002 delete conflict message is missing')

    if (SHOTS) {
      await page.screenshot({ path: join(SHOTS, `unit-delete-${theme}.png`) })
    }

    // The unit still exists after the rejected delete.
    const unitRow = await page.evaluate(async () => {
      const res = await fetch('/units/98011', { headers: { 'X-User-Id': 'lc-primary' } })
      const body = await res.json().catch(() => null)
      return body?.code === 0
    })
    expect(unitRow, 'the unit should still exist after the rejected delete')

    await sleep(250)
    if (errors.length) fails.push(`console errors (${errors.length})`)
    if (fails.length) failures++

    lines.push(
      `unit-tabs-${theme}: tabs=${labels.join('/')} overviewClean=` +
        `${!overviewText.includes('发版窗口') && !overviewText.includes('发布前置条件')} ` +
        `pipeline=${pipelineText.includes('CODING 任务绑定')}/${pipelineText.includes('构建超时')}/` +
        `${pipelineText.includes('批次顺序')} pipelineEditable=` +
        `${writerPipelineEditable}/${!adminPipelineEditable} placeholders=` +
        `${appText.includes('二期实现')}/${deployText.includes('二期实现')} ` +
        `writer=${writerActions.includes('编辑')}/${writerActions.includes('删除')} ` +
        `admin=${adminActions.includes('编辑')}/${adminActions.includes('删除')} ` +
        `conflict=${conflict} errors=${errors.length}`
    )
    if (fails.length) lines.push('   FAIL ' + fails.join('; '))
    errors.slice(0, 5).forEach((e) => lines.push('   ' + e))
    await page.close()
  }
} finally {
  try {
    cleanup()
    lines.push('cleaned: lifecycle demo rows + lc-* users removed')
  } catch (e) {
    failures++
    lines.push(`CLEANUP FAILED: ${e.message}`)
  }
  await browser.close()
}

lines.forEach((line) => console.log(line))
if (failures) {
  console.log(`FAILED (${failures} theme run(s))`)
  process.exit(1)
}
console.log('OK all unit-tab assertions passed')

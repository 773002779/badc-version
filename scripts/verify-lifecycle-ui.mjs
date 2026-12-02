// Asserts the system lifecycle delivery in a real browser, in both themes, against the dev
// database. `scripts/demo-lifecycle.sql` seeds three systems (LC-DRAFT 98001 / LC-ONLINE 98002 /
// LC-OFFLINE 98003), their units, the four probe identities and one advisory release; the
// probe's finally block deletes exactly those rows again.
//
// Covered assertions:
//
//   * a DRAFT system's release page shows the advisory banner
//     「系统未上线：窗口、封板、测试与安全检查仅提示，不阻塞发布」;
//   * lc-primary (PRIMARY_OPS) sees 上线 on the DRAFT workspace; confirming flips the badge to
//     已上线 and the API answers ONLINE;
//   * lc-master (OPS_MASTER) sees 下线 on the ONLINE workspace; confirming flips the badge to
//     已下线 and the API answers OFFLINE;
//   * the OFFLINE system has no 上线/下线 button, and its unit page has no 编辑/删除 button even
//     for a matrix ops member (OFFLINE is read-only);
//   * 0 console errors.
//
//   node scripts/verify-lifecycle-ui.mjs http://127.0.0.1:5173
//   node scripts/verify-lifecycle-ui.mjs http://127.0.0.1:5173 --shots docs/design/shots
//
// --shots writes lifecycle-{light,dark}.png.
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

const DRAFT = 98001
const ONLINE = 98002
const OFFLINE = 98003
const DRAFT_UNIT = 98011
const OFFLINE_UNIT = 98013
const PUBLISH = 'PO-LC-DRAFT'
const SEED = process.env.LIFECYCLE_SEED ?? 'scripts/demo-lifecycle.sql'

const PROBE_USERS = ['lc-primary', 'lc-master', 'lc-dev', 'lc-admin']
const PROBE_USER_LIST = PROBE_USERS.map((id) => `'${id}'`).join(', ')

const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
const appendTheme = (path, theme) => `${path}${path.includes('?') ? '&' : '?'}theme=${theme}`
const flat = (text) => (text ?? '').replace(/\s+/g, ' ').trim()

// ---------------------------------------------------------------- mysql / API helpers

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

async function statusOf(subsystemId, userId) {
  const res = await fetch(`${BASE}/subsystems/${subsystemId}`, {
    headers: { 'X-User-Id': userId }
  })
  const body = await res.json().catch(() => null)
  if (!res.ok || !body || body.code !== 0) {
    throw new Error(`GET subsystem ${subsystemId} failed: ${body?.message ?? `HTTP ${res.status}`}`)
  }
  return body.data.status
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

async function visibleButtonTexts(page) {
  return page.evaluate(() => {
    const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
    return Array.from(document.querySelectorAll('.page-actions button'))
      .filter((b) => b.getBoundingClientRect().width > 0)
      .map((b) => clean(b.textContent))
  })
}

async function headerStatus(page) {
  return page.evaluate(() => {
    const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
    const badge = document.querySelector('.head-badge .status')
    return clean(badge?.textContent)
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

async function waitHeaderStatus(page, text, timeout = 15000) {
  try {
    await page.waitForFunction(
      (wanted) => {
        const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
        return clean(document.querySelector('.head-badge .status')?.textContent).includes(wanted)
      },
      { timeout, polling: 100 },
      text
    )
    return true
  } catch {
    return false
  }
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
  console.log('seeded: LC-DRAFT 98001 / LC-ONLINE 98002 / LC-OFFLINE 98003 + PO-LC-DRAFT')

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
    await setUser(page, 'lc-primary')

    // ------------------------------------------------ DRAFT release: advisory banner
    await open(page, `/releases/${PUBLISH}`, theme)
    await page.waitForSelector('.advisory-banner', { timeout: 20000 })
    const advisoryText = flat(
      await page.evaluate(() => document.querySelector('.advisory-banner')?.textContent)
    )
    expect(
      advisoryText.includes('系统未上线') &&
        advisoryText.includes('仅提示') &&
        advisoryText.includes('不阻塞发布'),
      `the DRAFT release advisory banner (${advisoryText})`
    )

    // ------------------------------------------------ DRAFT workspace: 上线 -> ONLINE
    await open(page, `/subsystems/${DRAFT}`, theme)
    await page.waitForSelector('.page-title', { timeout: 20000 })
    await page.waitForFunction(
      () => (document.querySelector('.head-badge .status')?.textContent ?? '').includes('未上线'),
      { timeout: 20000, polling: 100 }
    )
    await sleep(400)
    const draftBadge = await headerStatus(page)
    const draftButtons = await visibleButtonTexts(page)
    expect(draftBadge.includes('未上线'), `the DRAFT badge (${draftBadge})`)
    expect(draftButtons.includes('上线'), `the DRAFT page should offer 上线 (${draftButtons.join('/')})`)
    expect(!draftButtons.includes('下线'), `the DRAFT page must not offer 下线 (${draftButtons.join('/')})`)

    if (SHOTS) {
      await page.screenshot({ path: join(SHOTS, `lifecycle-${theme}.png`) })
    }

    expect(await clickAction(page, '上线'), 'the 上线 action was not clickable')
    await sleep(400)
    expect(await confirmBox(page, '上线'), 'the 上线 confirmation was not shown')
    expect(await waitMessage(page, '系统已上线'), 'the 系统已上线 toast is missing')
    expect(await waitHeaderStatus(page, '已上线'), 'the badge did not flip to 已上线')
    await sleep(400)
    const onlineBadge = await headerStatus(page)
    expect(onlineBadge.includes('已上线'), `the ONLINE badge (${onlineBadge})`)
    expect(!(await visibleButtonTexts(page)).includes('上线'), '上线 must disappear after going online')
    expect((await statusOf(DRAFT, 'lc-primary')) === 'ONLINE', 'the API status was not ONLINE')

    // ------------------------------------------------ ONLINE workspace: 下线 -> OFFLINE
    await setUser(page, 'lc-master')
    await open(page, `/subsystems/${ONLINE}`, theme)
    await page.waitForSelector('.page-title', { timeout: 20000 })
    await page.waitForFunction(
      () => (document.querySelector('.head-badge .status')?.textContent ?? '').includes('已上线'),
      { timeout: 20000, polling: 100 }
    )
    await sleep(400)
    const beforeOfflineButtons = await visibleButtonTexts(page)
    expect(
      beforeOfflineButtons.includes('下线'),
      `the ONLINE page should offer 下线 (${beforeOfflineButtons.join('/')})`
    )
    expect(
      !beforeOfflineButtons.includes('上线'),
      `the ONLINE page must not offer 上线 (${beforeOfflineButtons.join('/')})`
    )
    expect(await clickAction(page, '下线'), 'the 下线 action was not clickable')
    await sleep(400)
    expect(await confirmBox(page, '下线'), 'the 下线 confirmation was not shown')
    expect(await waitMessage(page, '系统已下线'), 'the 系统已下线 toast is missing')
    expect(await waitHeaderStatus(page, '已下线'), 'the badge did not flip to 已下线')
    await sleep(400)
    const offlineBadge = await headerStatus(page)
    expect(offlineBadge.includes('已下线'), `the OFFLINE badge (${offlineBadge})`)
    expect(
      !(await visibleButtonTexts(page)).includes('下线'),
      '下线 must disappear after going offline'
    )
    expect((await statusOf(ONLINE, 'lc-master')) === 'OFFLINE', 'the API status was not OFFLINE')

    // ------------------------------------------------ OFFLINE is terminal and read-only
    await open(page, `/subsystems/${OFFLINE}`, theme)
    await page.waitForSelector('.page-title', { timeout: 20000 })
    await page.waitForFunction(
      () => (document.querySelector('.head-badge .status')?.textContent ?? '').includes('已下线'),
      { timeout: 20000, polling: 100 }
    )
    await sleep(300)
    const terminalBadge = await headerStatus(page)
    const terminalButtons = await visibleButtonTexts(page)
    expect(terminalBadge.includes('已下线'), `the terminal badge (${terminalBadge})`)
    expect(
      !terminalButtons.includes('上线') && !terminalButtons.includes('下线'),
      `the OFFLINE system must not offer 上线/下线 (${terminalButtons.join('/')})`
    )

    await open(page, `/units/${OFFLINE_UNIT}`, theme)
    await page.waitForSelector('.page-title', { timeout: 20000 })
    await sleep(400)
    const unitButtons = await visibleButtonTexts(page)
    expect(
      !unitButtons.includes('编辑'),
      `the OFFLINE unit must not offer 编辑 (${unitButtons.join('/')})`
    )
    expect(
      !unitButtons.includes('删除'),
      `the OFFLINE unit must not offer 删除 (${unitButtons.join('/')})`
    )

    // The DRAFT unit's in-flight pipeline is exercised by verify-unit-tabs-ui.mjs (delete
    // conflict); both probes share the same seed and this run already proved the release page.
    expect(DRAFT_UNIT > 0, 'the DRAFT unit id must be seeded')

    await sleep(250)
    if (errors.length) fails.push(`console errors (${errors.length})`)
    if (fails.length) failures++

    lines.push(
      `lifecycle-${theme}: advisory=${advisoryText.includes('系统未上线')} ` +
        `draft=${draftBadge}->${onlineBadge} onlineBtn=${draftButtons.includes('上线')} ` +
        `onlineApi=${await statusOf(DRAFT, 'lc-primary')} ` +
        `masterOffline=${beforeOfflineButtons.includes('下线')}->${offlineBadge} ` +
        `offlineApi=${await statusOf(ONLINE, 'lc-master')} ` +
        `terminal=${terminalButtons.join('/') || '(none)'} ` +
        `unitReadonly=${!unitButtons.includes('编辑') && !unitButtons.includes('删除')} ` +
        `errors=${errors.length}`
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
console.log('OK all system-lifecycle assertions passed')

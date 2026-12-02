// Asserts the 职责矩阵 (slice ③) delivery in a real browser, in both themes, against the dev
// database. `scripts/demo-matrix.sql` seeds the probe rows (system 95001, unit 95002, eight of
// the nine roles, one release whose gates pass) and the probe's finally block deletes them.
//
//   * 按系统：the shared MatrixPanel renders the nine role rows in spec order (seven single roles
//     then the 运维 主/备 group), the eight seeded members, and 「未设置」 on the deliberately
//     empty BACKUP_OPS row;
//   * 部署单元窗口 (task 10): the matrix lists each unit's effective window; with no system
//     window seeded the row reports 未配置 (and the unit identity);
//   * a real UI add (mx-dev-2 under DEV) + that row's 保存 writes through
//     PUT /api/v1/matrix/95001/roles/DEV {userIds}; the API read-back contains the person and the
//     page reloads from the server;
//   * the same save leaves the delivery side effects: GET /api/v1/audit answers a new
//     RESOURCE_UPDATE/SUBSYSTEM row naming the DEV role change, and GET /api/v1/notifications
//     holds a new MATRIX_CHANGED/SUBSYSTEM row (objectId 95001, body naming 研发 + mx-dev-2) for
//     each member of (before ∪ after) − actor (mx-dev, mx-dev-2) but not for the actor `dev`;
//   * adding a second PRIMARY_OPS and saving answers 40002 with the backend's 「主运维」 message,
//     and the stored matrix still has only the first primary ops (the rejected save wrote nothing);
//   * 按人：querying the demo 工号 mx-test hits the demo system row;
//   * staged validation: POST /api/v1/releases/PO-DEMO-MATRIX/submit-prod now stops at the
//     production-configuration gate first (the seeded unit has no PROD_DEPLOY binding), so it
//     answers 40011 UNIT_NOT_CONFIGURED and names the missing PROD_DEPLOY instead of the nine-role
//     completeness gate (which the backend tests cover);
//   * 0 console errors.
//
//   node scripts/verify-matrix-ui.mjs http://127.0.0.1:5173
//   node scripts/verify-matrix-ui.mjs http://127.0.0.1:5173 --shots docs/design/shots
//
// --shots writes matrix-{light,dark}.png. Run from the repository root. When the file is copied
// into a scratch directory for module resolution, set MATRIX_SEED to the absolute SQL path.
import puppeteer from 'puppeteer-core'
import { spawnSync } from 'node:child_process'
import { mkdir } from 'node:fs/promises'
import { join, resolve } from 'node:path'

const EDGE = 'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe'
const BASE = process.argv[2] ?? 'http://127.0.0.1:5173'
const SHOTS_FLAG = process.argv.indexOf('--shots')
const SHOTS = SHOTS_FLAG > 0 ? resolve(process.argv[SHOTS_FLAG + 1]) : null

const ADMIN = 'dev'
const SUBSYSTEM = 95001
const PUBLISH = 'PO-DEMO-MATRIX'
const SEED = process.env.MATRIX_SEED ?? 'scripts/demo-matrix.sql'

const ROLE_LABELS = [
  '项管',
  '产品',
  '研发负责人',
  '研发',
  '测试',
  '运维部门经理',
  '运维组长',
  '主运维',
  '备运维'
]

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

/** The exact probe identities seeded by demo-matrix.sql (never a LIKE sweep). */
const PROBE_USERS = [
  'mx-pm',
  'mx-product',
  'mx-dev-lead',
  'mx-dev',
  'mx-dev-2',
  'mx-test',
  'mx-ops-lead',
  'mx-ops-master',
  'mx-primary',
  'mx-primary-2',
  'mx-viewer'
]
const PROBE_USER_LIST = PROBE_USERS.map((id) => `'${id}'`).join(', ')

/** Deletes exactly the demo rows; safe when a theme failed half-way. */
function cleanup() {
  runSql(
    "DELETE FROM audit_log WHERE scope_subsystem_id = 95001 OR object_id = '95001'; " +
      "DELETE FROM notification WHERE object_type = 'SUBSYSTEM' AND object_id = '95001'; " +
      'DELETE FROM approval WHERE order_id = 95011; ' +
      'DELETE FROM admission_snapshot WHERE item_id = 95011; ' +
      'DELETE FROM pipeline_instance WHERE order_id = 95011; ' +
      'DELETE FROM gate_check WHERE item_id = 95011; ' +
      'DELETE FROM release_order WHERE id = 95011; ' +
      'DELETE FROM release_item WHERE id = 95011; ' +
      'DELETE FROM release_task WHERE id = 95010; ' +
      'DELETE FROM subsystem_role WHERE subsystem_id = 95001; ' +
      'DELETE FROM deploy_unit WHERE id = 95002; ' +
      'DELETE FROM subsystem WHERE id = 95001; ' +
      `DELETE FROM user_role WHERE user_id IN (${PROBE_USER_LIST}); ` +
      `DELETE FROM user_scope WHERE user_id IN (${PROBE_USER_LIST}); ` +
      `DELETE FROM app_user WHERE id IN (${PROBE_USER_LIST});`,
    'cleanup'
  )
}

async function fetchMatrix() {
  const res = await fetch(`${BASE}/api/v1/matrix?subsystemId=${SUBSYSTEM}`, {
    headers: { 'X-User-Id': ADMIN }
  })
  const body = await res.json().catch(() => null)
  if (!res.ok || !body || body.code !== 0) {
    throw new Error(`GET matrix failed: ${body?.message ?? `HTTP ${res.status}`}`)
  }
  return body.data
}

/** One GET as `userId`, unwrapped; throws on any non-zero code. */
async function apiGet(path, userId) {
  const res = await fetch(`${BASE}${path}`, { headers: { 'X-User-Id': userId } })
  const body = await res.json().catch(() => null)
  if (!res.ok || !body || body.code !== 0) {
    throw new Error(`GET ${path} as ${userId} failed: ${body?.message ?? `HTTP ${res.status}`}`)
  }
  return body.data
}

/** The newest notification id already in the recipient's inbox (0 when empty). */
async function newestNotificationId(userId) {
  const page = await apiGet('/api/v1/notifications?page=1&size=100', userId)
  return (page.records ?? []).reduce((max, row) => Math.max(max, row.id ?? 0), 0)
}

/** The newest audit id of the demo subsystem's RESOURCE_UPDATE rows (0 when empty). */
async function newestMatrixAuditId() {
  const page = await apiGet(
    `/api/v1/audit?objectType=SUBSYSTEM&objectId=${SUBSYSTEM}&action=RESOURCE_UPDATE&page=1&size=100`,
    ADMIN
  )
  return (page.records ?? []).reduce((max, row) => Math.max(max, row.id ?? 0), 0)
}

async function submitProd() {
  // V39: control:submit-prod is a duty-matrix DEV_LEAD point. The seed's mx-dev-lead holds it on
  // the demo subsystem (and its unit), so the completeness gate is what refuses the submission.
  const res = await fetch(`${BASE}/api/v1/releases/${PUBLISH}/submit-prod`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'X-User-Id': 'mx-dev-lead' },
    body: JSON.stringify({
      plannedReleaseTime: new Date(Date.now() + 60 * 60 * 1000).toISOString(),
      oaTicketNo: 'OA-DEMO-MATRIX'
    })
  })
  const body = await res.json().catch(() => null)
  return { status: res.status, body }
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

async function clickButton(page, text) {
  return page.evaluate((text) => {
    const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
    const button = Array.from(document.querySelectorAll('button')).find(
      (b) => clean(b.textContent) === text && b.getBoundingClientRect().width > 0
    )
    if (!button) return false
    button.click()
    return true
  }, text)
}

async function clickTab(page, text) {
  return page.evaluate((text) => {
    const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
    const tab = Array.from(document.querySelectorAll('.el-tabs__item')).find(
      (n) => clean(n.textContent) === text && n.getBoundingClientRect().width > 0
    )
    if (!tab) return false
    tab.click()
    return true
  }, text)
}

/** The visible MatrixPanel rows as {role, text, members, mode}. */
async function matrixRows(page) {
  return page.evaluate(() => {
    const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
    return Array.from(document.querySelectorAll('.matrix-row')).map((row) => ({
      roleCode: clean(row.querySelector('.matrix-role .mono')?.textContent),
      text: clean(row.textContent),
      members: Array.from(row.querySelectorAll('.matrix-member')).map((n) =>
        clean(n.textContent)
      ),
      mode: row.getAttribute('data-mode') ?? ''
    }))
  })
}

/**
 * Opens the el-select of one role row, types a keyword into its remote input and clicks the
 * option whose label contains `expected`. Element Plus renders the dropdown into <body>, so the
 * option is looked up globally among the visible items.
 */
async function pickUser(page, role, keyword, expected) {
  const selector = `.matrix-add-${role}`
  const opened = await page.evaluate((sel) => {
    const wrapper = document.querySelector(`${sel} .el-select__wrapper`)
    if (!wrapper) return false
    wrapper.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }))
    wrapper.dispatchEvent(new MouseEvent('mouseup', { bubbles: true }))
    wrapper.dispatchEvent(new MouseEvent('click', { bubbles: true }))
    return true
  }, selector)
  if (!opened) return false

  await sleep(200)
  const input = await page.$(`${selector} input`)
  if (!input) return false
  await input.click({ clickCount: 3 })
  await page.keyboard.down('Control')
  await page.keyboard.press('KeyA')
  await page.keyboard.up('Control')
  await page.keyboard.type(keyword)
  await sleep(600)

  try {
    await page.waitForFunction(
      (wanted) =>
        Array.from(document.querySelectorAll('.el-select-dropdown__item')).some(
          (li) =>
            li.getBoundingClientRect().width > 0 &&
            (li.textContent ?? '').replace(/\s+/g, ' ').includes(wanted)
        ),
      { timeout: 6000, polling: 100 },
      expected
    )
  } catch {
    return false
  }

  return page.evaluate((wanted) => {
    const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
    const item = Array.from(document.querySelectorAll('.el-select-dropdown__item')).find(
      (li) => li.getBoundingClientRect().width > 0 && clean(li.textContent).includes(wanted)
    )
    if (!item) return false
    item.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }))
    item.dispatchEvent(new MouseEvent('mouseup', { bubbles: true }))
    item.dispatchEvent(new MouseEvent('click', { bubbles: true }))
    return true
  }, expected)
}

// ---------------------------------------------------------------------------- main run

let failures = 0
const lines = []
let browser = null
try {
  seed()
  console.log('seeded: DEMO-MATRIX-SYS 95001 with eight roles and a gated release')
  if (SHOTS) await mkdir(SHOTS, { recursive: true })
  browser = await puppeteer.launch({
    executablePath: EDGE,
    headless: 'new',
    args: ['--disable-gpu', '--hide-scrollbars', '--no-first-run', '--window-size=1440,900']
  })

  for (const theme of ['light', 'dark']) {
    const page = await browser.newPage()
    await page.setViewport({ width: 1440, height: 900 })
    const errors = []
    page.on('console', (m) => m.type() === 'error' && errors.push(m.text()))
    page.on('pageerror', (e) => errors.push(e.message))
    const putRequests = []
    page.on('request', (req) => {
      if (req.method() === 'PUT' && req.url().includes('/api/v1/matrix')) {
        putRequests.push({ url: req.url(), body: req.postData() ?? '' })
      }
    })
    const putResponses = []
    page.on('response', async (res) => {
      if (res.request().method() === 'PUT' && res.url().includes('/api/v1/matrix')) {
        const body = await res.json().catch(() => null)
        putResponses.push({
          status: res.status(),
          code: body?.code,
          message: body?.message ?? ''
        })
      }
    })
    const fails = []
    const expect = (ok, message) => {
      if (!ok) fails.push(message)
    }

    seed()
    await setUser(page, ADMIN)

    // ------------------------------------------------ ① nine role rows + seeded members
    await open(page, `/matrix?subsystemId=${SUBSYSTEM}`, theme)
    await page.waitForSelector('.matrix-panel .matrix-row', { timeout: 20000 })
    await sleep(500)

    const initialRows = await matrixRows(page)
    const labels = await page.evaluate(() =>
      Array.from(document.querySelectorAll('.matrix-row .matrix-role-label')).map((n) =>
        (n.textContent ?? '').trim()
      )
    )
    expect(initialRows.length === 9, `role rows (${initialRows.length}, expected 9)`)
    expect(
      JSON.stringify(labels) === JSON.stringify(ROLE_LABELS),
      `role labels (${labels.join('/')})`
    )
    const initialMembers = initialRows.flatMap((row) => row.members)
    expect(initialMembers.length === 8, `seeded member chips (${initialMembers.length}, expected 8)`)
    expect(
      initialMembers.some((m) => m.includes('矩阵测试') && m.includes('mx-test')),
      `mx-test chip (${initialMembers.join(' | ')})`
    )
    const backup = initialRows.find((row) => row.roleCode === 'BACKUP_OPS')
    expect(backup?.text.includes('未设置'), `empty BACKUP_OPS row (${backup?.text})`)
    const pageText = flat(await page.evaluate(() => document.querySelector('.matrix-picker')?.textContent))
    expect(pageText.includes('DEMO-MATRIX-SYS'), `preselected system (${pageText})`)

    // ------------------------------------------- ①b the 部署单元窗口 list (task 10)
    // No system window is seeded for 95001, so the unit row must report 未配置 and still show
    // the unit identity — the matrix is the single place unit windows are maintained now.
    await page.waitForSelector('.matrix-unit-windows', { timeout: 20000 })
    const unitWindows = await page.evaluate(() => {
      const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
      const block = document.querySelector('.matrix-unit-windows')
      return {
        title: clean(block?.querySelector('.panel-title')?.textContent),
        subtitle: clean(block?.querySelector('.panel-head .weak')?.textContent),
        rows: Array.from(block?.querySelectorAll('.el-table__row') ?? []).map((row) =>
          clean(row.textContent)
        )
      }
    })
    expect(unitWindows.title === '部署单元窗口', `the unit-window section title (${unitWindows.title})`)
    expect(unitWindows.subtitle.includes('1 个单元'), `the unit-window subtitle (${unitWindows.subtitle})`)
    expect(
      unitWindows.rows.some(
        (row) => row.includes('demo-matrix-api') && row.includes('未配置')
      ),
      `the unit-window row (${unitWindows.rows.join(' | ')})`
    )

    if (SHOTS) {
      await page.screenshot({ path: join(SHOTS, `matrix-${theme}.png`) })
      await page.evaluate(() => {
        document.querySelector('.matrix-unit-windows')?.scrollIntoView({ block: 'start' })
      })
      await sleep(350)
      await page.screenshot({ path: join(SHOTS, `matrix-unit-window-${theme}.png`) })
    }

    // ------------------------------------------------ ② UI add + save + API read-back
    const picked = await pickUser(page, 'DEV', 'mx-dev-2', 'mx-dev-2')
    expect(picked, 'the DEV member picker did not offer mx-dev-2')
    await sleep(400)
    const afterPick = (await matrixRows(page)).find((row) => row.roleCode === 'DEV')
    expect(
      afterPick?.members.some((m) => m.includes('mx-dev-2')),
      `DEV chip after pick (${afterPick?.members.join(' | ')})`
    )

    expect(
      (await page.$('.matrix-save-DEV')) !== null,
      'the DEV row save button was not found'
    )
    // Side-effect baselines: the save must create new audit and notification rows, so an old
    // row from an earlier run can never satisfy the assertions below.
    const notificationBaseline = {}
    for (const userId of ['mx-dev', 'mx-dev-2', ADMIN]) {
      notificationBaseline[userId] = await newestNotificationId(userId)
    }
    const auditBaseline = await newestMatrixAuditId()
    await page.click('.matrix-save-DEV')
    expect(await waitMessage(page, '研发已保存'), 'the save success toast is missing')
    await sleep(700)
    const savedPut = putRequests.find((req) => req.body.includes('mx-dev-2'))
    expect(
      Boolean(savedPut) && /\/api\/v1\/matrix\/95001\/roles\/DEV$/.test(savedPut?.url ?? ''),
      `the DEV save did not PUT .../roles/DEV (${putRequests.map((r) => r.url).join(' ')})`
    )
    let payloadOk = false
    try {
      const putPayload = JSON.parse(savedPut?.body ?? '')
      payloadOk =
        JSON.stringify(Object.keys(putPayload ?? {}).sort()) === JSON.stringify(['userIds']) &&
        Array.isArray(putPayload?.userIds) &&
        putPayload.userIds.includes('mx-dev') &&
        putPayload.userIds.includes('mx-dev-2')
    } catch {
      payloadOk = false
    }
    expect(payloadOk, `the DEV PUT body must be {userIds} (${savedPut?.body})`)
    const savedMatrix = await fetchMatrix()
    expect(
      savedMatrix.some((row) => row.role === 'DEV' && row.userId === 'mx-dev-2'),
      'the API read-back lacks DEV/mx-dev-2'
    )

    // ------------------------- ②b the save wrote one audit row and notified (before ∪ after) − actor
    const auditPage = await apiGet(
      `/api/v1/audit?objectType=SUBSYSTEM&objectId=${SUBSYSTEM}&action=RESOURCE_UPDATE&page=1&size=100`,
      ADMIN
    )
    const parseJson = (text) => {
      try {
        return JSON.parse(text ?? 'null')
      } catch {
        return null
      }
    }
    const roleAudit = (auditPage.records ?? []).find((row) => {
      if (
        !(row.id > auditBaseline) ||
        row.action !== 'RESOURCE_UPDATE' ||
        row.objectType !== 'SUBSYSTEM' ||
        String(row.objectId) !== String(SUBSYSTEM)
      ) {
        return false
      }
      const before = parseJson(row.before)
      const after = parseJson(row.after)
      return (
        before?.role === 'DEV' &&
        after?.role === 'DEV' &&
        (before.userIds ?? []).includes('mx-dev') &&
        (after.userIds ?? []).includes('mx-dev-2')
      )
    })
    expect(
      Boolean(roleAudit),
      `no new RESOURCE_UPDATE audit row for subsystem ${SUBSYSTEM} with the DEV role change ` +
        `(newest id ${auditBaseline}; got ${JSON.stringify((auditPage.records ?? []).slice(0, 3))})`
    )
    expect(
      roleAudit?.actor === ADMIN,
      `the audit row actor is ${roleAudit?.actor} (expected ${ADMIN})`
    )
    expect(
      String(roleAudit?.summary ?? '').includes('研发'),
      `the audit row summary does not name the role (${roleAudit?.summary})`
    )

    // (before ∪ after) − actor = {mx-dev (lost), mx-dev-2 (gained)}; the actor `dev` gets none.
    const noticeFound = {}
    for (const recipient of ['mx-dev', 'mx-dev-2']) {
      const inbox = await apiGet('/api/v1/notifications?page=1&size=100', recipient)
      const notice = (inbox.records ?? []).find(
        (row) =>
          row.id > notificationBaseline[recipient] &&
          row.eventKey === 'MATRIX_CHANGED' &&
          row.objectType === 'SUBSYSTEM' &&
          String(row.objectId) === String(SUBSYSTEM) &&
          String(row.body ?? '').includes('研发') &&
          String(row.body ?? '').includes('mx-dev-2')
      )
      noticeFound[recipient] = Boolean(notice)
      expect(
        Boolean(notice),
        `no new MATRIX_CHANGED/SUBSYSTEM notification for ${recipient} mentioning ` +
          `研发/mx-dev-2 (newest id ${notificationBaseline[recipient]}; ` +
          `got ${JSON.stringify((inbox.records ?? []).slice(0, 3))})`
      )
      expect(
        String(notice?.title ?? '').includes('研发'),
        `the ${recipient} notification title does not name the role (${notice?.title})`
      )
    }
    const actorInbox = await apiGet('/api/v1/notifications?page=1&size=100', ADMIN)
    const actorNotice = (actorInbox.records ?? []).find(
      (row) =>
        row.id > notificationBaseline[ADMIN] &&
        row.eventKey === 'MATRIX_CHANGED' &&
        String(row.objectId) === String(SUBSYSTEM)
    )
    expect(
      !actorNotice,
      `the acting user ${ADMIN} must not be notified of their own matrix change (${actorNotice?.title})`
    )

    // ------------------------------------------------ ③ second PRIMARY_OPS -> 40002
    const pickedSecond = await pickUser(page, 'PRIMARY_OPS', 'mx-primary-2', 'mx-primary-2')
    expect(pickedSecond, 'the PRIMARY_OPS picker did not offer mx-primary-2')
    await sleep(400)
    expect(
      (await page.$('.matrix-save-PRIMARY_OPS')) !== null,
      'the PRIMARY_OPS row save button was not found'
    )
    await page.click('.matrix-save-PRIMARY_OPS')
    const conflictShown = await waitMessage(page, '主运维')
    expect(conflictShown, 'the 40002 message did not mention 主运维')
    const errorText = await page.evaluate(() => {
      const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
      const node = Array.from(document.querySelectorAll('.el-message--error')).find(
        (n) => n.getBoundingClientRect().width > 0
      )
      return clean(node?.textContent)
    })
    expect(errorText.includes('主运维'), `the visible error toast (${errorText})`)
    await sleep(400)
    const conflictResponse = putResponses.find((r) => r.message.includes('主运维'))
    expect(
      conflictResponse?.code === 40002,
      `the rejected save must answer 40002 (${JSON.stringify(putResponses)})`
    )
    const afterConflict = await fetchMatrix()
    const pairKey = (row) => `${row.role}:${row.userId}`
    const beforeKeys = savedMatrix.map(pairKey).sort()
    const afterKeys = afterConflict.map(pairKey).sort()
    expect(
      afterConflict.length === savedMatrix.length,
      `matrix row count after rejected save (${afterConflict.length} vs ${savedMatrix.length})`
    )
    expect(
      JSON.stringify(afterKeys) === JSON.stringify(beforeKeys),
      `rejected save changed other rows (${afterKeys.join(',')} vs ${beforeKeys.join(',')})`
    )
    const primaries = afterConflict.filter((row) => row.role === 'PRIMARY_OPS')
    expect(primaries.length === 1, `PRIMARY_OPS rows after rejection (${primaries.length})`)
    expect(primaries[0]?.userId === 'mx-primary', `primary ops held by (${primaries[0]?.userId})`)

    // ------------------------------------------------ ④ 按人 query hits the demo system
    expect(await clickTab(page, '按人'), 'the 按人 tab was not found')
    await sleep(500)
    const typed = await page.evaluate(() => {
      const input = document.querySelector('.matrix-person-keyword input')
      if (!input) return false
      const setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set
      setter.call(input, 'mx-test')
      input.dispatchEvent(new Event('input', { bubbles: true }))
      input.dispatchEvent(new Event('change', { bubbles: true }))
      return true
    })
    expect(typed, 'the 按人 keyword input was not found')
    expect(await clickButton(page, '查询'), 'the 查询 button was not found')
    await page.waitForSelector('.matrix-person-table .el-table__row', { timeout: 10000 })
    await sleep(300)
    const personText = flat(
      await page.evaluate(() => document.querySelector('.matrix-person-table')?.textContent)
    )
    expect(personText.includes('DEMO-MATRIX-SYS'), `按人 row system (${personText})`)
    expect(personText.includes('mx-test'), `按人 row 工号 (${personText})`)
    expect(personText.includes('测试'), `按人 row role (${personText})`)

    // ---------------- the workspace 职责矩阵 section (read-only viewer: no edits, only reasons)
    await setUser(page, 'mx-viewer')
    await open(page, `/subsystems/${SUBSYSTEM}?section=matrix`, theme)
    await page.waitForSelector('.matrix-panel .matrix-row', { timeout: 20000 })
    await sleep(500)
    const detail = await page.evaluate(() => {
      const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
      const block = document.querySelector('.matrix-panel')
      return {
        labels: Array.from(block?.querySelectorAll('.matrix-row .matrix-role-label') ?? []).map(
          (n) => clean(n.textContent)
        ),
        members: block?.querySelectorAll('.matrix-member').length ?? 0,
        reasons: Array.from(block?.querySelectorAll('.matrix-readonly-reason') ?? []).map((n) =>
          clean(n.textContent)
        ),
        modes: Array.from(block?.querySelectorAll('.matrix-row') ?? []).map((row) =>
          row.getAttribute('data-mode')
        ),
        save: block?.querySelectorAll('.matrix-save, .matrix-add, .matrix-handover').length ?? 0
      }
    })
    expect(detail.labels.length === 9, `detail role rows (${detail.labels.length})`)
    // Eight seeded holders + the mx-dev-2 added through the matrix page in step ②.
    expect(detail.members === 9, `detail member chips (${detail.members})`)
    expect(
      detail.modes.length === 9 && detail.modes.every((mode) => mode === 'read'),
      `the read-only member should see nine read rows (${detail.modes.join('/')})`
    )
    expect(
      detail.reasons.length === 9 && detail.reasons.some((t) => t.includes('维护')),
      `read-only rows should explain their manager (${detail.reasons.join('/')})`
    )
    expect(detail.save === 0, `read-only viewer saw edit or handover controls (${detail.save})`)

    // ------------------------------------------------ ⑤ staged validation on submit-prod
    // Task 5 made submit-prod require PROD_DEPLOY + a production-family DE before admission.
    // The seeded unit has none, so the error is UNIT_NOT_CONFIGURED (40011) naming PROD_DEPLOY.
    const submit = await submitProd()
    expect(
      submit.body?.code === 40011,
      `submit-prod code (${submit.body?.code} / HTTP ${submit.status})`
    )
    expect(
      (submit.body?.message ?? '').includes('生产部署任务'),
      `submit-prod message (${submit.body?.message})`
    )
    expect(
      Array.isArray(submit.body?.data?.missing) && submit.body.data.missing.includes('PROD_DEPLOY'),
      `submit-prod missing payload (${JSON.stringify(submit.body?.data)})`
    )

    await sleep(250)
    if (errors.length) fails.push(`console errors (${errors.length})`)
    if (fails.length) failures++

    lines.push(
      `matrix-${theme}: rows=${initialRows.length} labels=${labels.join('/')} ` +
        `members=${initialMembers.length} save=${savedMatrix.some((r) => r.role === 'DEV' && r.userId === 'mx-dev-2')} ` +
        `audit=${Boolean(roleAudit)} notices=${noticeFound['mx-dev']}/${noticeFound['mx-dev-2']} ` +
        `conflict=${conflictShown} primaries=${primaries.length} ` +
        `byPerson=${personText.includes('DEMO-MATRIX-SYS')} ` +
        `submit=${submit.body?.code}:${(submit.body?.message ?? '').includes('生产部署任务')} ` +
        `errors=${errors.length}`
    )
    if (fails.length) lines.push('   FAIL ' + fails.join('; '))
    errors.slice(0, 5).forEach((e) => lines.push('   ' + e))
    await page.close()
  }
} catch (e) {
  failures++
  lines.push(`RUN FAILED: ${e.message}`)
} finally {
  try {
    cleanup()
    lines.push('restored: demo matrix rows deleted')
  } catch (e) {
    failures++
    lines.push(`RESTORE FAILED: ${e.message}`)
  }
  if (browser) await browser.close()
}

lines.forEach((line) => console.log(line))
if (failures) {
  console.log(`FAILED (${failures} theme run(s))`)
  process.exit(1)
}
console.log('OK all 职责矩阵 assertions passed')

// Asserts the system workspace (`/subsystems/{id}?section=...`) in a real browser, in both
// themes, against the dev database. `scripts/demo-workspace.sql` seeds two systems (WS-ALPHA /
// WS-BETA), the five probe identities, matrix rows, a release window, an active freeze and one
// DONE release order; the probe's finally block deletes exactly those rows again.
//
// Covered assertions:
//
//   * the top-left system switcher changes URL + page title and preserves `?section=`;
//   * the five sections (概览 / 研发协同源 / 部署单元 / 职责矩阵 / 部署状态) switch via the
//     left menu and each renders its content;
//   * 概览 shows the release window, the active freeze and 最近发布 (publish number + CRID);
//   * capabilities drive the matrix panel:
//       - ws-primary: FULL on PM/DEV_LEAD/OPS_LEAD, SELF on PRIMARY_OPS, no level editor, no
//         window save (read-only hint), and the resources section hides 编辑系统属性;
//       - ws-ops-master: level select + window save are editable;
//       - ws-dev-lead: only PRODUCT/DEV/TEST are editable (DEV_LEAD self, the rest read);
//       - ws-dev: only 移交 on DEV, every other role read;
//       - read-only rows always carry a 维护人 reason;
//   * the 新建系统 button is visible to ws-primary (system:create via OPS) and hidden for
//     ws-other (only a platform DEV role);
//   * 0 console errors.
//
//   node scripts/verify-system-workspace-ui.mjs http://127.0.0.1:5173
//   node scripts/verify-system-workspace-ui.mjs http://127.0.0.1:5173 --shots docs/design/shots
//
// --shots writes workspace-{light,dark}.png and matrix-authority-{light,dark}.png.
//
// Where to run it: ESM resolution needs a package context, so copy this file into an empty
// scratch directory (the task uses %TEMP%\rp-shot-tools) and run it from there. This repository
// copy keeps the seed path relative to the repository root; from the scratch copy set
//   WORKSPACE_SEED=D:/develop/workspace/version-pipeline/scripts/demo-workspace.sql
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

const ALPHA = 96001
const PUBLISH = 'PO-DEMO-WS-ALPHA'
const CRID = 'CR-DEMO-WS-ALPHA'
const FREEZE = 'WS-DEMO-封板'
const SEED = process.env.WORKSPACE_SEED ?? 'scripts/demo-workspace.sql'

/** The exact probe identities seeded by demo-workspace.sql (never a LIKE sweep). */
const PROBE_USERS = ['ws-primary', 'ws-dev-lead', 'ws-ops-master', 'ws-dev', 'ws-other']
const PROBE_USER_LIST = PROBE_USERS.map((id) => `'${id}'`).join(', ')

const SECTIONS = [
  { key: 'overview', label: '概览' },
  { key: 'resources', label: '研发协同源' },
  { key: 'units', label: '部署单元' },
  { key: 'matrix', label: '职责矩阵' },
  { key: 'status', label: '部署状态' }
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

/** Deletes exactly the demo rows; safe when a theme failed half-way. */
function cleanup() {
  runSql(
    'DELETE FROM window_rule WHERE window_id IN ' +
      "(SELECT id FROM release_window WHERE scope = 'SUBSYSTEM' AND scope_id IN (96001, 96101)); " +
      'DELETE FROM window_exception WHERE window_id IN ' +
      "(SELECT id FROM release_window WHERE scope = 'SUBSYSTEM' AND scope_id IN (96001, 96101)); " +
      "DELETE FROM release_window WHERE scope = 'SUBSYSTEM' AND scope_id IN (96001, 96101); " +
      "DELETE FROM audit_log WHERE scope_subsystem_id IN (96001, 96101) " +
      "OR object_id IN ('96001', '96101'); " +
      "DELETE FROM release_order WHERE id = 96011 OR publish_no = 'PO-DEMO-WS-ALPHA'; " +
      'DELETE FROM release_item WHERE id = 96011; ' +
      'DELETE FROM release_task WHERE id = 96010; ' +
      "DELETE FROM freeze_event WHERE id = 96012 OR reason = 'WS-DEMO-封板'; " +
      'DELETE FROM subsystem_role WHERE subsystem_id IN (96001, 96101); ' +
      'DELETE FROM deploy_unit WHERE id IN (96002, 96102); ' +
      'DELETE FROM subsystem WHERE id IN (96001, 96101); ' +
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

async function clickMenuItem(page, label) {
  const clicked = await page.evaluate((label) => {
    const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
    const item = Array.from(document.querySelectorAll('.section-menu .el-menu-item')).find(
      (n) => clean(n.textContent) === label && n.getBoundingClientRect().width > 0
    )
    if (!item) return false
    item.click()
    return true
  }, label)
  if (!clicked) return false
  await sleep(250)
  return true
}

async function waitSection(page, key, timeout = 15000) {
  try {
    await page.waitForFunction(
      (wanted) => new URLSearchParams(window.location.search).get('section') === wanted,
      { timeout, polling: 100 },
      key
    )
    return true
  } catch {
    return false
  }
}

/** Opens the top-left system switcher and clicks the option whose label contains `name`. */
async function switchSystem(page, name) {
  const opened = await page.evaluate(() => {
    const wrapper = document.querySelector('.system-select .el-select__wrapper')
    if (!wrapper) return false
    wrapper.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }))
    wrapper.dispatchEvent(new MouseEvent('mouseup', { bubbles: true }))
    wrapper.dispatchEvent(new MouseEvent('click', { bubbles: true }))
    return true
  })
  if (!opened) return false
  try {
    await page.waitForFunction(
      (wanted) =>
        Array.from(document.querySelectorAll('.el-select-dropdown__item')).some(
          (li) =>
            li.getBoundingClientRect().width > 0 &&
            (li.textContent ?? '').replace(/\s+/g, ' ').includes(wanted)
        ),
      { timeout: 8000, polling: 100 },
      name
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
  }, name)
}

async function pageTitle(page) {
  return flat(await page.evaluate(() => document.querySelector('.page-title')?.textContent))
}

/** Opens the matrix level editor and clicks the option whose exact label is `level`. */
async function selectLevel(page, level) {
  const opened = await page.evaluate(() => {
    const wrapper = document.querySelector('.matrix-level-select .el-select__wrapper')
    if (!wrapper) return false
    wrapper.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }))
    wrapper.dispatchEvent(new MouseEvent('mouseup', { bubbles: true }))
    wrapper.dispatchEvent(new MouseEvent('click', { bubbles: true }))
    return true
  })
  if (!opened) return false
  try {
    await page.waitForFunction(
      (wanted) =>
        Array.from(document.querySelectorAll('.el-select-dropdown__item')).some(
          (li) =>
            li.getBoundingClientRect().width > 0 && (li.textContent ?? '').trim() === wanted
        ),
      { timeout: 8000, polling: 100 },
      level
    )
  } catch {
    return false
  }
  return page.evaluate((wanted) => {
    const item = Array.from(document.querySelectorAll('.el-select-dropdown__item')).find(
      (li) => li.getBoundingClientRect().width > 0 && (li.textContent ?? '').trim() === wanted
    )
    if (!item) return false
    item.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }))
    item.dispatchEvent(new MouseEvent('mouseup', { bubbles: true }))
    item.dispatchEvent(new MouseEvent('click', { bubbles: true }))
    return true
  }, level)
}

/** The level the editor currently displays (select label, not the empty raw input). */
async function shownLevel(page) {
  return page.evaluate(() => {
    const select = document.querySelector('.matrix-level-select')
    if (!select) return ''
    const candidates = [
      select.querySelector('input')?.value,
      select.querySelector('.el-select__selected-item')?.textContent,
      select.querySelector('.el-select__placeholder')?.textContent,
      select.textContent
    ]
    for (const candidate of candidates) {
      const text = (candidate ?? '').replace(/\s+/g, ' ').trim()
      if (text) return text
    }
    return ''
  })
}

/** The persisted level from GET /subsystems/{id} (the level endpoint's own read-back). */
async function persistedLevel() {
  const res = await fetch(`${BASE}/subsystems/${ALPHA}`, { headers: { 'X-User-Id': 'ws-ops-master' } })
  const body = await res.json().catch(() => null)
  if (!res.ok || !body || body.code !== 0) {
    throw new Error(`GET subsystem failed: ${body?.message ?? `HTTP ${res.status}`}`)
  }
  return body.data?.level ?? null
}

/** The matrix panel's rows, config controls and reason texts for the current caller. */
async function matrixState(page) {
  return page.evaluate(() => {
    const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
    const panel = document.querySelector('.matrix-panel')
    const rows = Array.from(panel?.querySelectorAll('.matrix-row') ?? []).map((row) => ({
      code: clean(row.querySelector('.matrix-role .mono')?.textContent),
      label: clean(row.querySelector('.matrix-role-label')?.textContent),
      mode: row.getAttribute('data-mode') ?? '',
      add: Boolean(row.querySelector('.matrix-add')),
      save: Boolean(row.querySelector('.matrix-save')),
      handover: Boolean(row.querySelector('.matrix-handover')),
      reason: clean(row.querySelector('.matrix-readonly-reason')?.textContent)
    }))
    return {
      rows,
      levelSelect: Boolean(panel?.querySelector('.matrix-level-select')),
      levelSave: Boolean(panel?.querySelector('.matrix-level-save')),
      windowSave: Boolean(panel?.querySelector('.matrix-window .window-save')),
      windowReadonly: clean(panel?.querySelector('.matrix-window .window-readonly')?.textContent),
      text: clean(panel?.textContent)
    }
  })
}

function modesOf(state) {
  return Object.fromEntries(state.rows.map((row) => [row.code, row.mode]))
}

function expectModes(expect, state, wanted, label) {
  const actual = modesOf(state)
  for (const [role, mode] of Object.entries(wanted)) {
    expect(actual[role] === mode, `${label}: ${role} mode is ${actual[role]} (expected ${mode})`)
  }
}

function expectOnlyEditable(expect, state, editable, label) {
  const withSave = state.rows.filter((row) => row.save).map((row) => row.code).sort()
  expect(
    JSON.stringify(withSave) === JSON.stringify([...editable].sort()),
    `${label}: editable roles are ${withSave.join('/')} (expected ${[...editable].sort().join('/')})`
  )
}

// ---------------------------------------------------------------------------- main run

let failures = 0
const lines = []
let browser = null
try {
  console.log('seeded: WS-ALPHA 96001 / WS-BETA 96101 + five probe identities')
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
    const fails = []
    const expect = (ok, message) => {
      if (!ok) fails.push(message)
    }

    seed()

    // ------------------------------------------------------- 概览 / workspace overview
    await setUser(page, 'ws-primary')
    await open(page, `/subsystems/${ALPHA}?section=overview`, theme)
    await page.waitForSelector('.overview-grid', { timeout: 20000 })
    try {
      await page.waitForFunction(
        () => {
          const grid = document.querySelector('.overview-grid')
          const text = (grid?.textContent ?? '').replace(/\s+/g, ' ')
          return (
            !text.includes('读取中') &&
            text.includes('最近发布') &&
            document.querySelectorAll('.release-line').length > 0
          )
        },
        { timeout: 20000, polling: 150 }
      )
    } catch {
      // The assertions below report the actual text.
    }
    await sleep(300)
    const overview = await page.evaluate(() => {
      const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
      const grid = document.querySelector('.overview-grid')
      return {
        title: clean(document.querySelector('.page-title')?.textContent),
        text: clean(grid?.textContent),
        releases: Array.from(document.querySelectorAll('.release-line')).map((n) =>
          clean(n.textContent)
        ),
        missing: document.querySelectorAll('.missing-tags .el-tag').length,
        errorAlerts: document.querySelectorAll('.overview-grid .el-alert--error').length
      }
    })
    const lifecycle = await page.evaluate(() => {
      const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
      return {
        badge: clean(document.querySelector('.head-badge .status')?.textContent),
        actions: Array.from(document.querySelectorAll('.page-actions button'))
          .filter((b) => b.getBoundingClientRect().width > 0)
          .map((b) => clean(b.textContent))
      }
    })
    expect(overview.title.includes('WS-ALPHA'), `the overview title (${overview.title})`)
    expect(overview.text.includes('发版窗口'), 'the overview does not render 发版窗口')
    // A configured, enabled window renders one of the two check verdicts; the absence of
    // 「未配置」 alone would pass even for an unreadable/disabled window.
    expect(
      overview.text.includes('窗口内 · 免审批') ||
        overview.text.includes('窗口外 · 需运维部门经理审批'),
      `the seeded release window was not rendered as configured (${overview.text.slice(0, 200)})`
    )
    expect(
      !overview.text.includes('未配置（视为窗口外）') &&
        !overview.text.includes('限制已关闭（视为窗口内）'),
      `the seeded release window is unconfigured or disabled (${overview.text.slice(0, 200)})`
    )
    expect(
      overview.errorAlerts === 0,
      `the overview rendered ${overview.errorAlerts} error alert(s) (${overview.text.slice(0, 200)})`
    )
    expect(
      overview.text.includes(FREEZE),
      `the active freeze is missing from 生效封板 (${overview.text.slice(0, 200)})`
    )
    expect(
      overview.releases.some((row) => row.includes(PUBLISH) && row.includes(CRID)),
      `最近发布 misses ${PUBLISH}/${CRID} (${overview.releases.join(' | ')})`
    )
    // The 矩阵缺位 / 九角色齐全 block is gone; the lifecycle badge and capability-driven actions
    // replace it (WS-ALPHA is ONLINE, and ws-primary is not its OPS_MASTER, so neither lifecycle
    // action shows for this caller; ws-ops-master's 下线 is asserted below).
    expect(!overview.text.includes('矩阵缺位'), `概览 still renders 矩阵缺位 (${overview.text.slice(0, 200)})`)
    expect(overview.missing === 0, `矩阵缺位 tags (${overview.missing}, expected none)`)
    expect(lifecycle.badge.includes('已上线'), `the lifecycle badge (${lifecycle.badge})`)
    expect(
      !lifecycle.actions.includes('上线'),
      `ws-primary must not see 上线 on an ONLINE system (${lifecycle.actions.join('/')})`
    )
    expect(
      !lifecycle.actions.includes('下线'),
      `ws-primary must not see 下线 (not OPS_MASTER) (${lifecycle.actions.join('/')})`
    )
    expect(
      !lifecycle.actions.includes('编辑'),
      `ws-primary cannot edit base info; 编辑 must be absent (${lifecycle.actions.join('/')})`
    )

    if (SHOTS) {
      await page.screenshot({ path: join(SHOTS, `workspace-${theme}.png`) })
    }

    // ------------------------------------------------------- five sections switch
    await open(page, `/subsystems/${ALPHA}?section=overview`, theme)
    await page.waitForSelector('.section-menu', { timeout: 20000 })
    const sectionOk = {}
    for (const section of SECTIONS) {
      sectionOk[section.key] =
        (await clickMenuItem(page, section.label)) && (await waitSection(page, section.key))
      if (section.key === 'overview') {
        await page.waitForSelector('.overview-grid', { timeout: 15000 })
      } else if (section.key === 'resources') {
        await page.waitForSelector('.coding-override', { timeout: 15000 })
      } else if (section.key === 'units' || section.key === 'status') {
        await page.waitForSelector('.section-body .el-table__row', { timeout: 15000 })
      } else if (section.key === 'matrix') {
        await page.waitForSelector('.matrix-panel .matrix-row', { timeout: 15000 })
      }
      await sleep(250)
      sectionOk[section.key] =
        sectionOk[section.key] &&
        (await page.evaluate((key) => new URLSearchParams(location.search).get('section') === key, section.key))
    }
    const activeMenu = flat(
      await page.evaluate(() => document.querySelector('.section-menu .el-menu-item.is-active')?.textContent)
    )
    expect(
      SECTIONS.every((section) => sectionOk[section.key]),
      `section switches (${JSON.stringify(sectionOk)})`
    )
    expect(activeMenu === '部署状态', `the active section menu is ${activeMenu}`)
    const statusText = flat(await page.evaluate(() => document.querySelector('.workspace-main')?.textContent))
    expect(statusText.includes('ws-alpha-api'), `部署状态 misses the unit row (${statusText.slice(0, 160)})`)

    // ------------------------------------------------------- system switcher keeps the section
    await open(page, `/subsystems/${ALPHA}?section=units`, theme)
    await page.waitForSelector('.section-menu', { timeout: 20000 })
    await page.waitForSelector('.section-body .el-table__row', { timeout: 20000 })
    const switched = await switchSystem(page, 'WS-BETA')
    try {
      await page.waitForFunction(
        () =>
          window.location.pathname === '/subsystems/96101' &&
          new URLSearchParams(window.location.search).get('section') === 'units',
        { timeout: 15000, polling: 100 }
      )
    } catch {
      // The URL assertion below reports the actual location.
    }
    try {
      await page.waitForFunction(
        () => (document.querySelector('.page-title')?.textContent ?? '').includes('WS-BETA'),
        { timeout: 15000, polling: 100 }
      )
    } catch {
      // The assertion below reports the actual title.
    }
    await sleep(400)
    const afterSwitch = {
      title: await pageTitle(page),
      url: page.url(),
      active: flat(
        await page.evaluate(() => document.querySelector('.section-menu .el-menu-item.is-active')?.textContent)
      )
    }
    expect(switched, 'the system switcher did not offer WS-BETA')
    expect(
      afterSwitch.url.includes('/subsystems/96101') &&
        afterSwitch.url.includes('section=units'),
      `switching the system changed URL to ${afterSwitch.url} (expected /subsystems/96101?section=units)`
    )
    expect(afterSwitch.title.includes('WS-BETA'), `switching the system title (${afterSwitch.title})`)
    expect(afterSwitch.active === '部署单元', `the section after switching is ${afterSwitch.active}`)

    // ------------------------------------------------------- ws-primary authority
    await open(page, `/subsystems/${ALPHA}?section=matrix`, theme)
    await page.waitForSelector('.matrix-panel .matrix-row', { timeout: 20000 })
    await sleep(400)
    const primary = await matrixState(page)
    expect(primary.rows.length === 9, `ws-primary sees ${primary.rows.length} role rows`)
    expectModes(
      expect,
      primary,
      {
        PM: 'full',
        DEV_LEAD: 'full',
        OPS_LEAD: 'full',
        PRIMARY_OPS: 'self',
        PRODUCT: 'read',
        DEV: 'read',
        TEST: 'read',
        OPS_MASTER: 'read',
        BACKUP_OPS: 'read'
      },
      'ws-primary'
    )
    expectOnlyEditable(expect, primary, ['PM', 'DEV_LEAD', 'OPS_LEAD'], 'ws-primary')
    expect(!primary.levelSelect, 'ws-primary must not see the level editor')
    expect(!primary.levelSave, 'ws-primary must not see the level save button')
    expect(!primary.windowSave, 'ws-primary must not see the window save button')
    expect(
      primary.windowReadonly.includes('只读') && primary.windowReadonly.includes('window:manage'),
      `ws-primary window read-only hint (${primary.windowReadonly})`
    )
    const productReason = primary.rows.find((row) => row.code === 'PRODUCT')?.reason ?? ''
    expect(
      productReason.includes('需要研发负责人维护'),
      `ws-primary PRODUCT read-only reason (${productReason})`
    )
    const primaryHandover = primary.rows.find((row) => row.code === 'PRIMARY_OPS')?.handover
    expect(primaryHandover, 'ws-primary should be able to hand over its own 主运维 role')

    await open(page, `/subsystems/${ALPHA}?section=resources`, theme)
    await page.waitForSelector('.coding-override', { timeout: 20000 })
    await sleep(300)
    const canEditBase = await page.evaluate(() => {
      const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
      return Array.from(document.querySelectorAll('button')).some(
        (b) => clean(b.textContent) === '编辑系统属性' && b.getBoundingClientRect().width > 0
      )
    })
    expect(
      !canEditBase,
      'ws-primary must NOT see 编辑系统属性 (base info is OPS_MASTER only)'
    )

    // ------------------------------------------------------- ws-ops-master: level + window
    await setUser(page, 'ws-ops-master')
    await open(page, `/subsystems/${ALPHA}?section=matrix`, theme)
    await page.waitForSelector('.matrix-panel .matrix-row', { timeout: 20000 })
    await page.waitForSelector('.matrix-level-select', { timeout: 15000 })
    await sleep(300)
    const opsMasterActions = await page.evaluate(() => {
      const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
      return Array.from(document.querySelectorAll('.page-actions button'))
        .filter((b) => b.getBoundingClientRect().width > 0)
        .map((b) => clean(b.textContent))
    })
    expect(
      opsMasterActions.includes('下线'),
      `ws-ops-master should see 下线 on the ONLINE system (${opsMasterActions.join('/')})`
    )
    expect(
      opsMasterActions.includes('编辑'),
      `ws-ops-master should see 编辑 (OPS_MASTER) (${opsMasterActions.join('/')})`
    )
    expect(
      !opsMasterActions.includes('上线'),
      `ws-ops-master must not see 上线 on an ONLINE system (${opsMasterActions.join('/')})`
    )
    const opsMaster = await matrixState(page)
    expect(opsMaster.levelSelect, 'ws-ops-master must see the level editor')
    expect(opsMaster.levelSave, 'ws-ops-master must see the level save button')
    expect(opsMaster.windowSave, 'ws-ops-master must see the window save button')
    expect(opsMaster.windowReadonly === '', `ws-ops-master window readonly hint (${opsMaster.windowReadonly})`)
    expectModes(
      expect,
      opsMaster,
      {
        OPS_MASTER: 'full',
        PRIMARY_OPS: 'full',
        BACKUP_OPS: 'full',
        OPS_LEAD: 'self',
        PM: 'read',
        PRODUCT: 'read',
        DEV_LEAD: 'read',
        DEV: 'read',
        TEST: 'read'
      },
      'ws-ops-master'
    )

    if (SHOTS) {
      await page.evaluate(() => {
        document.querySelector('.matrix-panel')?.scrollIntoView({ block: 'start' })
      })
      await sleep(350)
      await page.screenshot({ path: join(SHOTS, `matrix-authority-${theme}.png`) })
    }

    // ------------------------------------------- level editor round-trip (L2 → L3 → L2)
    // Presence of the controls is not enough: change the level, save through the UI, reload the
    // section and assert the persisted value (the seed puts WS-ALPHA on L2), then restore it so a
    // re-run starts from the same state even if the probe dies before its finally block.
    let levelRoundTrip = false
    try {
      await page.waitForFunction(
        () => (document.querySelector('.matrix-level-select')?.textContent ?? '').includes('L2'),
        { timeout: 15000, polling: 100 }
      )
    } catch {
      // The initial-value assertion below reports the actual value.
    }
    expect(
      (await shownLevel(page)) === 'L2',
      `the seeded level should load as L2 (${await shownLevel(page)})`
    )
    expect(await selectLevel(page, 'L3'), 'could not pick L3 in the level editor')
    await sleep(250)
    await page.click('.matrix-level-save')
    expect(await waitMessage(page, '系统级别已保存'), 'the level save toast is missing')
    await sleep(500)
    expect(
      (await persistedLevel()) === 'L3',
      `the level change was not persisted (API level ${await persistedLevel()})`
    )
    await open(page, `/subsystems/${ALPHA}?section=matrix`, theme)
    await page.waitForSelector('.matrix-level-select', { timeout: 20000 })
    try {
      await page.waitForFunction(
        () => (document.querySelector('.matrix-level-select')?.textContent ?? '').includes('L3'),
        { timeout: 15000, polling: 100 }
      )
    } catch {
      // The reload assertion below reports the actual value.
    }
    expect(
      (await shownLevel(page)) === 'L3',
      `the level editor did not show the persisted L3 after reload (${await shownLevel(page)})`
    )
    expect(await selectLevel(page, 'L2'), 'could not restore L2 in the level editor')
    await sleep(250)
    await page.click('.matrix-level-save')
    expect(await waitMessage(page, '系统级别已保存'), 'the level restore toast is missing')
    await sleep(500)
    expect(
      (await persistedLevel()) === 'L2',
      `the level restore did not persist L2 (API level ${await persistedLevel()})`
    )
    levelRoundTrip = true

    // ------------------------------------------------------- ws-dev-lead: product/dev/test
    await setUser(page, 'ws-dev-lead')
    await open(page, `/subsystems/${ALPHA}?section=matrix`, theme)
    await page.waitForSelector('.matrix-panel .matrix-row', { timeout: 20000 })
    await sleep(300)
    const devLead = await matrixState(page)
    expectOnlyEditable(expect, devLead, ['PRODUCT', 'DEV', 'TEST'], 'ws-dev-lead')
    expectModes(
      expect,
      devLead,
      {
        PRODUCT: 'full',
        DEV: 'full',
        TEST: 'full',
        DEV_LEAD: 'self',
        PM: 'read',
        OPS_LEAD: 'read',
        OPS_MASTER: 'read',
        PRIMARY_OPS: 'read',
        BACKUP_OPS: 'read'
      },
      'ws-dev-lead'
    )
    expect(!devLead.levelSelect, 'ws-dev-lead must not see the level editor')
    expect(!devLead.windowSave, 'ws-dev-lead must not see the window save button')
    const pmReason = devLead.rows.find((row) => row.code === 'PM')?.reason ?? ''
    expect(pmReason.includes('需要主运维维护'), `ws-dev-lead PM read-only reason (${pmReason})`)

    // ------------------------------------------------------- ws-dev: only 移交 on DEV
    await setUser(page, 'ws-dev')
    await open(page, `/subsystems/${ALPHA}?section=matrix`, theme)
    await page.waitForSelector('.matrix-panel .matrix-row', { timeout: 20000 })
    await sleep(300)
    const dev = await matrixState(page)
    expectModes(
      expect,
      dev,
      {
        DEV: 'self',
        PM: 'read',
        PRODUCT: 'read',
        DEV_LEAD: 'read',
        TEST: 'read',
        OPS_LEAD: 'read',
        OPS_MASTER: 'read',
        PRIMARY_OPS: 'read',
        BACKUP_OPS: 'read'
      },
      'ws-dev'
    )
    const handovers = dev.rows.filter((row) => row.handover).map((row) => row.code)
    expect(
      JSON.stringify(handovers) === JSON.stringify(['DEV']),
      `ws-dev handover rows (${handovers.join('/')})`
    )
    expect(
      dev.rows.every((row) => !row.add && !row.save),
      'ws-dev must not see add or save controls'
    )
    const devReasons = dev.rows.filter((row) => row.mode === 'read').map((row) => row.reason)
    expect(
      devReasons.length === 8 && devReasons.every((text) => text.includes('维护')),
      `ws-dev read-only rows lack a manager reason (${devReasons.join('/')})`
    )

    // ------------------------------------------------------- create-system visibility
    await setUser(page, 'ws-primary')
    await open(page, '/subsystems', theme)
    await page.waitForSelector('.el-table__row', { timeout: 20000 })
    await sleep(300)
    const primaryCreate = await page.evaluate(() => {
      const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
      return Array.from(document.querySelectorAll('button')).some(
        (b) => clean(b.textContent) === '新建系统' && b.getBoundingClientRect().width > 0
      )
    })
    expect(primaryCreate, 'ws-primary (OPS) should see 新建系统')

    await setUser(page, 'ws-other')
    await open(page, '/subsystems', theme)
    await page.waitForSelector('.el-table__row', { timeout: 20000 })
    await sleep(300)
    const other = await page.evaluate(() => {
      const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
      return {
        create: Array.from(document.querySelectorAll('button')).some(
          (b) => clean(b.textContent) === '新建系统' && b.getBoundingClientRect().width > 0
        ),
        list: clean(document.body.textContent).includes('WS-ALPHA')
      }
    })
    expect(!other.create, 'ws-other (DEV only) must not see 新建系统')
    expect(other.list, 'the system list should still show the seeded WS-ALPHA row')

    await sleep(250)
    if (errors.length) fails.push(`console errors (${errors.length})`)
    if (fails.length) failures++

    lines.push(
      `workspace-${theme}: title=${overview.title} sections=${SECTIONS.every((s) => sectionOk[s.key])} ` +
        `switch=${afterSwitch.title}/units overview=${overview.releases.length} ` +
        `freeze=${overview.text.includes(FREEZE)} primary=${JSON.stringify(modesOf(primary))} ` +
        `opsMaster=${opsMaster.levelSelect}/${opsMaster.windowSave}/${levelRoundTrip} ` +
        `devLead=${JSON.stringify(modesOf(devLead))} dev=${JSON.stringify(modesOf(dev))} ` +
        `create=${primaryCreate}/${other.create} errors=${errors.length}`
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
    lines.push('restored: demo workspace rows deleted')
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
console.log('OK all system-workspace assertions passed')

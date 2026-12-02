// Asserts the two-level 发版窗口 delivery after the unit-window editor moved into the duty
// matrix, in a real browser, in both themes, against the dev database. `scripts/demo-window.sql`
// seeds system 93001 with a Tuesday 22:00-23:00 window and unit 93002 without an override; the
// probe's finally block deletes those rows again.
//
// Covered assertions:
//
//   * the unit detail has NO 发版窗口 panel (the old unit WindowPanel is gone);
//   * the system's 职责矩阵 shows the 部署单元窗口 list; unit 93002 inherits the system window
//     (来源 继承系统, effective summary shows 周二 22:00-23:00);
//   * the matrix drawer edits the UNIT window: adding Wednesday 10:00-11:00 and saving writes
//     scope=UNIT / inherited=false, the list switches to 单元覆盖, and the page's effective
//     summary switches to 本单元窗口;
//   * the window试算 in the drawer puts Wednesday 10:30 inside and Tuesday 22:30 outside —
//     proving the override shadows the system window;
//   * a user without window:manage sees the matrix unit-window list with no 配置 action and the
//     shared panel read-only (no save/add buttons, the 只读 hint names window:manage);
//   * a user with window:manage saves a Thursday 09:00-10:00 rule on the SUBSYSTEM window from
//     the matrix section (light theme) and the API reads it back;
//   * 0 console errors.
//
// The browser runs with an emulated Asia/Shanghai timezone so the checks do not depend on the
// machine clock's zone.
//
//   node scripts/verify-window-ui.mjs http://127.0.0.1:5173
//   node scripts/verify-window-ui.mjs http://127.0.0.1:5173 --shots docs/design/shots
//
// --shots writes window-unit-{light,dark}.png.
//
// Where to run it: ESM resolution needs a package context, so copy this file into an empty
// scratch directory (the task uses %TEMP%\rp-shot-tools) and run it from there. This repository
// copy keeps the seed path relative to the repository root; from the scratch copy set
//   WINDOW_SEED=D:/develop/workspace/version-pipeline/scripts/demo-window.sql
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

const ADMIN = 'dev'
// V39: window:manage comes from the duty matrix's OPS_MASTER. The seed binds this account to
// the probe subsystem/unit.
const WRITER = 'probe-ops-master'
const READONLY_USER = 'window-viewer'
const SUBSYSTEM = 93001
const UNIT = 93002
const SEED = process.env.WINDOW_SEED ?? 'scripts/demo-window.sql'

const WEDNESDAY_INSIDE = '2026-12-02 10:30'
const TUESDAY_OUTSIDE = '2026-12-01 22:30'

const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
const appendTheme = (path, theme) => `${path}${path.includes('?') ? '&' : '?'}theme=${theme}`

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

/** Drops the probe unit's override so every theme starts from the inherited system window. */
function resetUnitOverride() {
  runSql(
    "DELETE FROM window_rule WHERE window_id IN " +
      "(SELECT id FROM release_window WHERE scope = 'UNIT' AND scope_id = " + UNIT + "); " +
      "DELETE FROM window_exception WHERE window_id IN " +
      "(SELECT id FROM release_window WHERE scope = 'UNIT' AND scope_id = " + UNIT + "); " +
      "DELETE FROM release_window WHERE scope = 'UNIT' AND scope_id = " + UNIT + ";",
    'unit override reset'
  )
}

function cleanup() {
  runSql(
    "DELETE FROM window_rule WHERE window_id IN " +
      "(SELECT id FROM release_window WHERE (scope = 'SUBSYSTEM' AND scope_id = " + SUBSYSTEM +
      ") OR (scope = 'UNIT' AND scope_id = " + UNIT + ")); " +
      "DELETE FROM window_exception WHERE window_id IN " +
      "(SELECT id FROM release_window WHERE (scope = 'SUBSYSTEM' AND scope_id = " + SUBSYSTEM +
      ") OR (scope = 'UNIT' AND scope_id = " + UNIT + ")); " +
      "DELETE FROM release_window WHERE (scope = 'SUBSYSTEM' AND scope_id = " + SUBSYSTEM +
      ") OR (scope = 'UNIT' AND scope_id = " + UNIT + "); " +
      "DELETE FROM audit_log WHERE scope_unit_id = " + UNIT + " OR scope_subsystem_id = " +
      SUBSYSTEM + " OR object_id IN ('" + UNIT + "', '" + SUBSYSTEM + "'); " +
      "DELETE FROM deploy_unit WHERE id = " + UNIT + "; " +
      "DELETE FROM subsystem WHERE id = " + SUBSYSTEM + "; " +
      "DELETE FROM subsystem_role WHERE subsystem_id = " + SUBSYSTEM + "; " +
      "DELETE FROM user_role WHERE user_id = 'window-viewer'; " +
      "DELETE FROM user_scope WHERE user_id = 'window-viewer'; " +
      "DELETE FROM app_user WHERE id = 'window-viewer'; " +
      "DELETE FROM app_user WHERE id = 'probe-ops-master';",
    'cleanup'
  )
}

async function fetchJson(path) {
  const res = await fetch(`${BASE}${path}`, { headers: { 'X-User-Id': ADMIN } })
  const body = await res.json().catch(() => null)
  if (!res.ok || !body || body.code !== 0) {
    throw new Error(`GET ${path} failed: ${body?.message ?? `HTTP ${res.status}`}`)
  }
  return body.data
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

/** Clicks a visible button by exact text inside `rootSelector` (default: whole document). */
async function clickButton(page, text, rootSelector = 'body') {
  return page.evaluate((text, rootSelector) => {
    const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
    const root = document.querySelector(rootSelector)
    const button = Array.from(root?.querySelectorAll('button') ?? []).find(
      (b) => clean(b.textContent) === text && b.getBoundingClientRect().width > 0
    )
    if (!button) return false
    button.click()
    return true
  }, text, rootSelector)
}

const UNIT_PANEL = '.el-drawer .window-panel[data-scope="UNIT"]'

async function panelText(page, selector) {
  return page.evaluate((selector) => {
    const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
    return clean(document.querySelector(selector)?.textContent)
  }, selector)
}

async function effectiveText(page, selector) {
  return page.evaluate((selector) => {
    const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
    return clean(document.querySelector(`${selector} .window-effective-text`)?.textContent)
  }, selector)
}

/** Opens the weekday select of the last rule row inside the panel. */
async function openLastRuleDay(page, panelSelector) {
  return page.evaluate((panelSelector) => {
    const rows = Array.from(document.querySelectorAll(`${panelSelector} .window-rule-row`))
    const wrapper = rows[rows.length - 1]?.querySelector('.window-rule-day .el-select__wrapper')
    if (!wrapper) return false
    wrapper.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }))
    wrapper.dispatchEvent(new MouseEvent('mouseup', { bubbles: true }))
    wrapper.dispatchEvent(new MouseEvent('click', { bubbles: true }))
    return true
  }, panelSelector)
}

async function clickSelectOption(page, text, mode = 'exact') {
  return page.evaluate((text, mode) => {
    const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
    const item = Array.from(document.querySelectorAll('.el-select-dropdown__item')).find((li) => {
      if (li.getBoundingClientRect().width <= 0) return false
      const label = clean(li.textContent)
      return mode === 'exact' ? label === text : label.startsWith(text)
    })
    if (!item) return false
    item.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }))
    item.dispatchEvent(new MouseEvent('mouseup', { bubbles: true }))
    item.dispatchEvent(new MouseEvent('click', { bubbles: true }))
    return true
  }, text, mode)
}

/** Types into the last matching input inside the panel, committing with Enter. */
async function typeIntoLast(page, selector, value) {
  for (let attempt = 0; attempt < 3; attempt += 1) {
    const handles = await page.$$(selector)
    const handle = handles[handles.length - 1]
    if (!handle) return false
    await handle.click({ clickCount: 3 })
    await page.keyboard.down('Control')
    await page.keyboard.press('KeyA')
    await page.keyboard.up('Control')
    await page.keyboard.type(value)
    await page.keyboard.press('Enter')
    await sleep(300)
    // Element Plus keeps the time-picker popper open after Enter; Tab commits the value and
    // moves focus on, so the next click reaches the following input instead of only dismissing
    // the popper (Escape would close the whole drawer).
    await page.keyboard.press('Tab')
    await sleep(200)
    const actual = await page.evaluate((selector) => {
      const inputs = document.querySelectorAll(selector)
      return inputs[inputs.length - 1]?.value ?? ''
    }, selector)
    if (actual === value) return true
  }
  return false
}

async function setCheckTime(page, panelSelector, value) {
  const handles = await page.$$(`${panelSelector} .window-check-input input`)
  const handle = handles[0]
  if (!handle) return false
  await handle.click({ clickCount: 3 })
  await page.keyboard.down('Control')
  await page.keyboard.press('KeyA')
  await page.keyboard.up('Control')
  await page.keyboard.type(value)
  await page.keyboard.press('Enter')
  await sleep(250)
  const clicked = await page.evaluate((panelSelector) => {
    const button = document.querySelector(`${panelSelector} .window-check-run`)
    if (!button) return false
    button.click()
    return true
  }, panelSelector)
  return clicked
}

async function waitCheckResult(page, panelSelector, text, timeout = 10000) {
  try {
    await page.waitForFunction(
      (panelSelector, wanted) => {
        const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
        const result = document.querySelector(`${panelSelector} .window-check-result`)
        return result && result.getBoundingClientRect().width > 0 &&
          clean(result.textContent).includes(wanted)
      },
      { timeout, polling: 100 },
      panelSelector,
      text
    )
    return true
  } catch {
    return false
  }
}

async function closeDrawer(page) {
  return page.evaluate(() => {
    const close = Array.from(document.querySelectorAll('.el-drawer__close-btn')).find(
      (n) => n.getBoundingClientRect().width > 0
    )
    if (!close) return false
    close.click()
    return true
  })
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
  console.log('seeded: DEMO-WINDOW-SYS (Tuesday 22:00-23:00) + unit without override + read-only user')

  for (const theme of ['light', 'dark']) {
    const page = await browser.newPage()
    await page.emulateTimezone('Asia/Shanghai')
    await page.setViewport({ width: 1440, height: 900 })
    const errors = []
    page.on('console', (m) => m.type() === 'error' && errors.push(m.text()))
    page.on('pageerror', (e) => errors.push(e.message))
    const fails = []
    const expect = (ok, message) => {
      if (!ok) fails.push(message)
    }

    seed()
    resetUnitOverride()
    await setUser(page, WRITER)

    // ------------------------------------ the workspace matrix saves the SUBSYSTEM window
    // Runs once (light) so the light run writes the Thursday 09:00-10:00 rule and the dark run
    // then reads both the seeded Tuesday rule and that Thursday rule; the finally-block cleanup
    // removes the whole probe window either way.
    let systemSaved = null
    if (theme === 'light') {
      await open(page, `/subsystems/${SUBSYSTEM}?section=matrix`, theme)
      await page.waitForSelector('.matrix-window.window-panel', { timeout: 20000 })
      const addedSystem = await clickButton(page, '加一条规则', '.matrix-window.window-panel')
      await sleep(300)
      const openedSystemDay = await openLastRuleDay(page, '.matrix-window.window-panel')
      await sleep(350)
      const pickedSystemDay = await clickSelectOption(page, '周四', 'exact')
      await sleep(250)
      const startTypedSystem = await typeIntoLast(
        page, '.matrix-window.window-panel .window-rule-start input', '09:00'
      )
      const endTypedSystem = await typeIntoLast(
        page, '.matrix-window.window-panel .window-rule-end input', '10:00'
      )
      await sleep(250)
      const systemClicked = await page.evaluate(() => {
        const button = document.querySelector('.matrix-window .window-save')
        if (!button) return false
        button.click()
        return true
      })
      const systemToast = systemClicked ? await waitMessage(page, '已保存') : false
      await sleep(500)
      try {
        systemSaved = await fetchJson(`/api/v1/windows?subsystemId=${SUBSYSTEM}`)
      } catch {
        systemSaved = null
      }
      const thursday = systemSaved?.rules?.find((rule) => rule.dayOfWeek === 4)
      expect(
        addedSystem && openedSystemDay && pickedSystemDay && startTypedSystem && endTypedSystem &&
          systemClicked && systemToast && systemSaved?.scope === 'SUBSYSTEM' &&
          String(thursday?.start).startsWith('09:00') && String(thursday?.end).startsWith('10:00'),
        `could not save the SUBSYSTEM window through the UI ` +
          `(add=${addedSystem} day=${openedSystemDay}/${pickedSystemDay} ` +
          `start=${startTypedSystem} end=${endTypedSystem} save=${systemClicked} ` +
          `toast=${systemToast} scope=${systemSaved?.scope} thursday=${JSON.stringify(thursday)})`
      )
    }

    // ------------------------------------ the unit page no longer carries a window panel
    await open(page, `/units/${UNIT}?tab=overview`, theme)
    await page.waitForSelector('.unit-tabs', { timeout: 20000 })
    await sleep(400)
    const unitPage = await page.evaluate(() => ({
      panels: document.querySelectorAll('.window-panel').length,
      text: (document.body.innerText ?? '').replace(/\s+/g, ' ').trim()
    }))
    expect(unitPage.panels === 0, `the unit detail still renders a WindowPanel (${unitPage.panels})`)
    expect(
      !unitPage.text.includes('发版窗口'),
      `the unit detail still mentions 发版窗口 (${unitPage.text.slice(0, 160)})`
    )

    // ------------------------------------ the matrix lists the unit as inheriting
    await open(page, `/subsystems/${SUBSYSTEM}?section=matrix`, theme)
    await page.waitForSelector('.matrix-unit-windows', { timeout: 20000 })
    await page.waitForFunction(
      () => Array.from(document.querySelectorAll('.matrix-unit-windows .el-table__row')).some(
        (row) => (row.textContent ?? '').includes('demo-window-api')
      ),
      { timeout: 15000, polling: 100 }
    )
    await sleep(400)
    const inheritedRow = await page.evaluate(() => {
      const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
      const row = Array.from(document.querySelectorAll('.matrix-unit-windows .el-table__row')).find(
        (r) => clean(r.textContent).includes('demo-window-api')
      )
      return clean(row?.textContent)
    })
    expect(inheritedRow.includes('继承系统'), `the unit row should inherit (${inheritedRow})`)
    expect(
      inheritedRow.includes('周二') && inheritedRow.includes('22:00') && inheritedRow.includes('23:00'),
      `the inherited effective window (${inheritedRow})`
    )

    if (SHOTS) {
      await page.evaluate(() => {
        document.querySelector('.matrix-unit-windows')?.scrollIntoView({ block: 'start' })
      })
      await sleep(350)
      await page.screenshot({ path: join(SHOTS, `window-unit-${theme}.png`) })
    }

    // ------------------------------------ the drawer edits the UNIT window
    const openedDrawer = await page.evaluate(() => {
      const button = document.querySelector('.matrix-unit-windows .matrix-unit-window-edit')
      if (!button) return false
      button.click()
      return true
    })
    expect(openedDrawer, 'the 配置 action was not found in the unit-window list')
    await page.waitForSelector(UNIT_PANEL, { timeout: 15000 })
    await sleep(500)
    const subtitleBefore = await panelText(page, `${UNIT_PANEL} .panel-head`)
    const effectiveBefore = await effectiveText(page, UNIT_PANEL)
    expect(
      subtitleBefore.includes('未设置 · 沿用所属系统窗口'),
      `the unit panel should start inherited (${subtitleBefore})`
    )
    expect(
      effectiveBefore.includes('周二') && effectiveBefore.includes('22:00') &&
        effectiveBefore.includes('23:00'),
      `the effective window should show the inherited Tuesday rule (${effectiveBefore})`
    )
    expect(
      effectiveBefore.includes('系统 #' + SUBSYSTEM),
      `the effective window should name the source system (${effectiveBefore})`
    )

    const added = await clickButton(page, '加一条规则', UNIT_PANEL)
    await sleep(300)
    const dayOpened = await openLastRuleDay(page, UNIT_PANEL)
    await sleep(350)
    const dayPicked = await clickSelectOption(page, '周三', 'exact')
    await sleep(250)
    const startTyped = await typeIntoLast(page, `${UNIT_PANEL} .window-rule-start input`, '10:00')
    const endTyped = await typeIntoLast(page, `${UNIT_PANEL} .window-rule-end input`, '11:00')
    await sleep(250)
    const saved = await clickButton(page, '保存窗口', UNIT_PANEL)
    const toast = saved ? await waitMessage(page, '已保存') : false
    await sleep(600)
    let unitWindow = null
    try {
      unitWindow = await fetchJson(`/api/v1/windows/unit/${UNIT}`)
    } catch {
      unitWindow = null
    }
    const savedRule = unitWindow?.rules?.[0]
    expect(
      added && dayOpened && dayPicked && startTyped && endTyped && saved && toast,
      `could not add and save the Wednesday rule through the UI ` +
        `(add=${added} day=${dayOpened}/${dayPicked} start=${startTyped} end=${endTyped} save=${saved} toast=${toast})`
    )
    expect(unitWindow?.scope === 'UNIT', `the API scope after saving (${unitWindow?.scope})`)
    expect(unitWindow?.scopeId === UNIT, `the API scopeId after saving (${unitWindow?.scopeId})`)
    expect(unitWindow?.inherited === false, 'the saved override must not be inherited')
    expect(
      savedRule?.dayOfWeek === 3 && String(savedRule?.start).startsWith('10:00') &&
        String(savedRule?.end).startsWith('11:00'),
      `the saved rule is ${JSON.stringify(savedRule)} (expected Wednesday 10:00-11:00)`
    )
    const effectiveAfter = await effectiveText(page, UNIT_PANEL)
    expect(
      effectiveAfter.includes('本单元窗口') && effectiveAfter.includes('周三') &&
        effectiveAfter.includes('10:00'),
      `the panel should switch to the unit override (${effectiveAfter})`
    )

    // ------------------------------------ the override shadows the system window
    const insideSet = await setCheckTime(page, UNIT_PANEL, WEDNESDAY_INSIDE)
    const insideOk = await waitCheckResult(page, UNIT_PANEL, '窗口内 · 免审批')
    const insideText = await panelText(page, `${UNIT_PANEL} .window-check-result`)
    expect(insideSet && insideOk, `Wednesday 10:30 should be inside the override (${insideText})`)

    const outsideSet = await setCheckTime(page, UNIT_PANEL, TUESDAY_OUTSIDE)
    const outsideOk = await waitCheckResult(
      page, UNIT_PANEL, '窗口外 · 需运维部门经理（OPS_LEAD）审批'
    )
    const outsideText = await panelText(page, `${UNIT_PANEL} .window-check-result`)
    expect(
      outsideSet && outsideOk,
      `Tuesday 22:30 should be outside (the override hides the system rule) (${outsideText})`
    )

    expect(await closeDrawer(page), 'the drawer close button was not found')
    await sleep(500)

    // ------------------------------------ the list now reports the override
    await page.waitForFunction(
      () => Array.from(document.querySelectorAll('.matrix-unit-windows .el-table__row')).some(
        (row) => (row.textContent ?? '').includes('单元覆盖')
      ),
      { timeout: 15000, polling: 100 }
    )
    const overrideRow = await page.evaluate(() => {
      const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
      const row = Array.from(document.querySelectorAll('.matrix-unit-windows .el-table__row')).find(
        (r) => clean(r.textContent).includes('demo-window-api')
      )
      return clean(row?.textContent)
    })

    // ------------------------------------ a non-manager sees everything read-only
    await setUser(page, READONLY_USER)
    await open(page, `/subsystems/${SUBSYSTEM}?section=matrix`, theme)
    await page.waitForSelector('.matrix-unit-windows', { timeout: 20000 })
    await sleep(500)
    const readonly = await page.evaluate(() => {
      const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
      const panel = document.querySelector('.matrix-window.window-panel')
      return {
        unitEdit: document.querySelectorAll('.matrix-unit-windows .matrix-unit-window-edit').length,
        panelSave: panel?.querySelectorAll('.window-save').length ?? 0,
        addRule: panel?.querySelectorAll('.window-add-rule').length ?? 0,
        text: clean(panel?.textContent).slice(0, 400)
      }
    })
    expect(readonly.unitEdit === 0, 'a non-manager must not see the unit-window 配置 action')
    expect(readonly.panelSave === 0, 'a non-manager should not see the save button')
    expect(readonly.addRule === 0, 'a non-manager should not see the add-rule button')
    expect(
      readonly.text.includes('只读') && readonly.text.includes('window:manage'),
      `the read-only hint is missing (${readonly.text})`
    )

    await sleep(250)
    if (errors.length) fails.push(`console errors (${errors.length})`)
    if (fails.length) failures++

    lines.push(
      `window-${theme}: unitPanelGone=${unitPage.panels === 0} inherited=${inheritedRow.slice(0, 40)} ` +
        `save=${unitWindow?.scope}/${savedRule?.dayOfWeek} overrideRow=${overrideRow.includes('单元覆盖')} ` +
        `inside=${insideOk} outside=${outsideOk} readonly=${readonly.unitEdit === 0}/` +
        `${readonly.panelSave === 0}/${readonly.addRule === 0} ` +
        (theme === 'light' ? `systemSave=${systemSaved?.scope}/${systemSaved?.rules?.length} ` : '') +
        `errors=${errors.length}`
    )
    if (fails.length) lines.push('   FAIL ' + fails.join('; '))
    errors.slice(0, 5).forEach((e) => lines.push('   ' + e))
    await page.close()
  }
} finally {
  try {
    cleanup()
    lines.push('cleaned: DEMO-WINDOW-SYS rows + window-viewer removed')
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
console.log('OK all two-level release-window assertions passed')

// Asserts the two-level 发版窗口 delivery (slice ①) in a real browser, in both themes, against
// the dev database. `scripts/demo-window.sql` seeds the probe rows (system 93001 with a Tuesday
// 22:00-23:00 window, unit 93002 without an override) and the probe's finally block deletes them.
//
//   * the unit detail renders 「发版窗口」 with 「未设置 · 沿用所属系统窗口」 and the effective
//     window shows the inherited Tuesday 22:00–23:00 rule (source: system);
//   * a real UI save creates the unit's own override (Wednesday 10:00–11:00); the API read-back
//     answers scope=UNIT / inherited=false and the page switches to 「本单元窗口」;
//   * a second real UI save on the seeded system's 职责矩阵 section adds a Thursday 09:00–10:00
//     rule to its SUBSYSTEM window (the panel moved there with MatrixPanel); GET
//     /windows?subsystemId reads it back;
//   * the window试算 puts Wednesday 10:30 inside (the override) and Tuesday 22:30 outside —
//     proving the override shadows the system window;
//   * a user without window:manage sees the panel read-only (no save/add buttons);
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
// V39: the platform ADMIN keeps personnel/config only; window:manage comes from the duty matrix's
// OPS_MASTER. The seed binds this probe account to the probe subsystem/unit.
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
  // Repository copy: relative to the repository root (run from there). Set WINDOW_SEED to an
  // absolute path when the probe runs from the scratch directory.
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

async function panelSubtitle(page) {
  return page.evaluate(() => {
    const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
    const subtitle = Array.from(
      document.querySelectorAll('.window-panel .panel-head .weak')
    ).find((n) => n.getBoundingClientRect().width > 0)
    return clean(subtitle?.textContent)
  })
}

async function effectiveText(page) {
  return page.evaluate(() => {
    const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
    return clean(document.querySelector('.window-effective-text')?.textContent)
  })
}

/** Opens the weekday select of the first rule row. */
async function openRuleDay(page) {
  return page.evaluate(() => {
    const wrapper = document.querySelector('.window-rule-row .window-rule-day .el-select__wrapper')
    if (!wrapper) return false
    wrapper.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }))
    wrapper.dispatchEvent(new MouseEvent('mouseup', { bubbles: true }))
    wrapper.dispatchEvent(new MouseEvent('click', { bubbles: true }))
    return true
  })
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

/** Types into the first matching input, committing with Enter (what a user does). */
async function typeInto(page, selector, value) {
  const input = await page.$(selector)
  if (!input) return false
  await input.click({ clickCount: 3 })
  await page.keyboard.down('Control')
  await page.keyboard.press('KeyA')
  await page.keyboard.up('Control')
  await page.keyboard.type(value)
  await page.keyboard.press('Enter')
  await sleep(250)
  return true
}

/** Same as typeInto, but for an Element handle already located (e.g. the last rule row). */
async function typeIntoHandle(page, handle, value) {
  if (!handle) return false
  await handle.click({ clickCount: 3 })
  await page.keyboard.down('Control')
  await page.keyboard.press('KeyA')
  await page.keyboard.up('Control')
  await page.keyboard.type(value)
  await page.keyboard.press('Enter')
  await sleep(250)
  return true
}

/** Opens the weekday select of the last rule row (the one 加一条规则 just appended). */
async function openLastRuleDay(page) {
  return page.evaluate(() => {
    const rows = Array.from(document.querySelectorAll('.window-rule-row'))
    const wrapper = rows[rows.length - 1]?.querySelector('.window-rule-day .el-select__wrapper')
    if (!wrapper) return false
    wrapper.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }))
    wrapper.dispatchEvent(new MouseEvent('mouseup', { bubbles: true }))
    wrapper.dispatchEvent(new MouseEvent('click', { bubbles: true }))
    return true
  })
}

async function setCheckTime(page, value) {
  const typed = await typeInto(page, '.window-check-input input', value)
  await sleep(250)
  const clicked = await page.evaluate(() => {
    const button = document.querySelector('.window-check-run')
    if (!button) return false
    button.click()
    return true
  })
  return typed && clicked
}

async function waitCheckResult(page, text, timeout = 10000) {
  try {
    await page.waitForFunction(
      (wanted) => {
        const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
        const result = document.querySelector('.window-check-result')
        return result && result.getBoundingClientRect().width > 0 &&
          clean(result.textContent).includes(wanted)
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

    await resetUnitOverride()
    await setUser(page, WRITER)

    // ------------------------------------ the workspace matrix section saves the SUBSYSTEM window
    // Runs once (light) so the light run writes the Thursday 09:00-10:00 rule and the dark run
    // then reads both the seeded Tuesday rule and that Thursday rule; the finally-block cleanup
    // removes the whole probe window either way.
    let systemSaved = null
    if (theme === 'light') {
      await open(page, `/subsystems/${SUBSYSTEM}?section=matrix`, theme)
      await page.waitForSelector('.matrix-window.window-panel', { timeout: 20000 })
      const addedSystem = await clickButton(page, '加一条规则')
      await sleep(300)
      const openedSystemDay = await openLastRuleDay(page)
      await sleep(350)
      const pickedSystemDay = await clickSelectOption(page, '周四', 'exact')
      await sleep(250)
      const startHandles = await page.$$('.window-rule-row .window-rule-start input')
      const endHandles = await page.$$('.window-rule-row .window-rule-end input')
      const startTypedSystem = await typeIntoHandle(
        page, startHandles[startHandles.length - 1], '09:00'
      )
      const endTypedSystem = await typeIntoHandle(
        page, endHandles[endHandles.length - 1], '10:00'
      )
      await sleep(250)
      const systemClicked = await page.evaluate(() => {
        const button = document.querySelector('.matrix-window .window-save')
        if (!button) return false
        button.click()
        return true
      })
      const systemToast = systemClicked ? await waitMessage(page, '发版窗口已保存') : false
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

    // ------------------------------------ the unit inherits the subsystem window
    await open(page, `/units/${UNIT}`, theme)
    await page.waitForSelector('.window-panel', { timeout: 20000 })
    try {
      await page.waitForFunction(
        () => (document.querySelector('.window-effective-text')?.textContent ?? '').includes('周二'),
        { timeout: 15000, polling: 100 }
      )
    } catch {
      // The assertions below report the actual text.
    }
    await sleep(300)
    const subtitleBefore = await panelSubtitle(page)
    const effectiveBefore = await effectiveText(page)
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

    // ------------------------------------ a real UI save writes the UNIT override
    const added = await clickButton(page, '加一条规则')
    await sleep(300)
    const dayOpened = await openRuleDay(page)
    await sleep(350)
    const dayPicked = await clickSelectOption(page, '周三', 'exact')
    await sleep(250)
    const startTyped = await typeInto(page, '.window-rule-row .window-rule-start input', '10:00')
    const endTyped = await typeInto(page, '.window-rule-row .window-rule-end input', '11:00')
    await sleep(250)
    const saved = await page.evaluate(() => {
      const button = document.querySelector('.window-save')
      if (!button) return false
      button.click()
      return true
    })
    const toast = saved ? await waitMessage(page, '发版窗口已保存') : false
    await sleep(500)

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
    const effectiveAfter = await effectiveText(page)
    expect(
      effectiveAfter.includes('本单元窗口') && effectiveAfter.includes('周三') &&
        effectiveAfter.includes('10:00'),
      `the page should switch to the unit override (${effectiveAfter})`
    )

    // ------------------------------------ the override shadows the system window
    const insideSet = await setCheckTime(page, WEDNESDAY_INSIDE)
    const insideOk = await waitCheckResult(page, '窗口内 · 免审批')
    const insideText = await page.evaluate(() => {
      const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
      return clean(document.querySelector('.window-check-result')?.textContent)
    })
    expect(
      insideSet && insideOk,
      `Wednesday 10:30 should be inside the override (${insideText})`
    )

    const outsideSet = await setCheckTime(page, TUESDAY_OUTSIDE)
    const outsideOk = await waitCheckResult(page, '窗口外 · 需运维部门经理（OPS_LEAD）审批')
    const outsideText = await page.evaluate(() => {
      const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
      return clean(document.querySelector('.window-check-result')?.textContent)
    })
    expect(
      outsideSet && outsideOk,
      `Tuesday 22:30 should be outside (the override hides the system rule) (${outsideText})`
    )

    if (SHOTS) {
      await page.evaluate(() => {
        document.querySelector('.window-panel')?.scrollIntoView({ block: 'start' })
      })
      await sleep(400)
      await page.screenshot({ path: join(SHOTS, `window-unit-${theme}.png`) })
    }

    // ------------------------------------ a non-manager sees the block read-only
    await setUser(page, READONLY_USER)
    await open(page, `/units/${UNIT}`, theme)
    await page.waitForSelector('.window-panel', { timeout: 20000 })
    try {
      await page.waitForFunction(
        () => (document.querySelector('.window-readonly')?.textContent ?? '').includes('只读'),
        { timeout: 15000, polling: 100 }
      )
    } catch {
      // The assertions below report the actual text.
    }
    await sleep(300)
    const readonly = await page.evaluate(() => {
      const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
      const panel = document.querySelector('.window-panel')
      return {
        save: panel?.querySelectorAll('.window-save').length ?? 0,
        addRule: panel?.querySelectorAll('.window-add-rule').length ?? 0,
        text: clean(panel?.textContent).slice(0, 400)
      }
    })
    expect(readonly.save === 0, 'a non-manager should not see the save button')
    expect(readonly.addRule === 0, 'a non-manager should not see the add-rule button')
    expect(
      readonly.text.includes('只读') && readonly.text.includes('window:manage'),
      `the read-only hint is missing (${readonly.text})`
    )

    await sleep(250)
    if (errors.length) fails.push(`console errors (${errors.length})`)
    if (fails.length) failures++

    lines.push(
      `window-${theme}: inherited=${subtitleBefore.includes('沿用所属系统窗口')} ` +
        `effective=${effectiveBefore.slice(0, 36)} save=${unitWindow?.scope}/${savedRule?.dayOfWeek} ` +
        `inside=${insideOk} outside=${outsideOk} readonly=${readonly.save === 0}/${readonly.addRule === 0} ` +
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

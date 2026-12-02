// Asserts the slice-4 attributes delivery in a real browser, in both themes, against the dev
// database (the probe's own subsystem/unit rows and dict entry are inserted by demo-attrs.sql
// and deleted again in the finally block, so it is safe to re-run):
//
//   * the settings page renders the 「部署环境 / 业务线」 dictionary block, lists the
//     migration-seeded 华为云 entry, the seeded 电商 business line and the disabled 遗留业务线
//     entry (with the 「已停用」 marker, because the settings block reads includeDisabled);
//   * the subsystem list renders the three new filter dropdowns (环境/业务线/级别) and the
//     seeded DEMO-ATTRS-SYS row shows its ALI/TENCENT envs, empty business line and L2 level;
//   * filtering by env ALI keeps the demo row (and the API round-trip of the filter);
//   * the real new-system form saves the three attributes (env ALI+TENCENT, business line
//     SHOPPING, level L2) and the API reads them back unchanged;
//   * the demo unit starts with its own level L1; clearing the level in the edit dialog and
//     saving makes the detail page fall back to the subsystem's L2 with the 继承 copy, and the
//     API returns level=null / effectiveLevel=L2;
//   * 0 console errors.
//
//   node scripts/verify-attrs-ui.mjs http://127.0.0.1:5173
//   node scripts/verify-attrs-ui.mjs http://127.0.0.1:5173 --shots docs/design/shots
//
// --shots writes attrs-{light,dark}.png.
//
// Where to run it: ESM resolution needs a package context, so copy this file into an empty
// scratch directory (the task uses %TEMP%\rp-shot-tools) and run it from there. This repository
// copy keeps the seed path relative to the repository root; from the scratch copy set
//   ATTRS_SEED=D:/develop/workspace/version-pipeline/scripts/demo-attrs.sql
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
const UNIT = 92001
const PROBE_PREFIX = 'PROBE-ATTRS-'
const SEED = process.env.ATTRS_SEED ?? 'scripts/demo-attrs.sql'

const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
const appendTheme = (path, theme) => `${path}${path.includes('?') ? '&' : '?'}theme=${theme}`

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

function seed() {
  // Repository copy: relative to the repository root (run from there). Set ATTRS_SEED to an
  // absolute path when the probe runs from the scratch directory.
  const res = mysql(`source ${SEED}`)
  if (res.error || res.status !== 0) {
    throw new Error(`seed failed: ${res.stderr || res.error?.message}`)
  }
}

/** Puts the demo unit back on its own L1 level so the two theme runs start identically. */
function resetDemoUnitLevel() {
  const res = mysql("UPDATE deploy_unit SET level = 'L1' WHERE id = 92001;")
  if (res.error || res.status !== 0) {
    throw new Error(`unit level reset failed: ${res.stderr || res.error?.message}`)
  }
}

/**
 * Removes the system a theme just created together with everything the create path wrote for it:
 * the creator's PRIMARY_OPS matrix row (V40), its audit row, then the subsystem itself.
 */
function deleteProbeSubsystem(name) {
  const safe = name.replace(/'/g, "''")
  const res = mysql(
    `DELETE FROM audit_log WHERE scope_subsystem_id IN ` +
      `(SELECT id FROM subsystem WHERE name = '${safe}') ` +
      `OR object_id IN (SELECT CAST(id AS CHAR) FROM subsystem WHERE name = '${safe}'); ` +
      `DELETE FROM subsystem_role WHERE subsystem_id IN ` +
      `(SELECT id FROM subsystem WHERE name = '${safe}'); ` +
      `DELETE FROM subsystem WHERE name = '${safe}';`
  )
  if (res.error || res.status !== 0) {
    throw new Error(`probe subsystem delete failed: ${res.stderr || res.error?.message}`)
  }
}

function cleanup() {
  const res = mysql(
    'DELETE FROM deploy_unit WHERE id = 92001; ' +
    // Every matrix row these probe-only identities ever got (including the PRIMARY_OPS row the
    // create path writes on each PROBE-ATTRS-* system) is probe data; no FK cascades them, so
    // they are deleted before the subsystems themselves.
    "DELETE FROM subsystem_role WHERE user_id IN ('attrs-primary', 'attrs-ops-master', 'attrs-creator'); " +
    "DELETE FROM subsystem_role WHERE subsystem_id = 92001 OR subsystem_id IN " +
    "(SELECT id FROM subsystem WHERE name LIKE 'PROBE-ATTRS-%'); " +
    "DELETE FROM audit_log WHERE scope_unit_id = 92001 OR scope_subsystem_id = 92001 " +
    "OR object_id = '92001' OR scope_subsystem_id IN " +
    "(SELECT id FROM subsystem WHERE name LIKE 'PROBE-ATTRS-%'); " +
    'DELETE FROM subsystem WHERE id = 92001; ' +
    "DELETE FROM subsystem WHERE name LIKE 'PROBE-ATTRS-%'; " +
    "DELETE FROM app_dict WHERE dict_type = 'BUSINESS_LINE' AND code IN ('SHOPPING', 'LEGACY'); " +
    "DELETE FROM user_scope WHERE user_id IN ('attrs-primary', 'attrs-ops-master', 'attrs-creator'); " +
    "DELETE FROM user_role WHERE user_id IN ('attrs-primary', 'attrs-ops-master', 'attrs-creator'); " +
    "DELETE FROM app_user WHERE id IN ('attrs-primary', 'attrs-ops-master', 'attrs-creator');")
  if (res.error || res.status !== 0) {
    throw new Error(`cleanup failed: ${res.stderr || res.error?.message}`)
  }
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

/** Clicks a visible button by its exact text; `scope: 'dialog'` restricts to the open dialog. */
async function clickButton(page, text, scope = 'page') {
  return page.evaluate((text, scope) => {
    const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
    const root = scope === 'dialog'
      ? Array.from(document.querySelectorAll('.el-dialog')).find(
          (d) => d.getBoundingClientRect().width > 0)
      : document
    const button = Array.from(root?.querySelectorAll('button') ?? []).find(
      (b) => clean(b.textContent) === text && b.getBoundingClientRect().width > 0)
    if (!button) return false
    button.click()
    return true
  }, text, scope)
}

/** Types into the input of the dialog form item whose label contains `label`. */
async function fillDialogInput(page, label, value) {
  return page.evaluate((label, value) => {
    const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
    const item = Array.from(document.querySelectorAll('.el-dialog .el-form-item')).find(
      (i) => clean(i.querySelector('.el-form-item__label')?.textContent).includes(label))
    const input = item?.querySelector('input')
    if (!input) return false
    const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set
    setter.call(input, value)
    input.dispatchEvent(new Event('input', { bubbles: true }))
    input.dispatchEvent(new Event('change', { bubbles: true }))
    return true
  }, label, value)
}

/**
 * Opens the el-select of a dialog form item: the placeholder is not always present (a select
 * with a default value shows that value instead), so locate the form item by its label and
 * click the `.el-select__wrapper` inside it. The popper is teleported to body.
 */
async function openSelectByFormLabel(page, label) {
  return page.evaluate((label) => {
    const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
    const item = Array.from(document.querySelectorAll('.el-dialog .el-form-item')).find(
      (i) => clean(i.querySelector('.el-form-item__label')?.textContent).includes(label))
    const wrapper = item?.querySelector('.el-select__wrapper')
    if (!wrapper) return false
    wrapper.dispatchEvent(new MouseEvent('mouseenter', { bubbles: true }))
    wrapper.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }))
    wrapper.dispatchEvent(new MouseEvent('mouseup', { bubbles: true }))
    wrapper.dispatchEvent(new MouseEvent('click', { bubbles: true }))
    return true
  }, label)
}

/** Opens a toolbar filter select by its placeholder text (环境 / 业务线 / 级别). */
async function openFilterSelect(page, placeholder) {
  return page.evaluate((placeholder) => {
    const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
    const wrapper = Array.from(document.querySelectorAll('.el-select__wrapper')).find(
      (w) => clean(w.querySelector('.el-select__placeholder')?.textContent) === placeholder)
    if (!wrapper) return false
    wrapper.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }))
    wrapper.dispatchEvent(new MouseEvent('mouseup', { bubbles: true }))
    wrapper.dispatchEvent(new MouseEvent('click', { bubbles: true }))
    return true
  }, placeholder)
}

/** Clicks one visible option of the open popper; `mode` is 'startsWith' or 'exact'. */
async function clickSelectOption(page, text, mode = 'startsWith') {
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

/** Closes an open popper without touching the dialog (the default close-on-modal-click must not fire). */
async function clickAway(page) {
  await page.evaluate(() => {
    document.body.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }))
    document.body.dispatchEvent(new MouseEvent('mouseup', { bubbles: true }))
    document.body.dispatchEvent(new MouseEvent('click', { bubbles: true }))
  })
}

/** The unit detail 「生效级别」 snippet: the label plus the text that follows it. */
async function effectiveLevelSnippet(page) {
  return page.evaluate(() => {
    const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
    const body = clean(document.body.textContent)
    const index = body.indexOf('生效级别')
    return index >= 0 ? body.slice(index, index + 80) : ''
  })
}

async function fetchJson(path) {
  const res = await fetch(`${BASE}${path}`, { headers: { 'X-User-Id': ADMIN } })
  return res.json()
}

/** Polls the subsystem API until the newly created row is readable (or returns null). */
async function waitForSubsystem(name, attempts = 12) {
  const path = `/subsystems?keyword=${encodeURIComponent(name)}&pageNo=1&pageSize=10`
  for (let i = 0; i < attempts; i += 1) {
    try {
      const payload = await fetchJson(path)
      const row = (payload.data?.records ?? []).find((r) => r.name === name)
      if (row) return row
    } catch {
      // The proxy may still be warming up; retry.
    }
    await sleep(300)
  }
  return null
}

async function waitForDialogClosed(page, timeout = 10000) {
  await page.waitForFunction(() => !Array.from(document.querySelectorAll('.el-dialog')).some(
    (d) => d.getBoundingClientRect().width > 0), { timeout })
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
  console.log(`seeded: DEMO-ATTRS-SYS (L2) + unit own L1 + 电商/遗留业务线 dict entries`)

  for (const theme of ['light', 'dark']) {
    const page = await browser.newPage()
    await page.setViewport({ width: 1440, height: 900 })
    const errors = []
    page.on('console', (m) => m.type() === 'error' && errors.push(m.text()))
    page.on('pageerror', (e) => errors.push(e.message))
    const filterRequests = []
    page.on('request', (req) => {
      if (req.url().includes('/subsystems') && req.url().includes('env=ALI')) {
        filterRequests.push(req.url())
      }
    })
    const fails = []
    const expect = (ok, message) => {
      if (!ok) fails.push(message)
    }
    await setUser(page, ADMIN)

    // ---------------------------------------------- settings page dictionary block
    // dict:manage is a duty-matrix OPS_MASTER point since V39, so the block (with the disabled
    // rows) is only complete for that caller.
    await setUser(page, 'attrs-ops-master')
    await open(page, '/settings', theme)
    await page.waitForSelector('.settings-dicts', { timeout: 20000 })
    await sleep(400)
    const dicts = await page.evaluate(() => {
      const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
      const block = document.querySelector('.settings-dicts')
      const texts = (type) => Array.from(
        block?.querySelectorAll(`.dict-column[data-type="${type}"] .dict-row`) ?? []
      ).map((row) => clean(row.textContent))
      return {
        envRows: texts('DEPLOY_ENV'),
        lineRows: texts('BUSINESS_LINE')
      }
    })
    expect(
      dicts.envRows.some((row) => row.includes('华为云')),
      `the DEPLOY_ENV column does not list the seeded 华为云 row (${JSON.stringify(dicts.envRows)})`
    )
    expect(
      dicts.envRows.some((row) => row.includes('TENCENT') || row.includes('腾讯云')),
      `the DEPLOY_ENV column does not list 腾讯云 (${JSON.stringify(dicts.envRows)})`
    )
    expect(
      dicts.lineRows.some((row) => row.includes('SHOPPING') && row.includes('电商')),
      `the seeded 电商 business line missing (${JSON.stringify(dicts.lineRows)})`
    )
    // includeDisabled=true keeps the disabled entry visible, so the settings page must render
    // it with the 「已停用」 marker instead of hiding it.
    expect(
      dicts.lineRows.some(
        (row) => row.includes('LEGACY') && row.includes('遗留业务线') && row.includes('已停用')),
      `the disabled LEGACY business line is not listed with 已停用 (${JSON.stringify(dicts.lineRows)})`
    )

    // ------------------------------------------ subsystem list row + filter dropdowns
    await setUser(page, ADMIN)
    await open(page, '/subsystems', theme)
    await page.waitForSelector('.el-table__row, table', { timeout: 20000 })
    await sleep(500)
    const list = await page.evaluate(() => {
      const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
      const demoRow = Array.from(document.querySelectorAll('.el-table__row')).find(
        (row) => clean(row.textContent).includes('DEMO-ATTRS-SYS'))
      return {
        demoRowText: clean(demoRow?.textContent).slice(0, 300)
      }
    })
    expect(list.demoRowText.includes('DEMO-ATTRS-SYS'), 'the demo subsystem row is missing from the list')
    expect(
      list.demoRowText.includes('阿里云') && list.demoRowText.includes('腾讯云'),
      `the demo row does not render its env labels (${list.demoRowText})`
    )
    expect(list.demoRowText.includes('L2'), `the demo row does not render L2 (${list.demoRowText})`)
    expect(list.demoRowText.includes('—'), `the demo row should render — for its empty business line (${list.demoRowText})`)

    // -------------------------------- real new-system form saves the three attributes
    // Since V40 system creation is a platform OPS/OPS_LEAD grant (ADMIN deliberately lacks it).
    await setUser(page, 'attrs-creator')
    await open(page, '/subsystems', theme)
    await page.waitForSelector('.el-table__row, table', { timeout: 20000 })
    await sleep(300)
    const probeName = `${PROBE_PREFIX}${theme}-${Date.now()}`
    const openedCreate = await clickButton(page, '新建系统')
    await sleep(400)
    const filledName = await fillDialogInput(page, '名称', probeName)
    const filledOwner = await fillDialogInput(page, '负责人工号', ADMIN)
    let formOk = openedCreate && filledName && filledOwner

    // The env multi-select stays open after the first pick, so close it and reopen before the
    // second one (the exact interaction verified for Element Plus 2.x).
    formOk = (await openSelectByFormLabel(page, '部署环境')) && formOk
    await sleep(400)
    formOk = (await clickSelectOption(page, 'ALI')) && formOk
    await sleep(300)
    await clickAway(page)
    await sleep(300)
    formOk = (await openSelectByFormLabel(page, '部署环境')) && formOk
    await sleep(400)
    formOk = (await clickSelectOption(page, 'TENCENT')) && formOk
    await sleep(300)

    formOk = (await openSelectByFormLabel(page, '业务线')) && formOk
    await sleep(400)
    formOk = (await clickSelectOption(page, 'SHOPPING')) && formOk
    await sleep(300)

    formOk = (await openSelectByFormLabel(page, '级别')) && formOk
    await sleep(400)
    formOk = (await clickSelectOption(page, 'L2', 'exact')) && formOk
    await sleep(300)

    const submitted = formOk && (await clickButton(page, '创建', 'dialog'))
    let createdRow = null
    if (submitted) {
      try {
        await waitForDialogClosed(page)
        createdRow = await waitForSubsystem(probeName)
      } catch {
        createdRow = null
      }
    }
    const envsFromApi = [...(createdRow?.deployEnvs ?? [])].sort()
    expect(formOk && submitted, 'could not fill and submit the new-system form')
    expect(createdRow?.name === probeName, `the new system was not saved (${probeName})`)
    expect(
      JSON.stringify(envsFromApi) === JSON.stringify(['ALI', 'TENCENT']),
      `the saved envs are ${JSON.stringify(createdRow?.deployEnvs)} (expected ALI+TENCENT)`
    )
    expect(createdRow?.businessLine === 'SHOPPING',
      `the saved business line is ${createdRow?.businessLine} (expected SHOPPING)`)
    expect(createdRow?.level === 'L2', `the saved level is ${createdRow?.level} (expected L2)`)
    // Remove the probe row right away so the env filter below still sees exactly the demo row.
    if (createdRow) deleteProbeSubsystem(probeName)

    // -------------------------------------------------- env filter keeps the row
    // The demo row is the only one with ALI among the dev fixtures; picking ALI in the
    // toolbar 环境 dropdown must keep DEMO-ATTRS-SYS visible.
    await setUser(page, ADMIN)
    await open(page, '/subsystems', theme)
    await page.waitForSelector('.el-table__row, table', { timeout: 20000 })
    await sleep(400)
    const opened = await openFilterSelect(page, '环境')
    await sleep(500)
    const option = await clickSelectOption(page, 'ALI')
    await sleep(900)
    const filtered = await page.evaluate(() => ({
      demo: (document.body.textContent ?? '').includes('DEMO-ATTRS-SYS'),
      rows: document.querySelectorAll('.el-table__row').length
    }))
    expect(opened && option, 'could not open the env filter or pick ALI in it')
    expect(filterRequests.length > 0, 'the env filter did not reach the API (no env=ALI request)')
    expect(filtered.demo, 'filtering by env ALI dropped the demo row (which owns ALI)')
    expect(filtered.rows === 1, `the filter kept ${filtered.rows} rows (expected only the demo row)`)

    // ------------- base info belongs to OPS_MASTER now; level lives in the matrix section
    await setUser(page, 'attrs-primary')
    await open(page, '/subsystems/92001?section=resources', theme)
    await page.waitForSelector('.coding-override', { timeout: 20000 })
    await sleep(400)
    const primaryEdit = await page.evaluate(() => {
      const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
      return Array.from(document.querySelectorAll('button')).some(
        (b) => clean(b.textContent) === '编辑系统属性' && b.getBoundingClientRect().width > 0
      )
    })
    expect(
      !primaryEdit,
      'a 主运维 must no longer see 编辑系统属性 (base info is OPS_MASTER only)'
    )

    await setUser(page, 'attrs-ops-master')
    await open(page, '/subsystems/92001?section=resources', theme)
    await page.waitForSelector('.coding-override', { timeout: 20000 })
    await sleep(400)
    const openedSystemEdit = await clickButton(page, '编辑系统属性')
    await sleep(500)
    const editLabels = await page.evaluate(() => {
      const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
      const dialog = Array.from(document.querySelectorAll('.el-dialog')).find(
        (d) => d.getBoundingClientRect().width > 0)
      return Array.from(dialog?.querySelectorAll('.el-form-item__label') ?? []).map((n) =>
        clean(n.textContent))
    })
    expect(openedSystemEdit, 'the 运维组长 could not open 编辑系统属性')
    expect(
      !editLabels.some((label) => label.includes('级别')),
      `the system edit dialog still carries 级别 (${editLabels.join('/')})`
    )
    expect(
      !editLabels.some((label) => label.includes('状态')),
      `the system edit dialog still carries 状态 (${editLabels.join('/')})`
    )
    await clickButton(page, '取消', 'dialog')
    await sleep(300)

    await setUser(page, 'attrs-primary')
    await open(page, '/subsystems/92001?section=matrix', theme)
    await page.waitForSelector('.matrix-panel .matrix-row', { timeout: 20000 })
    await sleep(400)
    const matrixLevel = await page.evaluate(() => {
      const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
      const panel = document.querySelector('.matrix-panel')
      return {
        text: clean(panel?.textContent),
        select: panel?.querySelectorAll('.matrix-level-select').length ?? 0
      }
    })
    expect(
      matrixLevel.select === 0,
      'a 主运维 without OPS_MASTER must not see the level editor'
    )
    expect(
      matrixLevel.text.includes('需要运维组长（OPS_MASTER）维护'),
      `the matrix section should explain who maintains the level (${matrixLevel.text.slice(0, 160)})`
    )
    expect(matrixLevel.text.includes('L2'), 'the matrix section should show the system level L2')

    // The unit edit path needs one of the four matrix ops roles; ADMIN no longer manages units.
    await setUser(page, 'attrs-primary')

    resetDemoUnitLevel()
    await open(page, `/units/${UNIT}`, theme)
    await page.waitForSelector('.el-descriptions, .detail, main', { timeout: 20000 })
    await sleep(500)
    const ownLevel = await effectiveLevelSnippet(page)
    expect(ownLevel.includes('L1'), `the unit detail should show its own L1 level (${ownLevel})`)
    expect(ownLevel.includes('单元单独设置'), `the own-level copy is missing (${ownLevel})`)

    let cleared = false
    const openedEdit = await clickButton(page, '编辑')
    if (openedEdit) {
      await sleep(500)
      // Hover first: el-select renders the clear icon only while hovered/focused.
      cleared = await page.evaluate(() => {
        const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
        const item = Array.from(document.querySelectorAll('.el-dialog .el-form-item')).find(
          (i) => clean(i.querySelector('.el-form-item__label')?.textContent).includes('级别（留空继承系统）'))
        const wrapper = item?.querySelector('.el-select__wrapper')
        if (!wrapper) return false
        wrapper.dispatchEvent(new MouseEvent('mouseenter', { bubbles: true }))
        return true
      })
      await sleep(250)
      cleared = cleared && await page.evaluate(() => {
        const clean = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
        const item = Array.from(document.querySelectorAll('.el-dialog .el-form-item')).find(
          (i) => clean(i.querySelector('.el-form-item__label')?.textContent).includes('级别（留空继承系统）'))
        const wrapper = item?.querySelector('.el-select__wrapper')
        const clear = wrapper?.querySelector('.el-select__clear')
        if (!clear) return false
        clear.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }))
        clear.dispatchEvent(new MouseEvent('mouseup', { bubbles: true }))
        clear.dispatchEvent(new MouseEvent('click', { bubbles: true }))
        return true
      })
      await sleep(300)
      const saved = cleared && (await clickButton(page, '保存', 'dialog'))
      if (saved) {
        await waitForDialogClosed(page)
        await sleep(700)
      }
      cleared = cleared && saved
    }
    const inherited = await effectiveLevelSnippet(page)
    let unitFromApi = null
    try {
      unitFromApi = (await fetchJson(`/units/${UNIT}`)).data
    } catch {
      unitFromApi = null
    }
    expect(cleared, 'could not clear the unit level and save the edit dialog')
    expect(
      inherited.includes('L2') && inherited.includes('继承'),
      `after clearing, 生效级别 should read L2 + 继承 copy (${inherited})`
    )
    expect(unitFromApi?.level == null,
      `the unit level should be NULL after clearing (got ${JSON.stringify(unitFromApi?.level)})`)
    expect(unitFromApi?.effectiveLevel === 'L2',
      `the API effectiveLevel should be L2 (got ${JSON.stringify(unitFromApi?.effectiveLevel)})`)

    if (SHOTS) {
      await open(page, '/subsystems', theme)
      await sleep(400)
      await page.screenshot({ path: join(SHOTS, `attrs-${theme}.png`) })
    }

    await sleep(250)
    if (errors.length) fails.push(`console errors (${errors.length})`)
    if (fails.length) failures++

    lines.push(
      `attrs-${theme}: dictEnvRows=${dicts.envRows.length} demoRow=${list.demoRowText.length > 0} ` +
        `created=${createdRow?.name ?? 'none'} envs=${JSON.stringify(createdRow?.deployEnvs ?? null)} ` +
        `filterKept=${filtered.demo}/${filtered.rows} unitOwn=${ownLevel.slice(0, 20)} ` +
        `unitInherited=${inherited.slice(0, 24)} errors=${errors.length}`
    )
    if (fails.length) lines.push('   FAIL ' + fails.join('; '))
    errors.slice(0, 5).forEach((e) => lines.push('   ' + e))
    await page.close()
  }
} finally {
  try {
    cleanup()
    lines.push('cleaned: demo rows + PROBE-ATTRS-* removed')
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
console.log('OK all slice-4 attribute assertions passed')

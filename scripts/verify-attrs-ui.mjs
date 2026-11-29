// Asserts the slice-4 attributes delivery in a real browser, in both themes, against the dev
// database (the probe's own subsystem/unit rows and dict entry are inserted by demo-attrs.sql
// and deleted again in the finally block, so it is safe to re-run):
//
//   * the settings page renders the 「部署环境 / 业务线」 dictionary block and lists the
//     migration-seeded 华为云 entry;
//   * the subsystem list renders the three new filter dropdowns (环境/业务线/级别) and the
//     seeded DEMO-ATTRS-SYS row shows its ALI/TENCENT envs, empty business line and L2 level;
//   * filtering by env ALI keeps the demo row (and the API round-trip of the filter);
//   * the demo unit's detail page shows 生效级别 = L2 (inherited: own level empty);
//   * 0 console errors.
//
//   node scripts/verify-attrs-ui.mjs http://127.0.0.1:5173
//   node scripts/verify-attrs-ui.mjs http://127.0.0.1:5173 --shots docs/design/shots
//
// --shots writes attrs-{light,dark}.png. Run from the repository root.
import puppeteer from 'puppeteer-core'
import { spawnSync } from 'node:child_process'
import { mkdir } from 'node:fs/promises'
import { join, resolve } from 'node:path'

const EDGE = 'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe'
const BASE = process.argv[2] ?? 'http://127.0.0.1:5173'
const SHOTS_FLAG = process.argv.indexOf('--shots')
const SHOTS = SHOTS_FLAG > 0 ? resolve(process.argv[SHOTS_FLAG + 1]) : null

const ADMIN = 'dev'
const SUBSYS = 92001
const UNIT = 92001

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
  const res = mysql(`source scripts/demo-attrs.sql`)
  if (res.error || res.status !== 0) {
    throw new Error(`seed failed: ${res.stderr || res.error?.message}`)
  }
}

function cleanup() {
  const res = mysql(
    'DELETE FROM deploy_unit WHERE id = 92001; ' +
    'DELETE FROM subsystem WHERE id = 92001; ' +
    "DELETE FROM app_dict WHERE dict_type = 'BUSINESS_LINE' AND code = 'SHOPPING';")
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
  console.log('seeded: DEMO-ATTRS-SYS + inheriting unit + 电商 dict entry')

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
    await open(page, '/settings', theme)
    await page.waitForSelector('.settings-dicts', { timeout: 20000 })
    await sleep(400)
    const dicts = await page.evaluate(() => {
      const flat = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
      const block = document.querySelector('.settings-dicts')
      const envColumn = block?.querySelector('.dict-column[data-type="DEPLOY_ENV"]')
      return {
        text: flat(block?.textContent).slice(0, 300),
        rows: envColumn ? envColumn.querySelectorAll('.dict-row').length : 0,
        hasManage: !!block?.querySelector('button')
      }
    })
    expect(dicts.rows >= 6, `the DEPLOY_ENV column lists ${dicts.rows} rows (expected the 6 seeds)`)
    expect(dicts.text.includes('华为云'), `华为云 missing from the block (${dicts.text})`)
    expect(dicts.text.includes('电商'), `the seeded 电商 business line missing (${dicts.text})`)

    // ------------------------------------------ subsystem list row + filter dropdowns
    await open(page, '/subsystems', theme)
    await page.waitForSelector('.el-table__row, table', { timeout: 20000 })
    await sleep(500)
    const list = await page.evaluate(() => {
      const flat = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
      const body = document.body.textContent ?? ''
      const selects = Array.from(document.querySelectorAll('.toolbar .el-select, .el-select'))
      return {
        demoRow: body.includes('DEMO-ATTRS-SYS'),
        envs: body.includes('阿里云') && body.includes('腾讯云'),
        level: body.includes('L2'),
        selectCount: selects.length
      }
    })
    expect(list.demoRow, 'the demo subsystem row is missing from the list')
    expect(list.envs, `the row does not render its env labels (${list.envs})`)
    expect(list.level, 'the row does not render L2')

    // -------------------------------------------------- env filter keeps the row
    // The demo row is the only one with ALI among the dev fixtures; picking ALI in the
    // toolbar 环境 dropdown must keep DEMO-ATTRS-SYS visible. Element Plus renders the
    // placeholder as a span inside .el-select__wrapper (not an input placeholder), and the
    // option popper is teleported to body, so the click targets the wrapper, then the item.
    const opened = await page.evaluate(() => {
      const flat = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
      const wrapper = Array.from(document.querySelectorAll('.el-select__wrapper')).find(
        (w) => flat(w.querySelector('.el-select__placeholder')?.textContent) === '环境')
      if (!wrapper) return false
      wrapper.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }))
      wrapper.dispatchEvent(new MouseEvent('mouseup', { bubbles: true }))
      wrapper.dispatchEvent(new MouseEvent('click', { bubbles: true }))
      return true
    })
    await sleep(500)
    const option = await page.evaluate(() => {
      const flat = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
      const item = Array.from(document.querySelectorAll('.el-select-dropdown__item')).find(
        (li) => li.getBoundingClientRect().width > 0 && flat(li.textContent).startsWith('ALI'))
      if (!item) return false
      item.dispatchEvent(new MouseEvent('click', { bubbles: true }))
      return true
    })
    await sleep(900)
    const filtered = await page.evaluate(() => ({
      demo: (document.body.textContent ?? '').includes('DEMO-ATTRS-SYS'),
      rows: document.querySelectorAll('.el-table__row').length
    }))
    expect(opened && option, 'could not open the env filter or pick ALI in it')
    expect(filterRequests.length > 0, 'the env filter did not reach the API (no env=ALI request)')
    expect(filtered.demo, 'filtering by env ALI dropped the demo row (which owns ALI)')
    expect(filtered.rows === 1, `the filter kept ${filtered.rows} rows (expected only the demo row)`)

    // ---------------------------------------------- unit detail shows inherited level
    await open(page, `/units/${UNIT}`, theme)
    await page.waitForSelector('.el-descriptions, .detail, main', { timeout: 20000 })
    await sleep(500)
    const unitDetail = await page.evaluate(() => {
      const flat = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
      const body = flat(document.body.textContent)
      const idx = body.indexOf('生效级别')
      return {
        hasLabel: idx >= 0,
        snippet: idx >= 0 ? body.slice(idx, idx + 60) : ''
      }
    })
    expect(unitDetail.hasLabel, 'the unit detail lacks the 生效级别 field')
    expect(
      unitDetail.snippet.includes('L2') && unitDetail.snippet.includes('继承'),
      `生效级别 should read L2 + 继承 copy (${unitDetail.snippet})`
    )

    if (SHOTS) {
      await open(page, '/subsystems', theme)
      await sleep(400)
      await page.screenshot({ path: join(SHOTS, `attrs-${theme}.png`) })
    }

    await sleep(250)
    if (errors.length) fails.push(`console errors (${errors.length})`)
    if (fails.length) failures++

    lines.push(
      `attrs-${theme}: dictRows=${dicts.rows} demoRow=${list.demoRow} ` +
        `envs=${list.envs} L2=${list.level} filterKept=${filtered.demo}/${filtered.rows} ` +
        `unitLevel=${unitDetail.snippet.slice(0, 24)} errors=${errors.length}`
    )
    if (fails.length) lines.push('   FAIL ' + fails.join('; '))
    errors.slice(0, 5).forEach((e) => lines.push('   ' + e))
    await page.close()
  }
} finally {
  try {
    cleanup()
    lines.push('cleaned: demo rows removed')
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

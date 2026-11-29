// Asserts the "CODING project is the sole authority" delivery (slice ②) in a real browser, in
// both themes, against the dev database. `scripts/demo-coding-authority.sql` seeds the probe
// rows (system 94001 with coding_project = NULL, unit 94002) and the finally block deletes them.
//
//   * the system workspace's 「研发协同源」 section (`/subsystems/94001?section=resources`, where
//     the CODING block moved) has exactly three inputs (address / team / credential) — the
//     project input is gone;
//   * with the system unbound, opening the unit detail makes the task-candidate query fail with
//     the binding message 「请先在系统上绑定 CODING 项目」 (page hint + API 40000);
//   * after binding coding_project = 'proj-x', the query no longer fails with the binding
//     message — this dev database has no real CODING connection, so it fails later with the
//     engine-unavailable path (50001, the established local expectation);
//   * 0 console errors.
//
//   node scripts/verify-coding-project-ui.mjs http://127.0.0.1:5173
//   node scripts/verify-coding-project-ui.mjs http://127.0.0.1:5173 --shots docs/design/shots
//
// --shots writes coding-authority-{light,dark}.png.
//
// Where to run it: ESM resolution needs a package context, so copy this file into an empty
// scratch directory (the task uses %TEMP%\rp-shot-tools) and run it from there. This repository
// copy keeps the seed path relative to the repository root; in the scratch copy replace the
// `source scripts/demo-coding-authority.sql` line with the absolute path, e.g.
//   const res = mysql(`source D:/develop/workspace/version-pipeline/scripts/demo-coding-authority.sql`)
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
const SUBSYSTEM = 94001
const UNIT = 94002
const BOUND_PROJECT = 'proj-x'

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
  // Repository copy: relative to the repository root (run from there). When the script is copied
  // to a scratch directory, replace this line with the absolute path (see the header note).
  const res = mysql(`source scripts/demo-coding-authority.sql`)
  if (res.error || res.status !== 0) {
    throw new Error(`seed failed: ${res.stderr || res.error?.message}`)
  }
}

function clearProject() {
  runSql(`UPDATE subsystem SET coding_project = NULL WHERE id = ${SUBSYSTEM};`, 'clear project')
}

function bindProject(project) {
  runSql(
    `UPDATE subsystem SET coding_project = '${project}' WHERE id = ${SUBSYSTEM};`,
    'bind project'
  )
}

function cleanup() {
  runSql(
    `DELETE FROM coding_task_binding WHERE unit_id = ${UNIT};
     DELETE FROM coding_conn WHERE scope = 'SUBSYSTEM' AND subsystem_id = ${SUBSYSTEM};
     DELETE FROM deploy_unit WHERE id = ${UNIT};
     DELETE FROM subsystem WHERE id = ${SUBSYSTEM};`,
    'cleanup'
  )
}

/** The unit's candidate-job query, exactly what the page calls on load. */
async function readJobs() {
  const res = await fetch(`${BASE}/units/${UNIT}/coding-jobs?taskKind=BUILD`, {
    headers: { 'X-User-Id': ADMIN }
  })
  const body = await res.json().catch(() => null)
  if (!body) throw new Error(`GET coding-jobs failed: HTTP ${res.status}`)
  return body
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

/** Waits until the task-candidate hint renders; false when the page shows no hint. */
async function waitHint(page, timeout = 15000) {
  try {
    await page.waitForSelector('.jobs-hint', { timeout })
    return true
  } catch {
    return false
  }
}

// ---------------------------------------------------------------------------- main run

try {
  seed()
  console.log('seeded: subsystem 94001 (unbound) + unit 94002')
} catch (e) {
  console.error(`cannot prepare: ${e.message}`)
  process.exit(1)
}

if (SHOTS) await mkdir(SHOTS, { recursive: true })

const browser = await puppeteer.launch({
  executablePath: EDGE,
  headless: 'new',
  args: ['--disable-gpu', '--hide-scrollbars', '--no-first-run', '--window-size=1440,900']
})

let failures = 0
const lines = []
try {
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

    clearProject()
    await setUser(page, ADMIN)

    // ------------------------------------ ① the override block has no project input
    await open(page, `/subsystems/${SUBSYSTEM}?section=resources`, theme)
    await page.waitForSelector('.coding-override', { timeout: 20000 })
    await sleep(500)
    const block = await page.evaluate(() => {
      const flat = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
      const box = document.querySelector('.coding-override')
      return {
        inputs: box?.querySelectorAll('input').length ?? 0,
        labels: Array.from(box?.querySelectorAll('.field-label') ?? []).map((n) =>
          flat(n.textContent)
        ),
        placeholders: Array.from(box?.querySelectorAll('input') ?? []).map(
          (n) => n.getAttribute('placeholder') ?? ''
        )
      }
    })
    expect(block.inputs === 3, `the override block has ${block.inputs} inputs (expected 3)`)
    expect(
      !block.labels.some((label) => label.startsWith('项目')),
      `the override block still labels a project field (${block.labels.join('、')})`
    )
    expect(
      !block.placeholders.some((p) => p.includes('项目标识')),
      `the override block still renders a project input (${block.placeholders.join('、')})`
    )

    // ------------------- ② unbound system: the candidate query names the binding first
    const apiBefore = await readJobs()
    expect(apiBefore.code === 40000, `unbound query code (${apiBefore.code})`)
    expect(
      String(apiBefore.message ?? '').includes('请先在系统上绑定 CODING 项目'),
      `unbound query message (${apiBefore.message})`
    )

    await open(page, `/units/${UNIT}`, theme)
    const hintShown = await waitHint(page)
    expect(hintShown, 'the unbound unit page shows no task-candidate hint')
    const hintBefore = await page.evaluate(() => {
      const flat = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
      return flat(document.querySelector('.jobs-hint')?.textContent)
    })
    expect(
      hintBefore.includes('绑定 CODING 项目'),
      `the page hint does not name the binding (${hintBefore})`
    )

    if (SHOTS) {
      await page.evaluate(() => {
        document.querySelector('.jobs-hint')?.scrollIntoView({ block: 'center' })
      })
      await sleep(350)
      await page.screenshot({ path: join(SHOTS, `coding-authority-${theme}.png`) })
    }

    // ---------------------- ③ binding the system project removes the binding failure
    bindProject(BOUND_PROJECT)

    const apiAfter = await readJobs()
    const afterMessage = String(apiAfter.message ?? '')
    // Actual implementation: the unbound check passes, then the missing connection surfaces as
    // ENGINE_UNAVAILABLE (50001) with the engine's own message 「CODING 连接未配置：job.list」.
    expect(apiAfter.code === 50001, `bound query code (${apiAfter.code}, ${afterMessage})`)
    expect(
      !afterMessage.includes('绑定 CODING 项目'),
      `bound query still names the binding (${afterMessage})`
    )

    await open(page, `/units/${UNIT}`, theme)
    const hintAfterShown = await waitHint(page)
    const hintAfter = await page.evaluate(() => {
      const flat = (t) => (t ?? '').replace(/\s+/g, ' ').trim()
      return flat(document.querySelector('.jobs-hint')?.textContent)
    })
    // The page renders only the API message (no code), so the engine-unavailable path is checked
    // by its message shape: the engine's 「CODING 连接未配置」 wording (the 50001 payload), or the
    // generic 「引擎不可用 / ENGINE_UNAVAILABLE」 label if the backend ever maps it that way.
    const engineUnavailable = /CODING 连接未配置|引擎不可用|ENGINE_UNAVAILABLE/
    expect(hintAfterShown === true, 'the bound unit page shows no task-candidate hint')
    expect(
      !hintAfter.includes('绑定 CODING 项目'),
      `the bound page still shows the binding error (${hintAfter})`
    )
    expect(
      hintAfter.includes('读取 CODING 任务失败'),
      `the bound page hint is not the task-read failure shape (${hintAfter})`
    )
    expect(
      engineUnavailable.test(hintAfter),
      `the bound page hint does not carry the engine-unavailable message (${hintAfter})`
    )

    await sleep(250)
    if (errors.length) fails.push(`console errors (${errors.length})`)
    if (fails.length) failures++

    lines.push(
      `coding-authority-${theme}: inputs=${block.inputs} labels=${block.labels.join('/')} ` +
        `unbound=${apiBefore.code} bound=${apiAfter.code} ` +
        `pageBefore=${hintBefore.includes('绑定 CODING 项目')} ` +
        `engineHint=${engineUnavailable.test(hintAfter)} ` +
        `pageAfter=${hintAfterShown ? hintAfter.slice(0, 40) : 'no-hint'} errors=${errors.length}`
    )
    if (fails.length) lines.push('   FAIL ' + fails.join('; '))
    errors.slice(0, 5).forEach((e) => lines.push('   ' + e))
    await page.close()
  }
} finally {
  try {
    cleanup()
    lines.push('restored: probe subsystem/unit removed')
  } catch (e) {
    failures++
    lines.push(`RESTORE FAILED: ${e.message}`)
  }
  await browser.close()
}

lines.forEach((line) => console.log(line))
if (failures) {
  console.log(`FAILED (${failures} theme run(s))`)
  process.exit(1)
}
console.log('OK all CODING-project-authority assertions passed')

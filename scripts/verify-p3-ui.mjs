// Asserts that the P3 panels actually rendered in both themes (no image review needed, and no
// console errors).
//   node <this> http://127.0.0.1:5173
//
// The release window moved out of the central 生产管控 tab (slice ①) and then into the system
// workspace's 职责矩阵 section with MatrixPanel: this probe asserts the tab is gone and that the
// 「发版窗口」 block renders in that section.
import puppeteer from 'puppeteer-core'

const EDGE = 'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe'
const BASE = process.argv[2] ?? 'http://127.0.0.1:5173'
const RELEASE = '/releases/PO-20261121-5976BF'
const SUBSYSTEM = 2 // the fixture the demo seeds use (see verify-p1b-ui.mjs)

const targets = [
  { name: 'release', path: RELEASE, checks: ['.admission', '.admission-title'], text: ['生产准入'] },
  { name: 'control', path: '/control', checks: ['.freeze-list, .empty-state, .panel'], text: ['生产管控'], absentText: ['发布窗口'] },
  { name: 'subsystem-window', path: `/subsystems/${SUBSYSTEM}?section=matrix`, checks: ['.matrix-window.window-panel', '.window-effective'], text: ['发版窗口', '已上线'] }
]

function withTheme(path, theme) {
  const [base, query] = path.split('?')
  const params = new URLSearchParams(query ?? '')
  params.set('theme', theme)
  return `${base}?${params.toString()}`
}

const browser = await puppeteer.launch({
  executablePath: EDGE,
  headless: 'new',
  args: ['--disable-gpu', '--hide-scrollbars', '--no-first-run', '--window-size=1440,900']
})

let failures = 0
try {
  for (const theme of ['light', 'dark']) {
    for (const t of targets) {
      const page = await browser.newPage()
      await page.setViewport({ width: 1440, height: 900 })
      const errors = []
      page.on('console', (m) => m.type() === 'error' && errors.push(m.text()))
      page.on('pageerror', (e) => errors.push(e.message))
      await page.goto(BASE + withTheme(t.path, theme), { waitUntil: 'networkidle2', timeout: 30000 })
      await new Promise((r) => setTimeout(r, 900))
      const found = {}
      for (const sel of t.checks) {
        found[sel] = await page.evaluate((s) => !!document.querySelector(s), sel)
      }
      const body = await page.evaluate(() => document.body.innerText)
      const missingText = t.text.filter((x) => !body.includes(x))
      const presentAbsent = (t.absentText ?? []).filter((x) => body.includes(x))
      const bad = Object.entries(found).filter(([, ok]) => !ok).map(([s]) => s)
      if (bad.length || missingText.length || presentAbsent.length || errors.length) failures++
      console.log(
        `${t.name}-${theme}: selectors=${bad.length ? 'MISSING ' + bad.join(',') : 'ok'} ` +
          `text=${missingText.length ? 'MISSING ' + missingText.join(',') : 'ok'} ` +
          `absent=${presentAbsent.length ? 'PRESENT ' + presentAbsent.join(',') : 'ok'} ` +
          `errors=${errors.length}`
      )
      errors.slice(0, 3).forEach((e) => console.log('   ' + e))
      await page.close()
    }
  }
} finally {
  await browser.close()
}
process.exit(failures ? 1 : 0)
/**
 * Display helpers for release-window rules, shared by the window editor (`WindowPanel`), the unit
 * create form and the matrix's read-only unit-window table, so the seven weekdays and the rule text
 * cannot drift between them.
 *
 * `dayOfWeek` is the ISO weekday (1 = Monday .. 7 = Sunday). Times are cut to minutes because the
 * wire may carry either `HH:mm` (save form) or `HH:mm:ss` (stored view).
 */

export const WINDOW_DAYS = [
  { value: 1, label: '周一' },
  { value: 2, label: '周二' },
  { value: 3, label: '周三' },
  { value: 4, label: '周四' },
  { value: 5, label: '周五' },
  { value: 6, label: '周六' },
  { value: 7, label: '周日' }
] as const

/** Only the rule fields the formatters read; the full view types are structurally compatible. */
export interface WindowRuleLike {
  dayOfWeek: number
  start: string
  end: string
}

export interface WindowRuleSummaryLike {
  rules: readonly WindowRuleLike[]
  exceptions: readonly unknown[]
}

/** `周一`; an out-of-range weekday renders as `星期 N` so a bad payload stays visible. */
export function weekdayLabel(day: number): string {
  return WINDOW_DAYS.find((item) => item.value === day)?.label ?? `星期 ${day}`
}

/** One rule as `周一 22:00–23:00`. */
export function windowRuleText(rule: WindowRuleLike): string {
  return `${weekdayLabel(rule.dayOfWeek)} ${rule.start.slice(0, 5)}–${rule.end.slice(0, 5)}`
}

/**
 * The weekly rules (or the "no rules" fact) plus the exception count, in one line and without the
 * enabled/configured prefix — the callers differ only in that prefix.
 */
export function windowRuleSummary(window: WindowRuleSummaryLike): string {
  const rules = window.rules.length
    ? window.rules.map(windowRuleText).join('、')
    : '没有星期规则（任何时间都在窗口外）'
  return window.exceptions.length ? `${rules}；${window.exceptions.length} 条例外` : rules
}

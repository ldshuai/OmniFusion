import dayjs from 'dayjs'

export type ScheduleType = 'MANUAL' | 'INTERVAL' | 'ONCE' | 'CRON'
export type IntervalUnit = 's' | 'm' | 'h' | 'd'

const DOW_NAME_TO_QUARTZ: Record<string, number> = {
  SUN: 1,
  MON: 2,
  TUE: 3,
  WED: 4,
  THU: 5,
  FRI: 6,
  SAT: 7
}

export const QUARTZ_WEEKDAYS = [
  { code: 'MON', num: 2, label: '周一', short: '一' },
  { code: 'TUE', num: 3, label: '周二', short: '二' },
  { code: 'WED', num: 4, label: '周三', short: '三' },
  { code: 'THU', num: 5, label: '周四', short: '四' },
  { code: 'FRI', num: 6, label: '周五', short: '五' },
  { code: 'SAT', num: 7, label: '周六', short: '六' },
  { code: 'SUN', num: 1, label: '周日', short: '日' }
] as const

const JS_WEEKDAY_CN = ['周日', '周一', '周二', '周三', '周四', '周五', '周六']

const UNIT_SECONDS: Record<IntervalUnit, number> = {
  s: 1,
  m: 60,
  h: 3600,
  d: 86400
}

const UNIT_LABELS: Record<IntervalUnit, string> = {
  s: '秒',
  m: '分钟',
  h: '小时',
  d: '天'
}

export function decomposeSeconds(totalSeconds: number): { value: number; unit: IntervalUnit } {
  const sec = Math.max(1, Math.round(totalSeconds || 60))
  if (sec % 86400 === 0) return { value: sec / 86400, unit: 'd' }
  if (sec % 3600 === 0) return { value: sec / 3600, unit: 'h' }
  if (sec % 60 === 0) return { value: sec / 60, unit: 'm' }
  return { value: sec, unit: 's' }
}

export function toSeconds(value: number, unit: IntervalUnit): number {
  return Math.max(1, Math.round((value || 1) * UNIT_SECONDS[unit]))
}

export function describeInterval(totalSeconds: number): string {
  const sec = Math.max(1, Math.round(totalSeconds || 0))
  const { value, unit } = decomposeSeconds(sec)
  return `每隔 ${value} ${UNIT_LABELS[unit]}执行一次`
}

export function getNextIntervalRuns(totalSeconds: number, count = 5, from = new Date()): string[] {
  const sec = Math.max(5, Math.round(totalSeconds || 60))
  const out: string[] = []
  const base = dayjs(from)
  for (let i = 0; i < count; i++) {
    const dt = base.add(sec * i, 'second')
    out.push(formatPreviewTime(dt))
  }
  return out
}

export function formatPreviewTime(dt: dayjs.Dayjs): string {
  const today = dayjs().startOf('day')
  const diffDays = dt.startOf('day').diff(today, 'day')
  const rel = diffDays === 0 ? '今天' : diffDays === 1 ? '明天' : diffDays === 2 ? '后天' : ''
  const wd = JS_WEEKDAY_CN[dt.day()]
  return `${dt.format('YYYY-MM-DD HH:mm:ss')} (${rel ? `${rel} ` : ''}${wd})`
}

// ==================== Quartz 6-field Cron 解析、校验、翻译与推演 ====================
interface ParsedField {
  any: boolean
  noSpec: boolean
  lastDay: boolean
  values: Set<number>
}

function normalizeToken(tok: string, isDow: boolean): number | null {
  const upper = tok.trim().toUpperCase()
  if (isDow && upper in DOW_NAME_TO_QUARTZ) return DOW_NAME_TO_QUARTZ[upper]
  if (!/^\d+$/.test(upper)) return null
  return Number(upper)
}

function parseQuartzField(raw: string, min: number, max: number, allowQuestion: boolean, isDow = false): ParsedField | null {
  const s = (raw || '').trim().toUpperCase()
  if (!s) return null
  if (s === '?') {
    if (!allowQuestion) return null
    return { any: false, noSpec: true, lastDay: false, values: new Set() }
  }
  if (s === '*') {
    const values = new Set<number>()
    for (let i = min; i <= max; i++) values.add(i)
    return { any: true, noSpec: false, lastDay: false, values }
  }
  if (s === 'L' && !isDow && allowQuestion) {
    return { any: false, noSpec: false, lastDay: true, values: new Set() }
  }

  const values = new Set<number>()
  let lastDay = false
  const parts = s.split(',')
  for (const part of parts) {
    const p = part.trim()
    if (!p) return null
    if (p === 'L' && !isDow && allowQuestion) {
      lastDay = true
      continue
    }
    if (p.includes('/')) {
      const [baseStr, stepStr] = p.split('/')
      const step = Number(stepStr)
      if (!Number.isInteger(step) || step <= 0) return null
      let start = min
      let end = max
      if (baseStr === '*' || baseStr === '') {
        start = min
      } else if (baseStr.includes('-')) {
        const [aStr, bStr] = baseStr.split('-')
        const a = normalizeToken(aStr, isDow)
        const b = normalizeToken(bStr, isDow)
        if (a === null || b === null || a < min || b > max || a > b) return null
        start = a
        end = b
      } else {
        const a = normalizeToken(baseStr, isDow)
        if (a === null || a < min || a > max) return null
        start = a
      }
      for (let v = start; v <= end; v += step) values.add(v)
    } else if (p.includes('-')) {
      const [aStr, bStr] = p.split('-')
      const a = normalizeToken(aStr, isDow)
      const b = normalizeToken(bStr, isDow)
      if (a === null || b === null || a < min || b > max) return null
      if (a <= b) {
        for (let v = a; v <= b; v++) values.add(v)
      } else if (isDow) {
        // 如 FRI-MON 跨周循环
        for (let v = a; v <= max; v++) values.add(v)
        for (let v = min; v <= b; v++) values.add(v)
      } else {
        return null
      }
    } else {
      const n = normalizeToken(p, isDow)
      if (n === null || n < min || n > max) return null
      values.add(n)
    }
  }
  if (!values.size && !lastDay) return null
  return { any: false, noSpec: false, lastDay, values }
}

export interface CronValidationResult {
  valid: boolean
  error?: string
  parts: string[]
  parsed?: {
    sec: ParsedField
    min: ParsedField
    hour: ParsedField
    dom: ParsedField
    month: ParsedField
    dow: ParsedField
  }
}

export function validateQuartzCron(expr: string): CronValidationResult {
  const trimmed = (expr || '').trim()
  if (!trimmed) return { valid: false, error: '请输入 Quartz Cron 表达式', parts: [] }
  const parts = trimmed.split(/\s+/)
  if (parts.length < 6 || parts.length > 7) {
    return { valid: false, error: `Quartz Cron 需包含 6 位（秒 分 时 日 月 周），当前为 ${parts.length} 位`, parts }
  }
  const sec = parseQuartzField(parts[0], 0, 59, false)
  if (!sec) return { valid: false, error: `「秒」字段格式无效：${parts[0]}`, parts }
  const min = parseQuartzField(parts[1], 0, 59, false)
  if (!min) return { valid: false, error: `「分」字段格式无效：${parts[1]}`, parts }
  const hour = parseQuartzField(parts[2], 0, 23, false)
  if (!hour) return { valid: false, error: `「时」字段格式无效：${parts[2]}`, parts }
  const dom = parseQuartzField(parts[3], 1, 31, true)
  if (!dom) return { valid: false, error: `「日」字段格式无效：${parts[3]}`, parts }
  const month = parseQuartzField(parts[4], 1, 12, false)
  if (!month) return { valid: false, error: `「月」字段格式无效：${parts[4]}`, parts }
  const dow = parseQuartzField(parts[5], 1, 7, true, true)
  if (!dow) return { valid: false, error: `「周」字段格式无效：${parts[5]}`, parts }

  if (dom.noSpec && dow.noSpec) {
    return { valid: false, error: '「日」与「周」不能同时为 ?', parts }
  }
  if (!dom.noSpec && !dow.noSpec) {
    return { valid: false, error: 'Quartz 规则要求「日」与「周」其中之一必须为 ?', parts }
  }

  return { valid: true, parts: parts.slice(0, 6), parsed: { sec, min, hour, dom, month, dow } }
}

function sortedArr(set: Set<number>): number[] {
  return Array.from(set).sort((a, b) => a - b)
}

function pad2(n: number): string {
  return String(n).padStart(2, '0')
}

export function getNextQuartzRuns(expr: string, count = 5, from = new Date()): string[] {
  const res = validateQuartzCron(expr)
  if (!res.valid || !res.parsed) return []

  const { sec, min, hour, dom, month, dow } = res.parsed
  const secs = sortedArr(sec.values)
  const mins = sortedArr(min.values)
  const hours = sortedArr(hour.values)
  const months = sortedArr(month.values)
  if (!secs.length || !mins.length || !hours.length || !months.length) return []

  const runs: string[] = []
  const start = new Date(from.getTime())
  start.setMilliseconds(0)
  start.setSeconds(start.getSeconds() + 1)

  let y = start.getFullYear()
  let mo = start.getMonth() + 1
  let d = start.getDate()
  let h = start.getHours()
  let mi = start.getMinutes()
  let s = start.getSeconds()
  const maxYear = y + 5

  let guard = 0
  while (runs.length < count && y <= maxYear && guard < 20000) {
    guard += 1

    // 1. 匹配月份
    const nextMo = months.find((m) => m >= mo)
    if (nextMo === undefined) {
      y += 1
      mo = months[0]
      d = 1
      h = hours[0]
      mi = mins[0]
      s = secs[0]
      continue
    }
    if (nextMo !== mo) {
      mo = nextMo
      d = 1
      h = hours[0]
      mi = mins[0]
      s = secs[0]
    }

    // 2. 匹配日期 / 星期
    const daysInMonth = new Date(y, mo, 0).getDate()
    let matchedDay: number | null = null
    for (let cand = d; cand <= daysInMonth; cand++) {
      const domOk = dom.noSpec || dom.values.has(cand) || (dom.lastDay && cand === daysInMonth)
      const qDow = new Date(y, mo - 1, cand).getDay() + 1
      const dowOk = dow.noSpec || dow.values.has(qDow)
      if (domOk && dowOk) {
        matchedDay = cand
        break
      }
    }
    if (matchedDay === null) {
      mo += 1
      if (mo > 12) {
        mo = 1
        y += 1
      }
      d = 1
      h = hours[0]
      mi = mins[0]
      s = secs[0]
      continue
    }
    if (matchedDay !== d) {
      d = matchedDay
      h = hours[0]
      mi = mins[0]
      s = secs[0]
    }

    // 3. 匹配小时
    const nextH = hours.find((x) => x >= h)
    if (nextH === undefined) {
      d += 1
      h = hours[0]
      mi = mins[0]
      s = secs[0]
      continue
    }
    if (nextH !== h) {
      h = nextH
      mi = mins[0]
      s = secs[0]
    }

    // 4. 匹配分钟
    const nextMi = mins.find((x) => x >= mi)
    if (nextMi === undefined) {
      h += 1
      mi = mins[0]
      s = secs[0]
      continue
    }
    if (nextMi !== mi) {
      mi = nextMi
      s = secs[0]
    }

    // 5. 匹配秒
    const nextS = secs.find((x) => x >= s)
    if (nextS === undefined) {
      mi += 1
      s = secs[0]
      continue
    }
    s = nextS

    const hit = dayjs(new Date(y, mo - 1, d, h, mi, s))
    runs.push(formatPreviewTime(hit))

    // 推进 1 秒继续找下一次
    s += 1
    if (s >= 60) {
      s = 0
      mi += 1
    }
  }
  return runs
}

export function describeQuartzCron(expr: string): string {
  const res = validateQuartzCron(expr)
  if (!res.valid) return res.error || '表达式无效'
  const [s, m, h, d, mo, w] = res.parts

  // 常见高频模板精确语义
  if (h === '*' && d === '*' && mo === '*' && w === '?') {
    if (m.includes('/')) {
      const step = m.split('/')[1]
      return `每隔 ${step} 分钟执行一次（第 ${s} 秒触发）`
    }
    if (m === '*') {
      if (s.includes('/')) return `每隔 ${s.split('/')[1]} 秒执行一次`
      return `每分钟第 ${s} 秒执行`
    }
    return `每小时第 ${pad2(Number(m) || 0)} 分 ${pad2(Number(s) || 0)} 秒执行`
  }

  if (h.includes('/') && d === '*' && mo === '*' && w === '?') {
    const [startH, stepH] = h.split('/')
    const startText = startH === '0' || startH === '*' ? '' : `从 ${startH} 点起`
    return `${startText}每隔 ${stepH} 小时，在 ${pad2(Number(m) || 0)}:${pad2(Number(s) || 0)} 执行`
  }

  const timeStr =
    /^\d+$/.test(h) && /^\d+$/.test(m)
      ? `${pad2(Number(h))}:${pad2(Number(m))}${s !== '0' && /^\d+$/.test(s) ? ':' + pad2(Number(s)) : ''}`
      : `${h}时 ${m}分 ${s}秒`

  if (d === '*' && mo === '*' && w === '?') {
    return `每天 ${timeStr} 执行`
  }

  if (d === '?' && mo === '*' && w !== '?' && w !== '*') {
    if (w.toUpperCase() === 'MON-FRI' || w === '2-6') return `每个工作日（周一至周五）${timeStr} 执行`
    if (w.toUpperCase() === 'SAT,SUN' || w.toUpperCase() === 'SUN,SAT') return `每周末（周六、周日）${timeStr} 执行`
    const dowLabels = w
      .split(',')
      .map((item) => {
        const hit = QUARTZ_WEEKDAYS.find((wd) => wd.code === item.toUpperCase() || String(wd.num) === item)
        return hit ? hit.label : item
      })
      .join('、')
    return `每周 ${dowLabels} ${timeStr} 执行`
  }

  if (w === '?' && mo === '*' && d !== '*' && d !== '?') {
    if (d.toUpperCase() === 'L') return `每月最后一天 ${timeStr} 执行`
    const daysText = d
      .split(',')
      .map((x) => (x.toUpperCase() === 'L' ? '最后一天' : `${x}号`))
      .join('、')
    return `每月 ${daysText} ${timeStr} 执行`
  }

  const monthText = mo === '*' ? '每月' : `每年 ${mo} 月`
  const dayText = d === '?' ? `周 ${w}` : d === '*' ? '每日' : `${d} 日`
  return `${monthText} ${dayText} ${timeStr} 执行`
}

export function formatScheduleSummary(scheduleType?: string, scheduleExpr?: string): string {
  const t = (scheduleType || 'MANUAL').toUpperCase()
  const e = (scheduleExpr || '').trim()
  if (t === 'MANUAL' || !e) return '手动触发'
  if (t === 'INTERVAL') {
    const sec = Number(e)
    if (!Number.isNaN(sec) && sec > 0) {
      const { value, unit } = decomposeSeconds(sec)
      return `每 ${value} ${UNIT_LABELS[unit]}`
    }
    return `周期 ${e}s`
  }
  if (t === 'ONCE') {
    const dt = dayjs(e)
    return dt.isValid() ? `定时 ${dt.format('MM-DD HH:mm')}` : `指定时间`
  }
  if (t === 'CRON') {
    const desc = describeQuartzCron(e)
    return desc.length > 18 ? `${e}` : desc
  }
  return `${t} ${e}`
}

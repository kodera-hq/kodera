import type { ApiProblem } from '../../api/client'

const W3 = 'SunMonTueWedThuFriSat'
const MON = 'JanFebMarAprMayJunJulAugSepOctNovDec'
const HTTP_DATE =
  /^(?:(?:([A-Z][a-z]{2}), (\d{2}) ([A-Z][a-z]{2}) (\d{4})|(Sunday|Monday|Tuesday|Wednesday|Thursday|Friday|Saturday), (\d{2})-([A-Z][a-z]{2})-(\d{2})) (\d{2}):(\d{2}):(\d{2}) GMT|([A-Z][a-z]{2}) ([A-Z][a-z]{2}) ( \d|\d{2}) (\d{2}):(\d{2}):(\d{2}) (\d{4}))$/

function parseHttpDateMs(s: string): number | undefined {
  const m = HTTP_DATE.exec(s)
  if (!m) return undefined
  const dow = W3.indexOf((m[1] ?? m[5] ?? m[12])!.slice(0, 3))
  const mon = MON.indexOf((m[3] ?? m[7] ?? m[13])!)
  const day = +(m[2] ?? m[6] ?? m[14])!
  const h = +(m[9] ?? m[15])!
  const min = +(m[10] ?? m[16])!
  const sec = +(m[11] ?? m[17])!
  if (dow < 0 || mon < 0 || h > 23 || min > 59 || sec > 59) return undefined
  let y = +(m[4] ?? m[18])!
  if (m[8]) {
    const n = new Date()
    const ny = n.getUTCFullYear()
    const cut = n.setUTCFullYear(ny + 50)
    y = ny - (ny % 100) + +m[8]
    if (Date.UTC(y, mon / 3, day, h, min, sec) > cut) y -= 100
    else if (Date.UTC(y + 100, mon / 3, day, h, min, sec) <= cut) y += 100
  }
  const ms = Date.UTC(y, mon / 3, day, h, min, sec)
  const d = new Date(ms)
  return d.getUTCFullYear() === y &&
    d.getUTCMonth() === mon / 3 &&
    d.getUTCDate() === day &&
    d.getUTCDay() === dow / 3
    ? ms
    : undefined
}

function retryAfterHeaderSeconds(raw: string | null): number | undefined {
  const trimmed = raw?.trim()
  if (!trimmed) return undefined
  if (/^\d{1,16}$/.test(trimmed)) {
    const parsed = Number(trimmed)
    return Number.isSafeInteger(parsed) ? parsed : undefined
  }
  const untilMs = parseHttpDateMs(trimmed)
  return untilMs === undefined ? undefined : Math.max(0, Math.ceil((untilMs - Date.now()) / 1000))
}

/**
 * Extracts a bounded Retry-After delay (in seconds) for confidential relay operations:
 * prefers a finite non-negative JSON `retry_after_s` field and falls back to the HTTP
 * `Retry-After` header (integer seconds or RFC 9110 HTTP-date).
 */
export function confidentialRetryAfterS(problem: ApiProblem): number | undefined {
  if (
    typeof problem.retryAfterS === 'number' &&
    Number.isFinite(problem.retryAfterS) &&
    problem.retryAfterS >= 0
  ) {
    return problem.retryAfterS
  }
  return retryAfterHeaderSeconds(problem.retryAfterHeader ?? null)
}

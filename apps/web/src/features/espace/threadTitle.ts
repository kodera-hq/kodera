/**
 * Derives a concise, sanitized thread subject from a root message body when plaintext is allowed,
 * stripping leading Markdown heading, emphasis, and blockquote markers (`# `, `**...**`, `> `).
 */
export function deriveThreadTitle(
  body: string | undefined,
  fallbackTitle: string,
  permitted = true
): string {
  if (!permitted || typeof body !== 'string') return fallbackTitle
  const firstLine = body
    .split(/\r?\n/u)
    .map((line) => line.trim())
    .find((line) => line.length > 0)
  if (!firstLine) return fallbackTitle
  const cleaned = firstLine
    .replace(/^#{1,6}\s+/u, '')
    .replace(/^\*\*([^*]+)\*\*$/u, '$1')
    .replace(/^>\s*/u, '')
    .trim()
  if (!cleaned) return fallbackTitle
  return cleaned.length > 56 ? `${cleaned.slice(0, 55).trimEnd()}…` : cleaned
}

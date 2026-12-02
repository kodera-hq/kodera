// What a developer link names, read from the checked address alone (`safeUnfurl.ts`): a GitHub
// pull request, issue or commit, a GitLab merge request, issue or commit, or a Linear issue. Core's
// `UnfurlResult` stays plain text; this structure is derived on the console and asks no one.
//
// Only an exact `https` host on the default port is recognised, so `github.com.example.org`,
// `evil.example/github.com/...` or a credentialled address never draw a developer card. Every path
// segment is matched whole against an anchored pattern with no nested repetition: parsing is
// linear in the address's length, which `safeHref` already bounds.

export type DeveloperProvider = 'github' | 'gitlab' | 'linear'
export type DeveloperKind = 'pull_request' | 'merge_request' | 'issue' | 'commit'
export type DeveloperState = 'open' | 'merged' | 'closed' | 'draft'

export interface DeveloperUnfurlMeta {
  provider: DeveloperProvider
  kind: DeveloperKind
  /** `owner/repo` on GitHub, the full `group/…/project` namespace on GitLab, the Linear workspace. */
  repo: string
  /** `#42`, `!45`, `ENG-42`, or a commit's first seven hex digits. */
  reference: string
  /** Only when the page's own text states it; omitted rather than guessed. */
  state?: DeveloperState | undefined
}

const HOSTS: Readonly<Record<string, DeveloperProvider>> = {
  'github.com': 'github',
  'www.github.com': 'github',
  'gitlab.com': 'gitlab',
  'www.gitlab.com': 'gitlab',
  'linear.app': 'linear',
}

const GITHUB_OWNER = /^[A-Za-z0-9][A-Za-z0-9-]{0,38}$/
const NAME = /^[A-Za-z0-9_.-]{1,100}$/
const NUMBER = /^[1-9][0-9]{0,9}$/
const SHA = /^[0-9a-fA-F]{7,40}$/
const LINEAR_WORKSPACE = /^[a-z0-9][a-z0-9-]{0,63}$/
const LINEAR_KEY = /^[A-Z][A-Z0-9]{0,9}-[0-9]{1,7}$/
/** GitLab allows deep groups; anything deeper is not a project page worth a card. */
const MAX_GITLAB_DEPTH = 20

function name(segment: string | undefined): segment is string {
  return segment !== undefined && NAME.test(segment) && segment !== '.' && segment !== '..'
}

function github(segments: readonly string[]): DeveloperUnfurlMeta | null {
  const [owner, repo, route, id] = segments
  if (owner === undefined || !GITHUB_OWNER.test(owner) || !name(repo) || id === undefined) {
    return null
  }
  const full = `${owner}/${repo}`
  if (route === 'pull' && NUMBER.test(id)) {
    return { provider: 'github', kind: 'pull_request', repo: full, reference: `#${id}` }
  }
  if (route === 'issues' && NUMBER.test(id)) {
    return { provider: 'github', kind: 'issue', repo: full, reference: `#${id}` }
  }
  if (route === 'commit' && SHA.test(id)) {
    return {
      provider: 'github',
      kind: 'commit',
      repo: full,
      reference: id.slice(0, 7).toLowerCase(),
    }
  }
  return null
}

function gitlab(segments: readonly string[]): DeveloperUnfurlMeta | null {
  const dash = segments.indexOf('-')
  // A project lives in at least one group: `group/project/-/…`.
  if (dash < 2 || dash > MAX_GITLAB_DEPTH) return null
  const namespace = segments.slice(0, dash)
  if (!namespace.every(name)) return null
  const route = segments[dash + 1]
  const id = segments[dash + 2]
  if (id === undefined) return null
  const repo = namespace.join('/')
  if (route === 'merge_requests' && NUMBER.test(id)) {
    return { provider: 'gitlab', kind: 'merge_request', repo, reference: `!${id}` }
  }
  if (route === 'issues' && NUMBER.test(id)) {
    return { provider: 'gitlab', kind: 'issue', repo, reference: `#${id}` }
  }
  if (route === 'commit' && SHA.test(id)) {
    return { provider: 'gitlab', kind: 'commit', repo, reference: id.slice(0, 7).toLowerCase() }
  }
  return null
}

function linear(segments: readonly string[]): DeveloperUnfurlMeta | null {
  const [workspace, route, key] = segments
  if (
    workspace === undefined ||
    !LINEAR_WORKSPACE.test(workspace) ||
    route !== 'issue' ||
    key === undefined ||
    !LINEAR_KEY.test(key)
  ) {
    return null
  }
  return { provider: 'linear', kind: 'issue', repo: workspace, reference: key }
}

/** A word's letters, lower-cased: `[Merged]` and `Merged,` both read `merged`. */
function word(text: string, from: number): string {
  let start = from
  while (start < text.length && text[start] === ' ') start += 1
  let end = start
  while (end < text.length) {
    const code = text.charCodeAt(end)
    if (code < 97 || code > 122) break
    end += 1
  }
  return text.slice(start, end)
}

const STATES = new Map<string, DeveloperState>([
  ['open', 'open'],
  ['opened', 'open'],
  ['merged', 'merged'],
  ['closed', 'closed'],
  ['draft', 'draft'],
])

/**
 * The state the page states in so many words, or undefined. Only explicit forms count — a
 * `State: Merged` fact, a `[Draft]`/`(Merged)` tag, or a `Draft:` / `WIP:` title prefix — so a
 * title that merely contains « closed » never paints a pull request closed.
 */
export function inferDeveloperState(
  kind: DeveloperKind,
  title: string,
  description: string
): DeveloperState | undefined {
  if (kind === 'commit') return undefined
  const heading = title.toLowerCase()
  const changes = kind === 'pull_request' || kind === 'merge_request'
  if (changes && (heading.startsWith('draft:') || heading.startsWith('wip:'))) return 'draft'
  let found: DeveloperState | undefined
  for (const text of [heading, description.toLowerCase()]) {
    for (const label of ['state:', 'status:']) {
      const at = text.indexOf(label)
      if (at !== -1) found ??= STATES.get(word(text, at + label.length))
    }
    for (const [open, close] of [
      ['[', ']'],
      ['(', ')'],
    ] as const) {
      let at = text.indexOf(open)
      // Each tag is looked at once; the scan only moves forward.
      while (found === undefined && at !== -1) {
        const inner = word(text, at + 1)
        if (text[at + 1 + inner.length] === close) found = STATES.get(inner)
        at = text.indexOf(open, at + 1)
      }
    }
  }
  if (found === undefined) return undefined
  // An issue is only ever open or closed; merged and draft belong to changes.
  if (!changes && (found === 'merged' || found === 'draft')) return undefined
  return found
}

/** The developer resource an address names, or null for any other address. */
export function developerUnfurl(
  href: string,
  text: { title?: string | undefined; description?: string | undefined } = {}
): DeveloperUnfurlMeta | null {
  if (href.length > 2048) return null
  let url: URL
  try {
    url = new URL(href)
  } catch {
    return null
  }
  if (url.protocol !== 'https:' || url.port !== '' || url.username !== '' || url.password !== '') {
    return null
  }
  const provider = Object.hasOwn(HOSTS, url.hostname) ? HOSTS[url.hostname] : undefined
  if (provider === undefined) return null
  const segments = url.pathname.split('/').slice(1)
  // A trailing slash leaves an empty last segment; an empty one anywhere else is not a resource.
  if (segments.at(-1) === '') segments.pop()
  if (segments.length > MAX_GITLAB_DEPTH + 8 || segments.includes('')) return null
  const meta =
    provider === 'github'
      ? github(segments)
      : provider === 'gitlab'
        ? gitlab(segments)
        : linear(segments)
  if (meta === null) return null
  const state = inferDeveloperState(meta.kind, text.title ?? '', text.description ?? '')
  return state === undefined ? meta : { ...meta, state }
}

import { describe, expect, it } from 'vitest'
import { developerUnfurl, inferDeveloperState } from './developerUnfurl'
import { safeUnfurl } from './safeUnfurl'

describe('a GitHub link', () => {
  it('names a pull request by repository and number', () => {
    expect(developerUnfurl('https://github.com/kodera-hq/kodera/pull/42')).toEqual({
      provider: 'github',
      kind: 'pull_request',
      repo: 'kodera-hq/kodera',
      reference: '#42',
    })
  })

  it('still names the pull request on one of its tabs, with a query or a fragment', () => {
    for (const href of [
      'https://github.com/kodera-hq/kodera/pull/42/files',
      'https://github.com/kodera-hq/kodera/pull/42/',
      'https://github.com/kodera-hq/kodera/pull/42?diff=split#discussion',
      'https://www.github.com/kodera-hq/kodera/pull/42',
    ]) {
      expect(developerUnfurl(href)).toMatchObject({ kind: 'pull_request', reference: '#42' })
    }
  })

  it('names an issue', () => {
    expect(developerUnfurl('https://github.com/octo/my.repo_name-2/issues/9')).toEqual({
      provider: 'github',
      kind: 'issue',
      repo: 'octo/my.repo_name-2',
      reference: '#9',
    })
  })

  it('names a commit by its first seven hex digits, lower-cased', () => {
    expect(
      developerUnfurl(
        'https://github.com/octo/repo/commit/A1B2C3D4E5F60718293A4B5C6D7E8F9012345678'
      )
    ).toEqual({ provider: 'github', kind: 'commit', repo: 'octo/repo', reference: 'a1b2c3d' })
    expect(developerUnfurl('https://github.com/octo/repo/commit/abcdef0')).toMatchObject({
      reference: 'abcdef0',
    })
  })

  it('refuses a malformed number, sha, owner or repository', () => {
    for (const href of [
      'https://github.com/octo/repo/pull/0',
      'https://github.com/octo/repo/pull/12a',
      'https://github.com/octo/repo/pull/',
      'https://github.com/octo/repo/pull/12345678901',
      'https://github.com/octo/repo/commit/abc123',
      'https://github.com/octo/repo/commit/xyz1234',
      'https://github.com/octo/repo/commit/' + 'a'.repeat(41),
      'https://github.com/-octo/repo/pull/1',
      'https://github.com/octo/../pull/1',
      'https://github.com/octo/repo/tree/main',
      'https://github.com/octo/repo',
      'https://github.com/octo//pull/1',
      'https://github.com/octo/re%2Fpo/pull/1',
    ]) {
      expect(developerUnfurl(href), href).toBeNull()
    }
  })
})

describe('a GitLab link', () => {
  it('names a merge request in a nested namespace', () => {
    expect(
      developerUnfurl('https://gitlab.com/group/sub-group/project/-/merge_requests/45')
    ).toEqual({
      provider: 'gitlab',
      kind: 'merge_request',
      repo: 'group/sub-group/project',
      reference: '!45',
    })
  })

  it('names an issue and a commit', () => {
    expect(developerUnfurl('https://gitlab.com/group/project/-/issues/45')).toEqual({
      provider: 'gitlab',
      kind: 'issue',
      repo: 'group/project',
      reference: '#45',
    })
    expect(
      developerUnfurl(
        'https://gitlab.com/group/project/-/commit/0123456789abcdef0123456789abcdef01234567'
      )
    ).toEqual({ provider: 'gitlab', kind: 'commit', repo: 'group/project', reference: '0123456' })
  })

  it('refuses a project with no group, no separator, or an unknown route', () => {
    for (const href of [
      'https://gitlab.com/project/-/merge_requests/1',
      'https://gitlab.com/group/project/merge_requests/1',
      'https://gitlab.com/group/project/-/pipelines/1',
      'https://gitlab.com/group/project/-/merge_requests/abc',
      'https://gitlab.com/-/merge_requests/1',
      'https://gitlab.com/' + 'g/'.repeat(30) + 'p/-/issues/1',
    ]) {
      expect(developerUnfurl(href), href).toBeNull()
    }
  })
})

describe('a Linear link', () => {
  it('names an issue by its key, with or without its slug', () => {
    const issue = { provider: 'linear', kind: 'issue', repo: 'kodera', reference: 'ENG-42' }
    expect(developerUnfurl('https://linear.app/kodera/issue/ENG-42')).toEqual(issue)
    expect(developerUnfurl('https://linear.app/kodera/issue/ENG-42/fix-the-thing')).toEqual(issue)
  })

  it('refuses a malformed key or route', () => {
    for (const href of [
      'https://linear.app/kodera/issue/eng-42',
      'https://linear.app/kodera/issue/ENG42',
      'https://linear.app/kodera/issue/1ENG-42',
      'https://linear.app/kodera/issue/ENGINEERING1-42',
      'https://linear.app/kodera/issue/ENG-12345678',
      'https://linear.app/kodera/project/ENG-42',
      'https://linear.app/Kodera/issue/ENG-42',
    ]) {
      expect(developerUnfurl(href), href).toBeNull()
    }
  })
})

describe('an address that only looks like a developer host', () => {
  it('draws no developer card for a spoofed host, scheme, port or credentials', () => {
    for (const href of [
      'http://github.com/octo/repo/pull/1',
      'https://github.com:8443/octo/repo/pull/1',
      'https://github.com.evil.example/octo/repo/pull/1',
      'https://evilgithub.com/octo/repo/pull/1',
      'https://evil.example/github.com/octo/repo/pull/1',
      'https://github.com@evil.example/octo/repo/pull/1',
      'https://user:pass@github.com/octo/repo/pull/1',
      'https://api.github.com/octo/repo/pull/1',
      'https://gitlab.com.evil.example/group/project/-/issues/1',
      'https://linear.app.evil.example/kodera/issue/ENG-1',
      'javascript:alert(1)//github.com/octo/repo/pull/1',
      'data:text/html,https://github.com/octo/repo/pull/1',
      'file:///github.com/octo/repo/pull/1',
      'https://127.0.0.1/octo/repo/pull/1',
      'not a url',
      'https://github.com/' + 'a'.repeat(3000),
    ]) {
      expect(developerUnfurl(href), href).toBeNull()
    }
  })

  it('stays linear on an adversarial path and title', () => {
    const path = 'https://gitlab.com/' + 'a/'.repeat(900) + '-/issues/1'
    const title = '['.repeat(20_000) + '(state:'.repeat(5_000)
    const started = performance.now()
    expect(developerUnfurl(path)).toBeNull()
    expect(inferDeveloperState('pull_request', title, title)).toBeUndefined()
    expect(performance.now() - started).toBeLessThan(500)
  })
})

describe("a developer resource's state", () => {
  it('is read only from explicit forms', () => {
    expect(inferDeveloperState('pull_request', 'Add retries', 'State: Merged · Labels: ci')).toBe(
      'merged'
    )
    expect(inferDeveloperState('pull_request', 'Draft: Add retries', '')).toBe('draft')
    expect(inferDeveloperState('merge_request', 'WIP: Add retries', '')).toBe('draft')
    expect(inferDeveloperState('pull_request', '[Closed] Add retries', '')).toBe('closed')
    expect(inferDeveloperState('issue', 'Login fails (open)', '')).toBe('open')
    expect(inferDeveloperState('issue', 'Login fails', 'Status: closed')).toBe('closed')
  })

  it('is omitted rather than guessed', () => {
    expect(inferDeveloperState('pull_request', 'Fix closed connection leak', '')).toBeUndefined()
    expect(
      inferDeveloperState('pull_request', 'Merge draft pages', 'Opened by octo')
    ).toBeUndefined()
    expect(inferDeveloperState('pull_request', '[Unknown] x', 'State: pending')).toBeUndefined()
    expect(
      inferDeveloperState('pull_request', '[constructor] Fix (toString)', 'State: constructor')
    ).toBeUndefined()
    expect(
      inferDeveloperState('issue', '[__proto__] Prototype check', 'Status: valueOf')
    ).toBeUndefined()
    expect(inferDeveloperState('commit', 'State: merged', '')).toBeUndefined()
    // An issue is never merged or a draft.
    expect(inferDeveloperState('issue', 'Draft: plan', 'State: merged')).toBeUndefined()
  })

  it('travels with the link preview, which keeps every existing field', () => {
    const sent = 'https://github.com/kodera-hq/kodera/pull/42'
    expect(
      safeUnfurl(
        {
          url: sent,
          canonicalUrl: sent,
          title: 'Coexistence bridge',
          description: 'State: Merged',
          siteName: 'GitHub',
        },
        sent
      )
    ).toEqual({
      href: sent,
      host: 'github.com',
      title: 'Coexistence bridge',
      description: 'State: Merged',
      siteName: 'GitHub',
      developer: {
        provider: 'github',
        kind: 'pull_request',
        repo: 'kodera-hq/kodera',
        reference: '#42',
        state: 'merged',
      },
    })
  })

  it('adds nothing to an ordinary link preview', () => {
    const sent = 'https://exemple.fr/article'
    const card = safeUnfurl({ url: sent, title: 'Un article' }, sent)
    expect(card).not.toBeNull()
    expect(card).not.toHaveProperty('developer')
  })
})

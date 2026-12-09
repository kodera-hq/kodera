import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { once } from 'node:events'
import { mkdtemp, mkdir, rm, writeFile } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { createInterface } from 'node:readline'
import { test } from 'node:test'

async function fixture(t, association = true) {
  const root = await mkdtemp(join(tmpdir(), 'web-association-'))
  t.after(() => rm(root, { recursive: true, force: true }))
  await mkdir(join(root, '.well-known'))
  await writeFile(join(root, 'index.html'), '<!doctype html><title>Fixture</title>')
  await writeFile(join(root, '.well-known', 'other.json'), '[]')
  if (association) await writeFile(join(root, '.well-known', 'assetlinks.json'), '[]')
  const child = spawn(
    process.execPath,
    [
      new URL('./static.mjs', import.meta.url).pathname,
      '--root',
      root,
      '--port',
      '0',
      '--prefix',
      '/console',
      '--claim-path',
      '/claim',
      '--core-origin',
      'https://core.fixture.test',
      '--provider-origin',
      'https://identity.fixture.test',
      '--matrix-domain',
      'kodera.fixture.test',
    ],
    { stdio: ['ignore', 'pipe', 'pipe'] }
  )
  const closed = once(child, 'close')
  t.after(async () => {
    child.kill('SIGTERM')
    await closed
  })
  const lines = createInterface({ input: child.stdout })
  const ready = await Promise.race([
    once(lines, 'line').then(([line]) => JSON.parse(line)),
    closed.then(() => {
      throw new Error('Static server exited before readiness')
    }),
  ])
  lines.close()
  return `http://127.0.0.1:${ready.port}`
}

test(
  'the exact root association document passes through even with a web prefix',
  { timeout: 10000 },
  async (t) => {
    const origin = await fixture(t)
    for (const method of ['GET', 'HEAD']) {
      const response = await fetch(origin + '/.well-known/assetlinks.json', { method })
      assert.equal(response.status, 200)
      assert.match(response.headers.get('content-type'), /^application\/json/)
      assert.equal(response.headers.get('cache-control'), 'no-store')
      assert.equal(await response.text(), method === 'GET' ? '[]' : '')
    }
    for (const path of [
      '/.well-known/other.json',
      '/.well-known/assetlinks.json/extra',
      '/console/.well-known/assetlinks.json',
      '/console/.hidden',
    ]) {
      assert.equal((await fetch(origin + path)).status, 404, path)
    }
  }
)

test(
  'a missing association document returns 404 rather than the SPA',
  { timeout: 10000 },
  async (t) => {
    const origin = await fixture(t, false)
    assert.equal((await fetch(origin + '/.well-known/assetlinks.json')).status, 404)
  }
)

test(
  'the Android browser fallback never caches or forwards its referrer',
  { timeout: 10000 },
  async (t) => {
    const origin = await fixture(t)
    const response = await fetch(
      origin + '/console/espace/callback/android?state=fixture&loginToken=fixture'
    )
    assert.equal(response.status, 200)
    assert.equal(response.headers.get('referrer-policy'), 'no-referrer')
    assert.equal(response.headers.get('cache-control'), 'no-store')
    assert.doesNotMatch(await response.text(), /loginToken/)
  }
)

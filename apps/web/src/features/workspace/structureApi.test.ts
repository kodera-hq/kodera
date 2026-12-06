import { http, HttpResponse } from 'msw/http'
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it } from 'vitest'
import { server } from '../../mocks/server'
import { ORG_ID, signInSynthetic } from '../people/test-support'
import { ApiProblem } from '../../api/client'
import { IamUnsupported } from './iamApi'
import * as api from './structureApi'

const BASE = '*/api/v1/organisations/:org/workspace'
const category = { id: 'cat', name: 'General', position: 0, template_key: null, etag: '"cat1"' }
const channel = {
  id: 'room',
  category_id: 'cat',
  name: 'welcome',
  topic: '',
  kind: 'text',
  position: 0,
  lifecycle: 'active',
  room_state: 'pending',
  template_key: null,
  access: { mode: 'inherit' },
  etag: '"room1"',
}
const access = {
  channel_id: 'room',
  mode: 'inherit',
  visibility: 'organisation',
  allow_members: [],
  deny_members: ['blocked'],
  read_only: false,
  listen_only: false,
}
beforeAll(() => server.listen({ onUnhandledFrame: 'error' }))
beforeEach(signInSynthetic)
afterEach(() => server.resetHandlers())
afterAll(() => server.close())

describe('workspace structure transport', () => {
  it('reads the complete administrative structure and response tag', async () => {
    server.use(
      http.get(`${BASE}/administration`, () =>
        HttpResponse.json(
          {
            organisation_id: ORG_ID,
            id: 'w',
            categories: [{ ...category, channels: [channel] }],
            uncategorised_channels: [],
          },
          { headers: { ETag: '"w1"' } }
        )
      )
    )
    expect(await api.getWorkspaceAdministration(ORG_ID)).toMatchObject({
      etag: '"w1"',
      categories: [{ etag: '"cat1"', channels: [channel] }],
    })
  })
  it('creates, patches and deletes categories with conditional and idempotent headers', async () => {
    server.use(
      http.post(`${BASE}/categories`, async ({ request }) => {
        expect(request.headers.get('Idempotency-Key')).toBe('category-intention-0001')
        expect(await request.json()).toEqual({ name: 'General' })
        return HttpResponse.json(category, { status: 201 })
      }),
      http.patch(`${BASE}/categories/:id`, async ({ request }) => {
        expect(request.headers.get('Content-Type')).toBe('application/merge-patch+json')
        expect(request.headers.get('If-Match')).toBe(category.etag)
        expect(await request.json()).toEqual({ name: 'New', position: 1 })
        return HttpResponse.json({ ...category, name: 'New' }, { headers: { ETag: '"cat2"' } })
      }),
      http.delete(`${BASE}/categories/:id`, ({ request }) => {
        expect(request.headers.get('If-Match')).toBe('"cat2"')
        return new HttpResponse(null, { status: 204 })
      })
    )
    await api.createWorkspaceCategory(ORG_ID, { name: 'General' }, 'category-intention-0001')
    const saved = await api.patchWorkspaceCategory(
      ORG_ID,
      'cat',
      { name: 'New', position: 1 },
      category.etag
    )
    expect(saved.etag).toBe('"cat2"')
    await api.deleteWorkspaceCategory(ORG_ID, 'cat', saved.etag)
  })
  it('creates, moves, archives and restores channels', async () => {
    server.use(
      http.post(`${BASE}/channels`, async ({ request }) => {
        expect(request.headers.get('Idempotency-Key')).toMatch(/^[a-f0-9-]{36}$/u)
        expect(await request.json()).toEqual({
          category_id: null,
          kind: 'text',
          name: 'welcome',
          topic: '',
          confidential: false,
        })
        return HttpResponse.json(channel, { status: 201 })
      }),
      http.patch(`${BASE}/channels/:id`, async ({ request }) => {
        expect(request.headers.get('Content-Type')).toBe('application/merge-patch+json')
        expect(request.headers.get('If-Match')).toBe(channel.etag)
        expect(await request.json()).toEqual({
          name: 'new',
          topic: 'Topic',
          category_id: null,
          position: 0,
        })
        return HttpResponse.json(channel)
      }),
      ...(['archive', 'unarchive'] as const).map((action) =>
        http.post(`${BASE}/channels/:id/actions/${action}`, async ({ request }) => {
          expect(request.headers.get('Idempotency-Key')).toMatch(/^[a-f0-9-]{36}$/u)
          expect(await request.text()).toBe('')
          return HttpResponse.json({
            ...channel,
            lifecycle: action === 'archive' ? 'archived' : 'active',
          })
        })
      )
    )
    await api.createWorkspaceChannel(ORG_ID, { category_id: null, kind: 'text', name: 'welcome' })
    await api.patchWorkspaceChannel(
      ORG_ID,
      'room',
      { name: 'new', topic: 'Topic', category_id: null, position: 0 },
      channel.etag
    )
    expect((await api.archiveWorkspaceChannel(ORG_ID, 'room')).lifecycle).toBe('archived')
    expect((await api.unarchiveWorkspaceChannel(ORG_ID, 'room')).lifecycle).toBe('active')
  })
  it('projects partial access policy into the complete flat contract without losing denied members', async () => {
    server.use(
      http.get(`${BASE}/channels/:id/access`, () =>
        HttpResponse.json(access, { headers: { ETag: '"a1"' } })
      ),
      http.patch(`${BASE}/channels/:id/access`, async ({ request }) => {
        expect(request.headers.get('Content-Type')).toBe('application/merge-patch+json')
        expect(request.headers.get('If-Match')).toBe('"a1"')
        const body = await request.json()
        expect(body).toEqual({
          mode: 'explicit',
          visibility: 'restricted',
          allow_members: [],
          deny_members: ['blocked'],
          read_only: false,
          listen_only: false,
        })
        return HttpResponse.json({ ...access, ...(body as object) }, { headers: { ETag: '"a2"' } })
      })
    )
    expect((await api.getChannelAccess(ORG_ID, 'room')).etag).toBe('"a1"')
    expect(
      (
        await api.patchChannelAccess(
          ORG_ID,
          'room',
          { mode: 'explicit', policy: { visibility: 'restricted' } },
          '"a1"'
        )
      ).etag
    ).toBe('"a2"')
  })
  it.each([404, 405, 501])('reports unsupported servers (%s)', async (status) => {
    server.use(http.get(`${BASE}/administration`, () => new HttpResponse(null, { status })))
    await expect(api.getWorkspaceAdministration(ORG_ID)).rejects.toBeInstanceOf(IamUnsupported)
  })
  it('preserves a registered missing-resource error', async () => {
    server.use(
      http.get(`${BASE}/administration`, () =>
        HttpResponse.json(
          { type: 'https://kodera.io/problems/not-found', title: 'Not found', status: 404 },
          { status: 404, headers: { 'Content-Type': 'application/problem+json' } }
        )
      )
    )
    await expect(api.getWorkspaceAdministration(ORG_ID)).rejects.toBeInstanceOf(ApiProblem)
  })
})

it('deletes a channel conditionally and accepts an empty 204 response', async () => {
  server.use(
    http.delete(`${BASE}/channels/:id`, ({ request }) => {
      expect(request.headers.get('If-Match')).toBe('"channel-tag"')
      return new HttpResponse(null, { status: 204 })
    })
  )
  await expect(api.deleteWorkspaceChannel(ORG_ID, 'room', '"channel-tag"')).resolves.toBeUndefined()
})

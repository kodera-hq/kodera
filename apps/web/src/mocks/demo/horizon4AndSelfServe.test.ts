// @vitest-environment node
import { setupServer } from 'msw/node'
import { afterAll, beforeAll, expect, it } from 'vitest'
import { horizon4DemoHandlers } from './horizon4AndSelfServe'

const base = 'https://demo.invalid/api/v1'
const org = '01950000-0000-7000-8000-0000000000b1'
const room = '01950000-0000-7000-8000-0000000000c1'
const device = '01950000-0000-7000-8000-0000000000d1'
const server = setupServer(...horizon4DemoHandlers(base, () => ({ 'X-Request-Id': 'demo' })))
beforeAll(() => server.listen({ onUnhandledFrame: 'error' }))
afterAll(() => server.close())

const publish = (revision: number) =>
  fetch(`${base}/organisations/${org}/confidential/verification-bundles`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'Idempotency-Key': `demo-${revision}` },
    body: JSON.stringify({ deviceId: device, revision }),
  })

it('answers a stale cross-signing revision with the next one Core would accept', async () => {
  const stale = await publish(3)
  expect(stale.status).toBe(409)
  expect(stale.headers.get('X-Kodera-Next-Verification-Revision')).toBe('1')
  const first = await publish(1)
  expect(first.status).toBe(201)
  expect(await first.json()).toEqual({ deviceId: device, revision: 1 })
  const replayed = await publish(1)
  expect(replayed.headers.get('X-Kodera-Next-Verification-Revision')).toBe('2')
})

it('discovers the requested room for the requesting device', async () => {
  const response = await fetch(
    `${base}/organisations/${org}/confidential/rooms/${room}/discovery?deviceId=${device}`
  )
  expect(response.status).toBe(200)
  expect(await response.json()).toMatchObject({
    roomId: room,
    channelId: room,
    deviceIds: [device],
    verificationBundles: [],
  })
})

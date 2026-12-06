// The demo's answers to the confidential relay (Core API 0.73.0). A demo holds no relay room, no
// device and no key: discovery and every read answer `not-found` (no relay names this channel for
// this device), and every write is refused (`forbidden`), both statuses the contract declares. The
// confidential panel then shows its own "not a member yet" and refusal states, never a fiction.

import { http, type HttpHandler } from 'msw/http'
import { problem } from '../problem'

export const CONFIDENTIAL_RELAY_DEMO_ROUTES: readonly string[] = [
  'POST /organisations/:organisation_id/confidential/rooms',
  'GET /organisations/:organisation_id/confidential/rooms/:room_id/discovery',
  'GET /organisations/:organisation_id/confidential/rooms/:room_id/envelopes',
  'POST /organisations/:organisation_id/confidential/rooms/:room_id/envelopes',
  'POST /organisations/:organisation_id/confidential/rooms/:room_id/commits',
  'POST /organisations/:organisation_id/confidential/rooms/:room_id/key-packages/claims',
  'POST /organisations/:organisation_id/confidential/rooms/:room_id/operations/:operation_id',
  'POST /organisations/:organisation_id/confidential/verification-bundles',
]

export function confidentialRelayDemoHandlers(base: string): HttpHandler[] {
  const absent = () => problem('https://kodera.io/problems/not-found')
  const refused = () => problem('https://kodera.io/problems/forbidden')
  const rooms = `${base}/organisations/:organisation_id/confidential/rooms`
  return [
    http.post(rooms, refused),
    http.get(`${rooms}/:room_id/discovery`, absent),
    http.get(`${rooms}/:room_id/envelopes`, absent),
    http.post(`${rooms}/:room_id/envelopes`, refused),
    http.post(`${rooms}/:room_id/commits`, refused),
    http.post(`${rooms}/:room_id/key-packages/claims`, refused),
    http.post(`${rooms}/:room_id/operations/:operation_id`, absent),
    http.post(`${base}/organisations/:organisation_id/confidential/verification-bundles`, refused),
  ]
}

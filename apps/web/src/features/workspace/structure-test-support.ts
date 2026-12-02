import type { AdminChannel, Administration, ChannelAccess } from './structureApi'
import { ORG } from './admin/test-support'

export const ADMIN_CHANNEL: AdminChannel = {
  id: 'c-general',
  category_id: 'cat',
  kind: 'text',
  name: 'general',
  topic: 'Team chat',
  template_key: null,
  lifecycle: 'active',
  room_state: 'ready',
  position: 0,
  access: { mode: 'inherit' },
  etag: '"c1"',
}
export const ADMINISTRATION: Administration = {
  id: 'w1',
  organisation_id: ORG,
  etag: '"w1"',
  categories: [
    {
      id: 'cat',
      name: 'General',
      template_key: null,
      position: 0,
      etag: '"cat1"',
      channels: [ADMIN_CHANNEL],
    },
    { id: 'empty', name: 'Empty', template_key: null, position: 1, etag: '"cat2"', channels: [] },
  ],
  uncategorised_channels: [
    { ...ADMIN_CHANNEL, id: 'archived', name: 'old', category_id: null, lifecycle: 'archived' },
  ],
}
export const CHANNEL_ACCESS: ChannelAccess = {
  channel_id: ADMIN_CHANNEL.id,
  mode: 'inherit',
  visibility: 'organisation',
  allow_members: [],
  deny_members: ['blocked'],
  read_only: false,
  listen_only: false,
  etag: '"a1"',
}

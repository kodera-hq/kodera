import { ApiProblem, coreApi } from '../../api/client'
import type { components } from '../../api/schema'
import { IamUnsupported } from './iamApi'

type Schemas = components['schemas']
export type AdminCategory = Schemas['WorkspaceAdministrationCategory']
export type AdminChannel = Schemas['WorkspaceAdminChannel']
export type Administration = Schemas['WorkspaceAdministration'] & { etag: string }
export type ChannelAccess = Schemas['ChannelAccess'] & { etag: string }
export type AccessPolicy = Omit<Schemas['ChannelAccessPatchRequest'], 'mode'>
export type AccessPatch = { mode: 'inherit' | 'explicit'; policy?: Partial<AccessPolicy> }
const mergePatch = { 'Content-Type': 'application/merge-patch+json' }
const org = (organisationId: string) => ({ organisation_id: organisationId })
const channel = (organisationId: string, channelId: string) => ({
  ...org(organisationId),
  channel_id: channelId,
})

async function governed<T>(
  request: Promise<{ data?: T; response: Response }>
): Promise<{ data: T | undefined; etag: string | null }> {
  try {
    const { data, response } = await request
    return { data, etag: response.headers.get('ETag') }
  } catch (error) {
    if (
      error instanceof ApiProblem &&
      (error.status === 405 ||
        error.status === 501 ||
        (error.status === 404 && error.type === null))
    )
      throw new IamUnsupported()
    throw error
  }
}
function tagged<T extends { etag?: string }>(result: {
  data: T | undefined
  etag: string | null
}): T & { etag: string } {
  if (!result.data) throw new Error('workspace structure unavailable')
  return { ...result.data, etag: result.etag ?? result.data.etag ?? '' }
}
export async function getWorkspaceAdministration(organisationId: string): Promise<Administration> {
  const result = await governed(
    coreApi().GET('/organisations/{organisation_id}/workspace/administration', {
      params: { path: org(organisationId) },
    })
  )
  if (
    !result.data ||
    !Array.isArray(result.data.categories) ||
    !Array.isArray(result.data.uncategorised_channels)
  )
    throw new Error('workspace administration unavailable')
  return { ...result.data, etag: result.etag ?? '' }
}
export async function createWorkspaceCategory(
  organisationId: string,
  body: Schemas['CategoryCreateRequest'],
  key: string = crypto.randomUUID()
) {
  return tagged(
    await governed(
      coreApi().POST('/organisations/{organisation_id}/workspace/categories', {
        params: { path: org(organisationId), header: { 'Idempotency-Key': key } },
        body,
      })
    )
  )
}
export async function patchWorkspaceCategory(
  organisationId: string,
  categoryId: string,
  body: Schemas['CategoryPatchRequest'],
  etag: string
) {
  return tagged(
    await governed(
      coreApi().PATCH('/organisations/{organisation_id}/workspace/categories/{category_id}', {
        headers: mergePatch,
        params: {
          path: { ...org(organisationId), category_id: categoryId },
          header: { 'If-Match': etag },
        },
        body,
      })
    )
  )
}
export async function deleteWorkspaceCategory(
  organisationId: string,
  categoryId: string,
  etag?: string
) {
  await governed(
    coreApi().DELETE('/organisations/{organisation_id}/workspace/categories/{category_id}', {
      params: {
        path: { ...org(organisationId), category_id: categoryId },
        ...(etag === undefined ? {} : { header: { 'If-Match': etag } }),
      },
    })
  )
}
export async function createWorkspaceChannel(
  organisationId: string,
  draft: Omit<Schemas['ChannelCreateRequest'], 'topic' | 'confidential'> &
    Partial<Pick<Schemas['ChannelCreateRequest'], 'topic' | 'confidential'>>,
  key: string = crypto.randomUUID()
) {
  return tagged(
    await governed(
      coreApi().POST('/organisations/{organisation_id}/workspace/channels', {
        params: { path: org(organisationId), header: { 'Idempotency-Key': key } },
        body: { topic: '', confidential: false, ...draft },
      })
    )
  )
}
export async function patchWorkspaceChannel(
  organisationId: string,
  channelId: string,
  body: Schemas['ChannelPatchRequest'],
  etag: string
) {
  return tagged(
    await governed(
      coreApi().PATCH('/organisations/{organisation_id}/workspace/channels/{channel_id}', {
        headers: mergePatch,
        params: { path: channel(organisationId, channelId), header: { 'If-Match': etag } },
        body,
      })
    )
  )
}
export async function archiveWorkspaceChannel(
  organisationId: string,
  channelId: string,
  key: string = crypto.randomUUID()
) {
  return tagged(
    await governed(
      coreApi().POST(
        '/organisations/{organisation_id}/workspace/channels/{channel_id}/actions/archive',
        { params: { path: channel(organisationId, channelId), header: { 'Idempotency-Key': key } } }
      )
    )
  )
}
export async function unarchiveWorkspaceChannel(
  organisationId: string,
  channelId: string,
  key: string = crypto.randomUUID()
) {
  return tagged(
    await governed(
      coreApi().POST(
        '/organisations/{organisation_id}/workspace/channels/{channel_id}/actions/unarchive',
        { params: { path: channel(organisationId, channelId), header: { 'Idempotency-Key': key } } }
      )
    )
  )
}
export async function getChannelAccess(
  organisationId: string,
  channelId: string
): Promise<ChannelAccess> {
  const result = await governed(
    coreApi().GET('/organisations/{organisation_id}/workspace/channels/{channel_id}/access', {
      params: { path: channel(organisationId, channelId) },
    })
  )
  if (
    !result.data ||
    !Array.isArray(result.data.allow_members) ||
    !Array.isArray(result.data.deny_members)
  )
    throw new Error('channel access unavailable')
  return { ...result.data, etag: result.etag ?? '' }
}
export async function patchChannelAccess(
  organisationId: string,
  channelId: string,
  patch: AccessPatch,
  etag: string
): Promise<ChannelAccess> {
  // Core replaces the complete flat access document. Fill omitted policy fields from a read;
  // keep the caller's tag so a concurrent change is refused rather than silently overwritten.
  const policy = patch.policy
  const complete =
    policy?.visibility !== undefined &&
    policy.allow_members !== undefined &&
    policy.deny_members !== undefined &&
    policy.read_only !== undefined &&
    policy.listen_only !== undefined
  const current = complete ? undefined : await getChannelAccess(organisationId, channelId)
  const body: Schemas['ChannelAccessPatchRequest'] = {
    mode: patch.mode,
    visibility: policy?.visibility ?? current!.visibility,
    allow_members: policy?.allow_members ?? current!.allow_members,
    deny_members: policy?.deny_members ?? current!.deny_members,
    read_only: policy?.read_only ?? current!.read_only,
    listen_only: policy?.listen_only ?? current!.listen_only,
  }
  if (body.visibility === 'organisation') body.allow_members = []
  const result = await governed(
    coreApi().PATCH('/organisations/{organisation_id}/workspace/channels/{channel_id}/access', {
      headers: mergePatch,
      params: { path: channel(organisationId, channelId), header: { 'If-Match': etag } },
      body,
    })
  )
  if (!result.data) throw new Error('channel access unavailable')
  return { ...result.data, etag: result.etag ?? '' }
}

/** A rejected request has a final idempotency outcome; its next intention needs a new key. */
export const isFinalStructureFailure = (error: unknown): boolean =>
  error instanceof ApiProblem && error.status >= 400 && error.status < 500

export async function deleteWorkspaceChannel(
  organisationId: string,
  channelId: string,
  etag?: string
): Promise<void> {
  await governed(
    coreApi().DELETE('/organisations/{organisation_id}/workspace/channels/{channel_id}', {
      params: {
        path: channel(organisationId, channelId),
        ...(etag === undefined ? {} : { header: { 'If-Match': etag } }),
      },
    })
  )
}

import { render, waitFor } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'
import LiveWorkspaceRoles from './LiveWorkspaceRoles'
import * as iam from './admin/useIam'
import * as members from './admin/membersApi'
import { ORG, role } from './admin/test-support'
import type { WorkspaceRoleProjection } from './roleProjection'

const custom = role({ id: 'builders', name: 'Builders', is_mentionable: true })
afterEach(() => vi.restoreAllMocks())

it('matches only active unambiguous directory names to assigned roles across pages', async () => {
  vi.spyOn(iam, 'useWorkspaceRoles').mockReturnValue({
    data: {
      roles: [custom],
      assignments: [
        { membership_id: 'm1', role_ids: ['builders'] },
        { membership_id: 'm2', role_ids: ['builders'] },
      ],
    },
  } as ReturnType<typeof iam.useWorkspaceRoles>)
  vi.spyOn(members, 'useDirectory').mockReturnValue({
    data: {
      pages: [
        {
          data: [
            { id: 'm1', display_name: 'Alice', state: 'active' },
            { id: 'm2', display_name: 'Duplicate', state: 'active' },
          ],
        },
        {
          data: [
            { id: 'm3', display_name: 'Duplicate', state: 'active' },
            { id: 'm4', display_name: 'Invited', state: 'invited' },
          ],
        },
      ],
    },
    hasNextPage: false,
    isFetchingNextPage: false,
    fetchNextPage: vi.fn(),
  } as unknown as ReturnType<typeof members.useDirectory>)
  const changed = vi.fn<(value: WorkspaceRoleProjection) => void>()
  render(<LiveWorkspaceRoles organisationId={ORG} onChange={changed} />)
  await waitFor(() => expect(changed).toHaveBeenCalled())
  const projection = changed.mock.lastCall![0]
  expect(projection.rolesByDisplayName?.get('Alice')).toEqual([custom])
  expect(projection.rolesByDisplayName?.has('Duplicate')).toBe(false)
  expect(projection.rolesByDisplayName?.has('Invited')).toBe(false)
  expect(iam.useWorkspaceRoles).toHaveBeenCalledWith(ORG, true)
})

it('loads the remaining directory pages and tolerates unavailable role data', async () => {
  vi.spyOn(iam, 'useWorkspaceRoles').mockReturnValue({ data: undefined } as ReturnType<
    typeof iam.useWorkspaceRoles
  >)
  const next = vi.fn()
  vi.spyOn(members, 'useDirectory').mockReturnValue({
    data: undefined,
    hasNextPage: true,
    isFetchingNextPage: false,
    isFetchNextPageError: false,
    fetchNextPage: next,
  } as unknown as ReturnType<typeof members.useDirectory>)
  const changed = vi.fn()
  render(<LiveWorkspaceRoles organisationId={ORG} onChange={changed} />)
  expect(next).toHaveBeenCalledTimes(1)
  expect(changed).toHaveBeenCalledWith({ roles: [], rolesByDisplayName: new Map() })
})

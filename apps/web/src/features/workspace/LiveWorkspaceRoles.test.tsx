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

it('indexes members with person_id by immutable person_id instead of mutable display_name', async () => {
  vi.spyOn(iam, 'useWorkspaceRoles').mockReturnValue({
    data: {
      roles: [custom],
      assignments: [{ membership_id: 'member-person', role_ids: ['builders'] }],
    },
  } as ReturnType<typeof iam.useWorkspaceRoles>)
  vi.spyOn(members, 'useDirectory').mockReturnValue({
    data: {
      pages: [
        {
          data: [
            {
              id: 'member-person',
              person_id: 'CE239589-A4BD-41DB-9CFB-D06E66A77FF3',
              display_name: 'Alice Martin',
              state: 'active',
            },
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
  expect(projection.rolesByPersonId?.get('ce239589-a4bd-41db-9cfb-d06e66a77ff3')).toEqual([custom])
  expect(projection.rolesByDisplayName?.has('Alice Martin')).toBe(false)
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
  expect(changed).toHaveBeenCalledWith({
    roles: [],
    rolesByPersonId: new Map(),
    rolesByDisplayName: new Map(),
  })
})

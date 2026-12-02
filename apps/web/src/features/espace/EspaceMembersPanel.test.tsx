import { render, screen, within } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import '../../i18n'
import { profileMessages } from '../profile/profileMessages'
import type { MemberProfile } from '../profile/UserProfilePopover'
import { role } from '../workspace/admin/test-support'
import { EspaceMembersPanel, type EspaceMembersPanelProps } from './EspaceMembersPanel'

const profiles: MemberProfile[] = [
  { userId: '@one:example.test', name: 'One', role: 'member', presence: 'online' },
  { userId: '@two:example.test', name: 'Two', role: 'admin', presence: 'online' },
  { userId: '@three:example.test', name: 'Three', role: 'member', presence: 'offline' },
]
const props: EspaceMembersPanelProps = {
  id: 'members',
  narrow: false,
  width: 280,
  simulation: false,
  demoRosterLabel: '',
  demoPresenceLabel: '',
  profileCopy: profileMessages('fr'),
  roster: profiles.map(({ userId, name }) => ({ userId, name })),
  memberProfile: (member) => profiles.find((profile) => profile.userId === member.userId)!,
  viewerId: '@viewer:example.test',
  canWrite: true,
  navigationUnsettled: false,
  onMention: vi.fn(),
  onClose: vi.fn(),
}

describe('live workspace member ranks', () => {
  it('hoists online members once under their highest custom rank and renders colored tags', () => {
    const high = role({ id: 'high', name: 'Leadership', position: 20, is_hoisted: true })
    const low = role({ id: 'low', name: 'Builders', position: 10, is_hoisted: true })
    const tag = role({ id: 'tag', name: 'Safety', kind: 'tag' })
    const { container } = render(
      <EspaceMembersPanel
        {...props}
        workspaceRoles={{
          roles: [low, high, tag],
          rolesByDisplayName: new Map([
            ['One', [low, high, tag]],
            ['Two', [low]],
            ['Three', [high]],
          ]),
        }}
      />
    )
    const groups = screen.getAllByRole('heading', { level: 3 }).map((node) => node.textContent)
    expect(groups[0]).toBe('Leadership · 1')
    expect(groups[1]).toBe('Builders · 1')
    expect(screen.getAllByRole('button', { name: /One/ })).toHaveLength(1)
    expect(
      within(screen.getByRole('region', { name: 'Leadership' })).getByText('Safety')
    ).toBeInTheDocument()
    expect(
      within(screen.getByRole('region', { name: props.profileCopy.offlineGroup })).getByText(
        'Three'
      )
    ).toBeInTheDocument()
    expect(container.querySelector('[title="Safety"] span')).toHaveStyle({
      backgroundColor: tag.color,
    })
  })
  it('retains the original power groups when projection is omitted and never hoists default roles', () => {
    const { rerender } = render(<EspaceMembersPanel {...props} />)
    const original = screen.getAllByRole('heading', { level: 3 }).map((node) => node.textContent)
    const builtIn = role({ id: 'default', name: 'Everyone', is_default: true, is_hoisted: true })
    rerender(
      <EspaceMembersPanel
        {...props}
        workspaceRoles={{ roles: [builtIn], rolesByDisplayName: new Map([['One', [builtIn]]]) }}
      />
    )
    expect(screen.getAllByRole('heading', { level: 3 }).map((node) => node.textContent)).toEqual(
      original
    )
    expect(screen.queryByRole('region', { name: 'Everyone' })).not.toBeInTheDocument()
  })

  it('prevents federated guests and renamed Synapse UUID accounts from borrowing display-name role badges', () => {
    const aliceUuid = 'ce239589-a4bd-41db-9cfb-d06e66a77ff3'
    const spooferUuid = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb'
    const securityRole = role({ id: 'sec', name: 'Security', position: 30, is_hoisted: true })
    const tag = role({ id: 'tag-ops', name: 'Ops', kind: 'tag' })
    const spoofRoster: MemberProfile[] = [
      {
        userId: `@${aliceUuid}:example.test`,
        name: 'Alice Martin',
        role: 'member',
        presence: 'online',
      },
      {
        userId: `@${spooferUuid}:example.test`,
        name: 'Alice Martin',
        role: 'member',
        presence: 'online',
      },
      {
        userId: '@alice:federated.other',
        name: 'Alice Martin',
        role: 'partner',
        presence: 'online',
      },
    ]
    render(
      <EspaceMembersPanel
        {...props}
        roster={spoofRoster.map(({ userId, name }) => ({ userId, name }))}
        memberProfile={(member) => spoofRoster.find((entry) => entry.userId === member.userId)!}
        workspaceRoles={{
          roles: [securityRole, tag],
          rolesByPersonId: new Map([[aliceUuid, [securityRole, tag]]]),
          rolesByDisplayName: new Map([['Alice Martin', [securityRole, tag]]]),
        }}
      />
    )
    const hoistedRegion = screen.getByRole('region', { name: 'Security' })
    expect(within(hoistedRegion).getAllByRole('button', { name: /Alice Martin/ })).toHaveLength(1)
    expect(screen.getAllByText('Ops')).toHaveLength(1)
  })
})

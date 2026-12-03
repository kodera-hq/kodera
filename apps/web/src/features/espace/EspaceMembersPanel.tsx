import type { WorkspaceRoleProjection } from '../workspace/roleProjection'
import type { KeyboardEvent, MouseEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { Button } from '../../ui/Button/Button'
import { cssProperty } from '../../ui/cssom'
import { CloseIcon } from '../../ui/icons/Close'
import type { profileMessages } from '../profile/profileMessages'
import { UserProfilePopover, type MemberProfile } from '../profile/UserProfilePopover'
import type { MemberView } from './matrix/store'
import { MemberAvatar } from './MemberAvatar'
import { isOpaqueLocalpart } from './memberName'

export interface EspaceSidebarResizerProps {
  testId: string
  ariaLabel: string
  value: number
  min: number
  max: number
  defaultWidth: number
  direction: 'left' | 'right'
  className: string
  onMouseDown: (event: MouseEvent<HTMLDivElement>) => void
  onChangeWidth: (next: (current: number) => number) => void
}

export function EspaceSidebarResizer({
  testId,
  ariaLabel,
  value,
  min,
  max,
  defaultWidth,
  direction,
  className,
  onMouseDown,
  onChangeWidth,
}: EspaceSidebarResizerProps) {
  function handleKeyDown(event: KeyboardEvent<HTMLDivElement>) {
    if (event.key === 'ArrowLeft') {
      event.preventDefault()
      onChangeWidth((w) => (direction === 'left' ? Math.max(min, w - 16) : Math.min(max, w + 16)))
    } else if (event.key === 'ArrowRight') {
      event.preventDefault()
      onChangeWidth((w) => (direction === 'left' ? Math.min(max, w + 16) : Math.max(min, w - 16)))
    } else if (event.key === 'Home') {
      // WAI-ARIA window splitter: Home and End move to the value's bounds.
      event.preventDefault()
      onChangeWidth(() => min)
    } else if (event.key === 'End') {
      event.preventDefault()
      onChangeWidth(() => max)
    }
  }
  return (
    // eslint-disable-next-line jsx-a11y/no-noninteractive-element-interactions
    <div
      data-testid={testId}
      role="separator"
      aria-orientation="vertical"
      aria-label={ariaLabel}
      aria-valuenow={value}
      aria-valuemin={min}
      aria-valuemax={max}
      // A focusable splitter (role="separator" with a value) is interactive in WAI-ARIA.
      // eslint-disable-next-line jsx-a11y/no-noninteractive-tabindex
      tabIndex={0}
      onMouseDown={onMouseDown}
      onDoubleClick={() => onChangeWidth(() => defaultWidth)}
      onKeyDown={handleKeyDown}
      className={className}
    />
  )
}

export interface EspaceMembersPanelProps {
  id: string
  narrow: boolean
  width: number
  simulation: boolean
  demoRosterLabel: string
  demoPresenceLabel: string
  profileCopy: ReturnType<typeof profileMessages>
  workspaceRoles?: WorkspaceRoleProjection | undefined
  roster: readonly MemberView[]
  memberProfile: (member: MemberView) => MemberProfile
  viewerId: string
  canWrite: boolean
  navigationUnsettled: boolean
  onMention: (member: MemberProfile) => void
  onClose: () => void
}

export function EspaceMembersPanel({
  id,
  narrow,
  width,
  simulation,
  demoRosterLabel,
  demoPresenceLabel,
  profileCopy,
  roster,
  workspaceRoles,
  memberProfile,
  viewerId,
  canWrite,
  navigationUnsettled,
  onMention,
  onClose,
}: EspaceMembersPanelProps) {
  const { t } = useTranslation()
  const viewerColon = viewerId.indexOf(':')
  const viewerServer = viewerColon === -1 ? '' : viewerId.slice(viewerColon + 1).toLowerCase()
  const assignedRoles = (member: MemberProfile) => {
    if (member.role === 'partner') return []
    const colon = member.userId.indexOf(':')
    const memberServer = colon === -1 ? '' : member.userId.slice(colon + 1).toLowerCase()
    if (!simulation && viewerServer !== '' && memberServer !== '' && memberServer !== viewerServer)
      return []
    const localpart = member.userId.startsWith('@')
      ? (member.userId.slice(1).split(':')[0]?.toLowerCase() ?? '')
      : ''
    const byPerson = localpart ? workspaceRoles?.rolesByPersonId?.get(localpart) : undefined
    if (byPerson !== undefined) return byPerson
    if (isOpaqueLocalpart(localpart)) return []
    return workspaceRoles?.rolesByDisplayName?.get(member.name) ?? []
  }
  const rankedRoles = (workspaceRoles?.roles ?? [])
    .filter((role) => role.is_hoisted && !role.is_default)
    .slice()
    .sort((a, b) => b.position - a.position || a.name.localeCompare(b.name))
  const profiles = roster.map(memberProfile)
  const hoisted = new Set<string>()
  const groups = rankedRoles.flatMap((role) => {
    const members = profiles.filter(
      (member) =>
        member.presence !== 'offline' &&
        !hoisted.has(member.userId) &&
        assignedRoles(member).some((assigned) => assigned.id === role.id)
    )
    members.forEach((member) => hoisted.add(member.userId))
    return members.length ? [{ key: role.id, label: role.name, members }] : []
  })
  for (const group of ['maintainer', 'core', 'admin', 'partner', 'member', 'offline'] as const) {
    const members = profiles.filter(
      (member) =>
        !hoisted.has(member.userId) &&
        (group === 'offline'
          ? member.presence === 'offline'
          : member.presence !== 'offline' && member.role === group)
    )
    const label =
      group === 'offline'
        ? profileCopy.offlineGroup
        : group === 'admin'
          ? t('console.workspace.members.admins')
          : profileCopy[group]
    if (members.length) groups.push({ key: group, label, members })
  }
  return (
    // eslint-disable-next-line jsx-a11y/no-noninteractive-element-interactions
    <aside
      id={id}
      onKeyDown={(event) => {
        if (event.key === 'Escape' && !event.defaultPrevented) {
          event.preventDefault()
          onClose()
        }
      }}
      aria-label={t('console.workspace.members.title')}
      ref={cssProperty('width', narrow ? undefined : `${width}px`)}
      className="material-panel row-span-3 row-start-1 flex w-shell-sidebar-width shrink-0 flex-col gap-3 overflow-y-auto border-l border-c-border-soft p-4 narrow:w-full"
    >
      <div className="flex items-center justify-between gap-2">
        <h2 className="text-sm font-semibold text-c-ink">{t('console.workspace.members.title')}</h2>
        <Button
          variant="tertiary"
          size="sm"
          icon={<CloseIcon />}
          iconOnly
          aria-label={t('console.common.action-close')}
          onClick={onClose}
        />
      </div>
      <div
        data-testid="espace-members-presence-summary"
        className="flex flex-wrap items-center justify-between gap-2 rounded-md border border-c-border-soft bg-c-surface px-3 py-2 text-xs font-medium text-c-ink-2"
      >
        <span className="text-c-ok-ink">
          {simulation
            ? demoRosterLabel
            : t('console.workspace.members.online-count', {
                count: roster.filter((member) => memberProfile(member).presence !== 'offline')
                  .length,
              })}
        </span>
        <span className="text-c-ink-3">
          {simulation ? demoPresenceLabel : profileCopy.offline} (
          {roster.filter((member) => memberProfile(member).presence === 'offline').length})
        </span>
      </div>
      {groups.map(({ key, label, members }) => {
        return (
          <section key={key} aria-label={label} className="flex flex-col gap-2">
            <h3 className="text-xs font-semibold text-c-ink-3">
              {label} · {members.length}
            </h3>
            <ul className="flex flex-col gap-1">
              {members.map((member) => (
                <li key={member.userId}>
                  <UserProfilePopover
                    member={member}
                    onMention={
                      !canWrite || navigationUnsettled || member.userId === viewerId
                        ? undefined
                        : onMention
                    }
                    trigger={
                      <button
                        type="button"
                        className="flex w-full min-w-0 items-center gap-3 rounded-lg p-2 text-left hover:bg-c-muted focus-visible:ring focus-visible:outline-hidden"
                      >
                        <MemberAvatar
                          mxc={member.avatarMxc}
                          name={member.name}
                          identity={member.userId}
                          size="lg"
                          presenceGround="sunken"
                          onlineLabel={
                            member.presence === 'offline'
                              ? undefined
                              : member.presence === 'online'
                                ? simulation
                                  ? demoPresenceLabel
                                  : t('console.workspace.presence.online')
                                : profileCopy[member.presence]
                          }
                        />
                        <span className="flex min-w-0 flex-1 flex-col gap-1">
                          <span className="truncate text-sm font-medium text-c-ink-2">
                            {member.name}
                            {assignedRoles(member)
                              .filter((role) => !role.is_default)
                              .map((role) => (
                                <span
                                  key={role.id}
                                  className="ml-1 inline-flex items-center gap-1 text-xs"
                                  title={role.name}
                                >
                                  <span
                                    aria-hidden="true"
                                    ref={cssProperty(
                                      'background-color',
                                      /^#[0-9a-fA-F]{6}$/u.test(role.color) ? role.color : undefined
                                    )}
                                    className="inline-block h-2 w-2 rounded-full bg-c-ink-3"
                                  />
                                  {role.kind === 'tag' ? (
                                    <span className="rounded-full border border-c-border px-1 text-c-ink-2">
                                      {role.name}
                                    </span>
                                  ) : (
                                    <span className="sr-only">{role.name}</span>
                                  )}
                                </span>
                              ))}
                          </span>
                          <span className="truncate text-xs text-c-ink-3">
                            {member.status || profileCopy[member.presence]}
                          </span>
                        </span>
                      </button>
                    }
                  />
                </li>
              ))}
            </ul>
          </section>
        )
      })}
    </aside>
  )
}

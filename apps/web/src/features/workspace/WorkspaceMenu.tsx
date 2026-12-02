import * as Menu from '@radix-ui/react-dropdown-menu'
import { useContext, type ReactNode } from 'react'
import { WorkspaceDiscoveryContext } from '../../app/workspaceDiscovery'
import { useTranslation } from 'react-i18next'
import { communityWorkspaceCreationHref, onCommunityHost } from '../../app/communityHost'
import { useOrganisationSwitch } from '../../app/organisationSwitch'
import { workspaceMenuCopy } from '../../i18n/catalogues/workspaceMenuMessages'
import { initialsOf } from '../../ui/Avatar/Avatar'

export type WorkspaceCommand =
  'configure' | 'settings' | 'admin' | 'extensions' | 'studio' | 'hosting' | 'developer'
export const WORKSPACE_COMMAND_EVENT = 'kodera:workspace-command'
export function openWorkspaceCommand(command: WorkspaceCommand) {
  window.dispatchEvent(new CustomEvent(WORKSPACE_COMMAND_EVENT, { detail: command }))
}
const ITEM =
  'flex min-h-10 cursor-pointer items-center gap-2 rounded-sm px-3 py-2 text-sm text-c-ink outline-hidden data-[highlighted]:bg-c-accent-soft data-[highlighted]:text-c-accent-ink data-[highlighted]:ring-1 data-[highlighted]:ring-inset'

/** Both workspace entry points share the same keyboard-accessible action menu. */
export function WorkspaceMenu({
  name,
  slug,
  trigger,
}: {
  name: string
  slug: string
  trigger: ReactNode
}) {
  const { t, i18n } = useTranslation()
  const copy = workspaceMenuCopy(i18n.resolvedLanguage)
  const organisationSwitch = useOrganisationSwitch()
  const requestDiscovery = useContext(WorkspaceDiscoveryContext)
  const createHref = slug === 'community' ? communityWorkspaceCreationHref() : undefined
  const memberships = organisationSwitch?.memberships ?? [{ name, slug, current: true }]
  return (
    <Menu.Root
      onOpenChange={(open) => {
        if (open) requestDiscovery?.()
      }}
    >
      <Menu.Trigger asChild>{trigger}</Menu.Trigger>
      <Menu.Portal>
        <Menu.Content
          aria-label={t('console.workspace.sidebar.action-switch-organisation', { name })}
          align="start"
          sideOffset={4}
          className="surface-pop z-50 max-h-screen min-w-shell-sidebar-width overflow-y-auto rounded-lg border border-c-border bg-c-elevated p-1 shadow-pop shadow-c-shadow-2"
        >
          <Menu.Label className="px-3 py-2 text-xs font-semibold text-c-ink-3">
            {copy.workspaces}
          </Menu.Label>
          <Menu.RadioGroup
            value={slug}
            onValueChange={(next) => {
              if (next !== slug) organisationSwitch?.onSwitch(next)
            }}
          >
            {memberships.map((entry) => (
              <Menu.RadioItem key={entry.slug} value={entry.slug} className={ITEM}>
                <span
                  aria-hidden="true"
                  className="logo-tile-black flex h-8 w-8 shrink-0 items-center justify-center rounded-md text-xs font-bold"
                >
                  {initialsOf(entry.name)}
                </span>
                <span className="min-w-0 flex-1">
                  <span className="block truncate font-medium">{entry.name}</span>
                  <span className="block truncate text-xs text-c-ink-3">
                    {entry.slug === 'community' ? copy.communitySupport : entry.slug}
                    {entry.hostingMode ? ` · ${copy[entry.hostingMode]}` : ''}
                  </span>
                </span>
                <Menu.ItemIndicator aria-hidden="true" className="w-4 shrink-0 text-c-accent-ink">
                  ✓
                </Menu.ItemIndicator>
              </Menu.RadioItem>
            ))}
          </Menu.RadioGroup>
          <Menu.Separator className="my-1 h-px bg-c-border-soft" />
          {createHref && (
            <Menu.Item asChild className={ITEM}>
              <a href={createHref} referrerPolicy="no-referrer">
                {copy.createPersonal}
              </a>
            </Menu.Item>
          )}
          {/* Local workspace configuration on the public Community host is staff-only. */}
          {onCommunityHost() && organisationSwitch?.staff !== true ? null : (
            <Menu.Item className={ITEM} onSelect={() => openWorkspaceCommand('configure')}>
              {copy.create}
            </Menu.Item>
          )}
          {/* A member with no administration access (no owner/admin role, no delegated
              capability) gets no administration entry point at all. `undefined` — no shell, as
              in a component test — keeps the item, the consumers' default. */}
          {organisationSwitch?.canAdminister === false ? null : (
            <Menu.Item className={ITEM} onSelect={() => openWorkspaceCommand('admin')}>
              {copy.admin}
            </Menu.Item>
          )}
          <Menu.Item className={ITEM} onSelect={() => openWorkspaceCommand('settings')}>
            {copy.settings}
          </Menu.Item>
        </Menu.Content>
      </Menu.Portal>
    </Menu.Root>
  )
}

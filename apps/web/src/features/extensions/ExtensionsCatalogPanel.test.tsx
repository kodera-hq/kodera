import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { describe, expect, it, vi } from 'vitest'
import i18n from '../../i18n'
import { ExtensionsCatalogPanel } from './ExtensionsCatalogPanel'
import {
  EXTENSION_CATEGORY_FILTERS,
  EXTENSION_SCHEMA_VERSION,
  OFFICIAL_EXTENSIONS,
  OFFICIAL_EXTENSIONS_CATALOG,
  isAllowedExtensionWebhookUrl,
} from './catalog'

const repoRoot = resolve(import.meta.dirname, '../../../../..')

describe('ExtensionsCatalogPanel & catalog', () => {
  it('defines all twenty-four slash-command kodera.extension.v1 reference connectors in parity with extensions/catalog.json', () => {
    expect(EXTENSION_SCHEMA_VERSION).toBe('kodera.extension.v1')
    expect(OFFICIAL_EXTENSIONS).toBe(OFFICIAL_EXTENSIONS_CATALOG)
    expect(OFFICIAL_EXTENSIONS_CATALOG).toHaveLength(24)

    expect(
      OFFICIAL_EXTENSIONS_CATALOG.map((ext) => ({
        id: ext.id,
        slashCommand: ext.slashCommand,
        category: ext.category,
      }))
    ).toEqual([
      {
        id: 'io.kodera.ext.frameio-review-bridge',
        slashCommand: '/frameio-review',
        category: 'studio',
      },
      {
        id: 'io.kodera.ext.frameio',
        slashCommand: '/dailies',
        category: 'studio',
      },
      {
        id: 'io.kodera.ext.renderfarm',
        slashCommand: '/render',
        category: 'studio',
      },
      { id: 'io.kodera.ext.hello-webhook', slashCommand: '/hello', category: 'devops' },
      { id: 'io.kodera.ext.github', slashCommand: '/gh', category: 'devops' },
      { id: 'io.kodera.ext.gitlab', slashCommand: '/gitlab', category: 'devops' },
      { id: 'io.kodera.ext.linear', slashCommand: '/linear', category: 'devops' },
      { id: 'io.kodera.ext.sentry', slashCommand: '/sentry', category: 'devops' },
      { id: 'io.kodera.ext.alertmanager', slashCommand: '/alerts', category: 'devops' },
      { id: 'io.kodera.ext.rss-advisories', slashCommand: '/advisories', category: 'devops' },
      {
        id: 'io.kodera.ext.release-assistant',
        slashCommand: '/release-draft',
        category: 'devops',
      },
      {
        id: 'io.kodera.ext.github-release-notifier',
        slashCommand: '/release-notes',
        category: 'devops',
      },
      {
        id: 'io.kodera.ext.uptime-incident-bridge',
        slashCommand: '/incident',
        category: 'devops',
      },
      {
        id: 'io.kodera.ext.docs-collab-announcer',
        slashCommand: '/doc-pad',
        category: 'productivity',
      },
      {
        id: 'io.kodera.ext.openproject',
        slashCommand: '/work',
        category: 'productivity',
      },
      {
        id: 'io.kodera.ext.calcom',
        slashCommand: '/schedule',
        category: 'productivity',
      },
      {
        id: 'io.kodera.ext.github-repo-tracker',
        slashCommand: '/github-track',
        category: 'devops',
      },
      {
        id: 'io.kodera.ext.qonto-treasury-feed',
        slashCommand: '/qonto-feed',
        category: 'finance',
      },
      {
        id: 'io.kodera.ext.billing-webhooks',
        slashCommand: '/billing-ops',
        category: 'finance',
      },
      {
        id: 'io.kodera.ext.notion-workspace-bridge',
        slashCommand: '/notion-page',
        category: 'productivity',
      },
      {
        id: 'io.kodera.ext.gdrive-document-share',
        slashCommand: '/gdrive-share',
        category: 'productivity',
      },
      {
        id: 'io.kodera.ext.microsoft-teams-bridge',
        slashCommand: '/teams-bridge',
        category: 'productivity',
      },
      {
        id: 'io.kodera.ext.ipfs-public-drive',
        slashCommand: '/ipfs-cid',
        category: 'productivity',
      },
      {
        id: 'io.kodera.ext.social-pulse-bridge',
        slashCommand: '/social-post',
        category: 'social',
      },
    ])

    const rawCatalog = JSON.parse(
      readFileSync(resolve(repoRoot, 'extensions/catalog.json'), 'utf8')
    ) as {
      extensions: readonly {
        id: string
        slug: string
        version: string
        scopes: readonly string[]
        commands: readonly { slashCommand: string }[]
      }[]
    }
    const slashCommandManifests = rawCatalog.extensions.filter((entry) => entry.commands.length > 0)
    expect(slashCommandManifests).toHaveLength(24)

    const byId = new Map(slashCommandManifests.map((entry) => [entry.id, entry]))
    for (const ext of OFFICIAL_EXTENSIONS_CATALOG) {
      const manifest = byId.get(ext.id)
      expect(manifest, `manifest for ${ext.id}`).toBeDefined()
      expect(ext.slug).toBe(manifest?.slug)
      expect(ext.version).toBe(manifest?.version)
      expect(ext.schemaVersion).toBe('kodera.extension.v1')
      expect(ext.verifiedManifest).toBe(true)
      expect(ext.nameEn.length).toBeGreaterThan(0)
      expect(ext.descriptionEn.length).toBeGreaterThan(0)
      expect(ext.scopes).toContain('messages:write')
      expect(ext.scopes).toContain('commands:register')
      expect(ext.scopes).toContain('webhooks:incoming')
    }
  })

  it('enforces pure HTTPS and anti-SSRF rules in isAllowedExtensionWebhookUrl', () => {
    expect(isAllowedExtensionWebhookUrl('https://hooks.exemple-organisation.fr/kodera/hello')).toBe(
      true
    )
    expect(isAllowedExtensionWebhookUrl('https://93.184.216.34/webhook')).toBe(true)

    const forbiddenUrls = [
      'http://hooks.exemple-organisation.fr/kodera/hello',
      'https://user:secret@hooks.exemple-organisation.fr/kodera/hello',
      'https://localhost/webhook',
      'https://bot.localhost/webhook',
      'https://bot.local/webhook',
      'https://bot.internal/webhook',
      'https://127.0.0.1/webhook',
      'https://10.0.0.42/webhook',
      'https://172.16.10.5/webhook',
      'https://192.168.1.20/webhook',
      'https://169.254.169.254/latest/meta-data/',
      'https://100.64.0.10/webhook',
      'https://[::1]/webhook',
      'https://[fe80::1]/webhook',
      'https://[fd12:3456:789a::1]/webhook',
      'https://[::ffff:127.0.0.1]/webhook',
      'https://[::ffff:169.254.169.254]/webhook',
      'https://redis/webhook',
    ]

    for (const badUrl of forbiddenUrls) {
      expect(isAllowedExtensionWebhookUrl(badUrl)).toBe(false)
    }
  })

  it('renders all 22 reference implementations, verified schema badges, category filters, and SSRF validation', async () => {
    const user = userEvent.setup()
    const onWebhookValidated = vi.fn()

    render(<ExtensionsCatalogPanel onWebhookValidated={onWebhookValidated} />)

    expect(
      screen.getByRole('heading', { name: "Catalogue d'extensions Kodera v1" })
    ).toBeInTheDocument()
    expect(screen.getByText('24 implémentations de référence')).toBeInTheDocument()
    expect(
      screen.getByText('Exemples de départ à adapter : aucun compte externe n’est connecté.')
    ).toBeInTheDocument()
    expect(
      screen.getByRole('list', { name: 'Implémentations de référence Kodera' })
    ).toBeInTheDocument()
    expect(document.body).not.toHaveTextContent(/officiel/i)

    /** The connectors the list offers now, by name: what a filter or a search leaves. */
    const cardNames = () =>
      screen
        .getAllByRole('button', { name: /— Connecter$/ })
        .map((node) => node.getAttribute('aria-label')!.replace(' — Connecter', ''))
    const namesOf = (slugs: readonly string[]) =>
      slugs.map((slug) => OFFICIAL_EXTENSIONS_CATALOG.find((ext) => ext.slug === slug)!.name)

    // Verify all 6 category filter pills are rendered
    const filterGroup = screen.getByRole('group', { name: "Filtrer par catégorie d'extension" })
    expect(EXTENSION_CATEGORY_FILTERS).toHaveLength(6)
    for (const filter of EXTENSION_CATEGORY_FILTERS) {
      expect(within(filterGroup).getByRole('button', { name: filter.label })).toBeInTheDocument()
    }

    // Every connector is offered by name, with what it does: the manifest id is a technical
    // detail, drawn under « Détails techniques & sécurité » once a connector is chosen.
    for (const ext of OFFICIAL_EXTENSIONS_CATALOG) {
      expect(screen.getByRole('button', { name: `${ext.name} — Connecter` })).toBeInTheDocument()
      expect(screen.queryByTestId(`extension-verified-${ext.slug}`)).toBeNull()
    }
    // Nothing is chosen on arrival, so no setup panel is open.
    expect(screen.getByText('Choisissez un connecteur pour voir sa configuration.')).toBeVisible()
    for (const ext of OFFICIAL_EXTENSIONS_CATALOG) {
      expect(screen.queryByText(new RegExp(`${ext.id}(?:$|\\s)`))).toBeNull()
    }
    const chosen = OFFICIAL_EXTENSIONS_CATALOG[0]!
    await user.click(screen.getByRole('button', { name: `${chosen.name} — Connecter` }))
    expect(screen.getByTestId(`extension-verified-${chosen.slug}`)).not.toBeVisible()
    expect(screen.getByLabelText(/URL de destination du webhook/i)).not.toBeVisible()
    await user.click(screen.getByText('Détails techniques & sécurité', { exact: true }))
    expect(screen.getByTestId(`extension-verified-${chosen.slug}`)).toBeVisible()
    expect(screen.getByLabelText(/URL de destination du webhook/i)).toBeVisible()
    expect(screen.getAllByText(new RegExp(`${chosen.id}(?:$|\\s)`)).length).toBeGreaterThanOrEqual(
      1
    )

    // Filter by Studio & Production
    await user.click(within(filterGroup).getByRole('button', { name: 'Studio & Production' }))
    expect(
      within(filterGroup).getByRole('button', { name: 'Studio & Production' })
    ).toHaveAttribute('aria-pressed', 'true')
    expect(cardNames()).toEqual(expect.arrayContaining(namesOf(['frameio', 'renderfarm'])))
    expect(cardNames()).not.toEqual(expect.arrayContaining(namesOf(['hello-webhook'])))

    // Filter by Finance (Qonto)
    await user.click(within(filterGroup).getByRole('button', { name: 'Finance (Qonto)' }))
    expect(within(filterGroup).getByRole('button', { name: 'Finance (Qonto)' })).toHaveAttribute(
      'aria-pressed',
      'true'
    )
    expect(cardNames()).toEqual(
      expect.arrayContaining(namesOf(['qonto-treasury-feed', 'billing-webhooks']))
    )
    expect(cardNames()).not.toEqual(expect.arrayContaining(namesOf(['hello-webhook'])))

    // Filter by Productivité (Docs / Notion / GDrive)
    await user.click(
      within(filterGroup).getByRole('button', { name: 'Productivité (Docs / Notion / GDrive)' })
    )
    expect(cardNames()).toEqual(
      expect.arrayContaining(
        namesOf([
          'docs-collab-announcer',
          'openproject',
          'calcom',
          'notion-workspace-bridge',
          'gdrive-document-share',
        ])
      )
    )

    // Filter by Réseaux Sociaux (X / Mastodon / Insta)
    await user.click(
      within(filterGroup).getByRole('button', { name: 'Réseaux Sociaux (X / Mastodon / Insta)' })
    )
    expect(cardNames()).toEqual(expect.arrayContaining(namesOf(['social-pulse-bridge'])))

    // Reset filter to Toutes
    await user.click(within(filterGroup).getByRole('button', { name: 'Toutes' }))
    expect(within(filterGroup).getByRole('button', { name: 'Toutes' })).toHaveAttribute(
      'aria-pressed',
      'true'
    )

    // The scopes a connector asks for are drawn with its setup, under the technical details.
    await user.click(screen.getByRole('button', { name: `${chosen.name} — Connecter` }))
    for (const scope of chosen.scopes) {
      expect(screen.getAllByText(scope).length).toBeGreaterThanOrEqual(1)
    }

    await user.type(
      screen.getByLabelText('Secret de signature de test'),
      'whsec_temporary_test_value'
    )
    await user.click(screen.getByRole('button', { name: /Pont d'incidents & supervision/i }))
    expect(screen.getByLabelText('Secret de signature de test')).toHaveValue('')
    expect(screen.getByText(/\/incident \[open\|ack\|resolve\] <titre>/i)).toBeInTheDocument()

    const urlInput = screen.getByLabelText(/URL de destination du webhook/i)
    const verifyBtn = screen.getByRole('button', { name: "Vérifier l'URL du webhook" })

    await user.type(urlInput, 'http://hooks.exemple.fr/insecure')
    await user.click(verifyBtn)

    expect(screen.getByRole('alert')).toHaveTextContent(/SSRF_INSECURE_PROTOCOL/i)
    expect(onWebhookValidated).not.toHaveBeenCalled()

    await user.clear(urlInput)
    await user.type(urlInput, 'https://169.254.169.254/latest/meta-data')
    await user.click(verifyBtn)

    expect(screen.getByRole('alert')).toHaveTextContent(/SSRF_FORBIDDEN_IP/i)
    expect(onWebhookValidated).not.toHaveBeenCalled()

    await user.clear(urlInput)
    await user.type(urlInput, 'https://hooks.exemple-organisation.fr/kodera/incidents')
    await user.click(verifyBtn)

    expect(screen.queryByRole('alert')).toBeNull()
    expect(screen.getByRole('status')).toHaveTextContent(
      'https://hooks.exemple-organisation.fr/kodera/incidents'
    )
    expect(onWebhookValidated).toHaveBeenCalledWith(
      'io.kodera.ext.uptime-incident-bridge',
      'https://hooks.exemple-organisation.fr/kodera/incidents'
    )
    await user.type(urlInput, '/changed')
    expect(screen.queryByTestId('extension-webhook-valid')).toBeNull()
  })

  it('renders localized English labels, descriptions, and verified badges when i18n is en', async () => {
    try {
      await i18n.changeLanguage('en')
      render(<ExtensionsCatalogPanel defaultSelectedId="io.kodera.ext.renderfarm" />)
      expect(
        screen.getByRole('heading', { name: 'Kodera v1 extension catalogue' })
      ).toBeInTheDocument()
      expect(screen.getByText('24 reference implementations')).toBeInTheDocument()
      const filterGroup = screen.getByRole('group', { name: 'Filter by extension category' })
      expect(within(filterGroup).getByRole('button', { name: 'Finance & Billing' })).toBeVisible()
      expect(screen.getByTestId('extension-verified-renderfarm')).toHaveTextContent(
        'Verified v1 schema'
      )
      expect(screen.getByLabelText(/Webhook destination URL/i)).not.toBeVisible()
      await userEvent.click(screen.getByText('Technical details & security', { exact: true }))
      expect(screen.getByLabelText(/Webhook destination URL/i)).toBeVisible()
      expect(screen.getByTestId('extension-verified-renderfarm')).toBeVisible()
      expect(
        screen.getByText(/Tracks 3D and VFX render queues with shot codes/i)
      ).toBeInTheDocument()
    } finally {
      await i18n.changeLanguage('fr')
    }
  })
})

describe('catalog connector identity', () => {
  it('shows the selected brand on the card and detail header without duplicating its accessible name', async () => {
    const user = userEvent.setup()
    const { container } = render(<ExtensionsCatalogPanel />)
    const extension = OFFICIAL_EXTENSIONS_CATALOG.find(
      (item) => item.slug === 'gdrive-document-share'
    )!
    const card = screen.getByRole('button', { name: (name) => name.startsWith(extension.name) })
    expect(card.querySelector('[data-brand="googledrive"]')).not.toBeNull()
    await user.click(card)
    expect(container.querySelectorAll('[data-brand="googledrive"]')).toHaveLength(2)
    for (const image of card.querySelectorAll('img')) expect(image).toHaveAttribute('alt', '')
  })
})

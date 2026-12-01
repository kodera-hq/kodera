import type { KoderaIconName } from '../../ui/icons/KoderaIcons'
import {
  canonicalTemplateId,
  CONNECTOR_IDS,
  CUSTOM_CHANNEL_NAME_PATTERN,
  dbChannelKey,
  isClaimConnectorId,
  slugifyChannelKey,
  TEMPLATE_CATEGORY_KEYS,
  TEMPLATE_CHANNEL_BLUEPRINTS,
  type CanonicalTemplateId,
  type ClaimConnectorId,
  type TemplateChannelBlueprint,
  type TemplateId,
} from './instantClaimClient'

export { CUSTOM_CHANNEL_NAME_PATTERN, dbChannelKey, slugifyChannelKey }

export const CUSTOMIZABLE_PERSONA_IDS = [
  'tech-studio',
  'b2b-advisory',
  'association-coop',
  'open-source-community',
  'public-sector',
  'blank',
  'hackathon',
  'higher-education',
  'nonprofit-foundation',
] as const satisfies readonly CanonicalTemplateId[]

export type CustomizablePersonaId = (typeof CUSTOMIZABLE_PERSONA_IDS)[number]

export type TemplateSelectionId =
  | 'audiovisual'
  | 'studio-tech'
  | 'conseil-b2b'
  | 'association-coop'
  | 'open-source'
  | 'secteur-public'
  | 'blank'
  | 'proximity'
  | 'hackathon'
  | 'higher-education'
  | 'nonprofit-foundation'

export type StarterChannelDescriptor = TemplateChannelBlueprint

export interface LocalizedText {
  readonly fr: string
  readonly en: string
}

export interface TemplatePersonaMetadata {
  readonly templateId: CanonicalTemplateId
  readonly selectionId: TemplateSelectionId
  readonly icon: KoderaIconName
  readonly isCustomizablePersona: boolean
  readonly previewOnly?: boolean | undefined
  readonly terminalDeploymentAvailable: boolean
  readonly estimatedSetupSeconds: 45
  readonly categoryKeys: readonly string[]
  readonly defaultCategoryKey: string
  readonly defaultAudioCategoryKey: string
  readonly summary: LocalizedText
  readonly starterChannels: readonly StarterChannelDescriptor[]
  readonly starterTextChannels: readonly string[]
  readonly starterAudioChannels: readonly string[]
  readonly recommendedRoles: {
    readonly fr: readonly string[]
    readonly en: readonly string[]
  }
  readonly starterDocsSummary: LocalizedText
  readonly starterCollectionsSummary: LocalizedText
  readonly defaultConnectors: readonly ClaimConnectorId[]
}

export const CONNECTOR_LABELS: Record<ClaimConnectorId, LocalizedText> = {
  'frameio-review-bridge': {
    fr: 'Frame.io · Revue vidéo',
    en: 'Frame.io · Video review',
  },
  'github-webhook': {
    fr: 'GitHub · Webhooks',
    en: 'GitHub · Webhooks',
  },
  'linear-sync': {
    fr: 'Linear · Suivi tickets',
    en: 'Linear · Issue sync',
  },
  'sentry-alerts': {
    fr: 'Sentry · Alertes prod',
    en: 'Sentry · Production alerts',
  },
  'qonto-treasury-alerts': {
    fr: 'Qonto · Trésorerie',
    en: 'Qonto · Treasury alerts',
  },
  'stripe-revenue-events': {
    fr: 'Stripe · Revenus',
    en: 'Stripe · Revenue events',
  },
  'calcom-booking-sync': {
    fr: 'Cal.com · Rendez-vous',
    en: 'Cal.com · Booking sync',
  },
  'nextcloud-drive-notifier': {
    fr: 'Nextcloud · Fichiers',
    en: 'Nextcloud · Drive updates',
  },
}

function buildStarterChannels(templateId: CanonicalTemplateId): {
  categoryKeys: readonly string[]
  starterChannels: readonly StarterChannelDescriptor[]
  starterTextChannels: readonly string[]
  starterAudioChannels: readonly string[]
} {
  const starterChannels = TEMPLATE_CHANNEL_BLUEPRINTS[templateId]
  return {
    categoryKeys: TEMPLATE_CATEGORY_KEYS[templateId],
    starterChannels,
    starterTextChannels: starterChannels.filter((ch) => ch.kind === 'text').map((ch) => ch.name),
    starterAudioChannels: starterChannels.filter((ch) => ch.kind === 'audio').map((ch) => ch.name),
  }
}

function validatedConnectors(ids: readonly ClaimConnectorId[]): readonly ClaimConnectorId[] {
  return ids.filter((id) => isClaimConnectorId(id) && CONNECTOR_IDS.includes(id))
}

export const TEMPLATE_PERSONA_CATALOG: Record<CanonicalTemplateId, TemplatePersonaMetadata> = {
  'audiovisual-production': {
    templateId: 'audiovisual-production',
    terminalDeploymentAvailable: true,
    selectionId: 'audiovisual',
    icon: 'files',
    isCustomizablePersona: false,
    estimatedSetupSeconds: 45,
    defaultCategoryKey: 'production',
    defaultAudioCategoryKey: 'plateaux',
    summary: {
      fr: 'Tournage, rushes quotidiens, régie plateau et salle de montage.',
      en: 'Shoot coordination, dailies review, stage control and editing rooms.',
    },
    ...buildStarterChannels('audiovisual-production'),
    recommendedRoles: {
      fr: ['Producteur', 'Réalisateur', 'post-production', 'Superviseur VFX/Son'],
      en: ['Producer', 'Director', 'post-production', 'VFX/Sound Supervisor'],
    },
    starterDocsSummary: {
      fr: 'Feuille de service — Modèle',
      en: 'Call Sheet — Starter Template',
    },
    starterCollectionsSummary: {
      fr: 'Suivi de Post-Production (Tableau & Kanban)',
      en: 'Post-Production Tracker (Table & Board)',
    },
    defaultConnectors: validatedConnectors(['frameio-review-bridge']),
  },
  'tech-studio': {
    templateId: 'tech-studio',
    terminalDeploymentAvailable: true,
    selectionId: 'studio-tech',
    icon: 'grid',
    isCustomizablePersona: true,
    estimatedSetupSeconds: 45,
    defaultCategoryKey: 'engineering',
    defaultAudioCategoryKey: 'voice',
    summary: {
      fr: 'Produit, releases, incidents de production, standup et pair-programming.',
      en: 'Product delivery, releases, incident response, standups and pairing.',
    },
    ...buildStarterChannels('tech-studio'),
    recommendedRoles: {
      fr: ['Lead Tech', 'Product', 'SRE', 'Sécurité'],
      en: ['Tech Lead', 'Product', 'SRE', 'Security'],
    },
    starterDocsSummary: {
      fr: 'Guide Produit & Runbook d’astreinte',
      en: 'Product Handbook & Incident Runbook',
    },
    starterCollectionsSummary: {
      fr: 'Roadmap & Releases (Tableau & Kanban)',
      en: 'Product Roadmap & Releases (Table & Board)',
    },
    defaultConnectors: validatedConnectors(['github-webhook', 'linear-sync', 'sentry-alerts']),
  },
  'b2b-advisory': {
    templateId: 'b2b-advisory',
    terminalDeploymentAvailable: true,
    selectionId: 'conseil-b2b',
    icon: 'workspace',
    isCustomizablePersona: true,
    estimatedSetupSeconds: 45,
    defaultCategoryKey: 'missions',
    defaultAudioCategoryKey: 'salles',
    summary: {
      fr: 'Mandats clients, comités de pilotage, livrables et ponts réunions.',
      en: 'Client engagements, steering committees, deliverables and briefing rooms.',
    },
    ...buildStarterChannels('b2b-advisory'),
    recommendedRoles: {
      fr: ['Associé', 'Directeur de mission', 'Consultant', 'Finance'],
      en: ['Partner', 'Engagement Lead', 'Consultant', 'Finance'],
    },
    starterDocsSummary: {
      fr: 'Cadre de mission & Comité de pilotage',
      en: 'Engagement Charter & Steering Brief',
    },
    starterCollectionsSummary: {
      fr: 'Portefeuille Missions & Livrables',
      en: 'Client Engagements & Deliverables',
    },
    defaultConnectors: validatedConnectors([
      'qonto-treasury-alerts',
      'stripe-revenue-events',
      'calcom-booking-sync',
    ]),
  },
  'association-coop': {
    templateId: 'association-coop',
    terminalDeploymentAvailable: true,
    selectionId: 'association-coop',
    icon: 'roles',
    isCustomizablePersona: true,
    estimatedSetupSeconds: 45,
    defaultCategoryKey: 'vie-collective',
    defaultAudioCategoryKey: 'salons-vocaux',
    summary: {
      fr: 'Vie collective, gouvernance partagée, commissions et assemblées.',
      en: 'Collective life, shared governance, working groups and assemblies.',
    },
    ...buildStarterChannels('association-coop'),
    recommendedRoles: {
      fr: ['Bureau', 'Sociétaire', 'Référent commission', 'Bénévole'],
      en: ['Board', 'Member', 'Committee Lead', 'Volunteer'],
    },
    starterDocsSummary: {
      fr: 'Charte & Gouvernance partagée',
      en: 'Collective Charter & Governance Guide',
    },
    starterCollectionsSummary: {
      fr: 'Registre des décisions & actions',
      en: 'Collective Decisions & Actions Register',
    },
    defaultConnectors: validatedConnectors(['nextcloud-drive-notifier', 'calcom-booking-sync']),
  },
  'open-source-community': {
    templateId: 'open-source-community',
    terminalDeploymentAvailable: false,
    selectionId: 'open-source',
    icon: 'integrations',
    isCustomizablePersona: true,
    previewOnly: true,
    estimatedSetupSeconds: 45,
    defaultCategoryKey: 'community',
    defaultAudioCategoryKey: 'voice',
    summary: {
      fr: 'Annonces, accueil des contributeurs, entraide et salon vocal ouvert.',
      en: 'Release announcements, contributor onboarding, support and community lounge.',
    },
    ...buildStarterChannels('open-source-community'),
    recommendedRoles: {
      fr: ['Mainteneur', 'Triage', 'Contributeur', 'Membre'],
      en: ['Maintainer', 'Triage', 'Contributor', 'Member'],
    },
    starterDocsSummary: {
      fr: 'Guide de contribution (CONTRIBUTING)',
      en: 'Contributor Guide (CONTRIBUTING)',
    },
    starterCollectionsSummary: {
      fr: 'RFCs & Propositions communautaires',
      en: 'Community RFCs & Proposals',
    },
    defaultConnectors: validatedConnectors(['github-webhook', 'sentry-alerts']),
  },
  'public-sector': {
    templateId: 'public-sector',
    terminalDeploymentAvailable: true,
    selectionId: 'secteur-public',
    icon: 'shield',
    isCustomizablePersona: true,
    estimatedSetupSeconds: 45,
    defaultCategoryKey: 'collectivite',
    defaultAudioCategoryKey: 'permanence',
    summary: {
      fr: 'Coordination inter-services, délibérations, conseil et permanence vocale.',
      en: 'Cross-department coordination, deliberations, council room and on-call.',
    },
    ...buildStarterChannels('public-sector'),
    recommendedRoles: {
      fr: ['Direction', 'Secrétariat général', 'Agent', 'Astreinte'],
      en: ['Directorate', 'General Secretariat', 'Officer', 'On-call'],
    },
    starterDocsSummary: {
      fr: 'Trame de note de service & délibération',
      en: 'Service Memorandum & Deliberation Template',
    },
    starterCollectionsSummary: {
      fr: 'Suivi des dossiers & délibérations',
      en: 'Casework & Deliberations Tracker',
    },
    defaultConnectors: validatedConnectors(['nextcloud-drive-notifier']),
  },
  blank: {
    templateId: 'blank',
    terminalDeploymentAvailable: true,
    selectionId: 'blank',
    icon: 'docs',
    isCustomizablePersona: true,
    estimatedSetupSeconds: 45,
    defaultCategoryKey: 'general',
    defaultAudioCategoryKey: 'general',
    summary: {
      fr: 'Un espace épuré avec un salon général pour composer votre structure.',
      en: 'A clean workspace with one general channel to shape at your own pace.',
    },
    ...buildStarterChannels('blank'),
    recommendedRoles: {
      fr: ['Administrateur', 'Membre'],
      en: ['Admin', 'Member'],
    },
    starterDocsSummary: {
      fr: 'Page d’accueil vierge prête à éditer',
      en: 'Clean welcome page ready to edit',
    },
    starterCollectionsSummary: {
      fr: 'Aucune collection pré-remplie',
      en: 'No pre-populated collections',
    },
    defaultConnectors: [],
  },
  hackathon: {
    templateId: 'hackathon',
    terminalDeploymentAvailable: false,
    selectionId: 'hackathon',
    icon: 'spark',
    isCustomizablePersona: true,
    estimatedSetupSeconds: 45,
    defaultCategoryKey: 'projects',
    defaultAudioCategoryKey: 'voice',
    summary: {
      fr: 'Formez les équipes, mobilisez les mentors et passez du défi à la démo.',
      en: 'Build teams, connect with mentors and take your challenge through to demo day.',
    },
    ...buildStarterChannels('hackathon'),
    recommendedRoles: {
      fr: ['Organisateur', 'Mentor', 'Participant', 'Jury'],
      en: ['Organizer', 'Mentor', 'Participant', 'Judge'],
    },
    starterDocsSummary: {
      fr: 'Règlement & Programme du hackathon · Guide de soumission',
      en: 'Hackathon Rules & Schedule · Submission Guide',
    },
    starterCollectionsSummary: {
      fr: 'Projets soumis · Équipe, démo et préparation du jury (Table & Kanban)',
      en: 'Project Submissions · Team, demo and judging readiness (Table & Board)',
    },
    defaultConnectors: validatedConnectors(['github-webhook', 'calcom-booking-sync']),
  },
  'higher-education': {
    templateId: 'higher-education',
    terminalDeploymentAvailable: false,
    selectionId: 'higher-education',
    icon: 'docs',
    isCustomizablePersona: true,
    estimatedSetupSeconds: 45,
    defaultCategoryKey: 'learning-research',
    defaultAudioCategoryKey: 'voice',
    summary: {
      fr: 'Réunissez cours, séminaires, équipes de recherche et permanences pédagogiques.',
      en: 'Bring courses, seminars, research groups and faculty office hours together.',
    },
    ...buildStarterChannels('higher-education'),
    recommendedRoles: {
      fr: ['Direction de département', 'Enseignant', 'Chercheur', 'Étudiant'],
      en: ['Department Lead', 'Faculty', 'Researcher', 'Student'],
    },
    starterDocsSummary: {
      fr: 'Guide du département · Notes de séminaire',
      en: 'Department Handbook · Seminar Notes',
    },
    starterCollectionsSummary: {
      fr: 'Suivi des cours & Laboratoires · Responsable, séance et format (Table & Kanban)',
      en: 'Course & Lab Tracker · Lead, next session and format (Table & Board)',
    },
    defaultConnectors: validatedConnectors(['nextcloud-drive-notifier', 'calcom-booking-sync']),
  },
  'nonprofit-foundation': {
    templateId: 'nonprofit-foundation',
    terminalDeploymentAvailable: false,
    selectionId: 'nonprofit-foundation',
    icon: 'roles',
    isCustomizablePersona: true,
    estimatedSetupSeconds: 45,
    defaultCategoryKey: 'programs',
    defaultAudioCategoryKey: 'voice',
    summary: {
      fr: 'Coordonnez gouvernance, programmes terrain, bénévoles et partenariats à impact.',
      en: 'Coordinate board governance, field programs, volunteers and impact partnerships.',
    },
    ...buildStarterChannels('nonprofit-foundation'),
    recommendedRoles: {
      fr: ['Administrateur', 'Responsable de programme', 'Bénévole', 'Responsable partenariats'],
      en: ['Board Member', 'Program Lead', 'Volunteer', 'Partnership Lead'],
    },
    starterDocsSummary: {
      fr: 'Charte & Gouvernance de la fondation · Guide de l’impact',
      en: 'Foundation Charter & Governance · Impact Playbook',
    },
    starterCollectionsSummary: {
      fr: 'Suivi des subventions & Programmes · Responsable, budget et bilan (Table & Kanban)',
      en: 'Grant & Program Tracker · Owner, budget and reporting date (Table & Board)',
    },
    defaultConnectors: validatedConnectors(['nextcloud-drive-notifier', 'calcom-booking-sync']),
  },
  proximity: {
    templateId: 'proximity',
    terminalDeploymentAvailable: true,
    selectionId: 'proximity',
    icon: 'pin',
    isCustomizablePersona: false,
    estimatedSetupSeconds: 45,
    defaultCategoryKey: 'proximity',
    defaultAudioCategoryKey: 'proximity',
    summary: {
      fr: 'Pointage volontaire et pseudonyme par zones nommées pour équipes terrain.',
      en: 'Voluntary, pseudonymous check-in by named zones for field teams.',
    },
    ...buildStarterChannels('proximity'),
    recommendedRoles: {
      fr: ['Référent', 'Membre'],
      en: ['Coordinator', 'Member'],
    },
    starterDocsSummary: {
      fr: 'Repères de zone & consignes terrain',
      en: 'Zone landmarks & field notes',
    },
    starterCollectionsSummary: {
      fr: 'Un salon texte initial dédié',
      en: 'Single dedicated starter text channel',
    },
    defaultConnectors: [],
  },
}

const SELECTION_TO_TEMPLATE: Record<TemplateSelectionId, CanonicalTemplateId> = {
  audiovisual: 'audiovisual-production',
  'studio-tech': 'tech-studio',
  'conseil-b2b': 'b2b-advisory',
  'association-coop': 'association-coop',
  'open-source': 'open-source-community',
  'secteur-public': 'public-sector',
  blank: 'blank',
  hackathon: 'hackathon',
  'higher-education': 'higher-education',
  'nonprofit-foundation': 'nonprofit-foundation',
  proximity: 'proximity',
}

export function resolveSelectionTemplateId(selection: string): CanonicalTemplateId {
  if (Object.hasOwn(SELECTION_TO_TEMPLATE, selection)) {
    return SELECTION_TO_TEMPLATE[selection as TemplateSelectionId]
  }
  return 'tech-studio'
}

export function getTemplatePersona(id: TemplateId): TemplatePersonaMetadata {
  return TEMPLATE_PERSONA_CATALOG[canonicalTemplateId(id)]
}

export function listCustomizablePersonas(): readonly TemplatePersonaMetadata[] {
  return CUSTOMIZABLE_PERSONA_IDS.map((id) => TEMPLATE_PERSONA_CATALOG[id])
}

/**
 * Validates and resolves a custom starter channel draft against Core `WorkspaceTemplateCustomization`
 * rules: printable `1..64` chars with `>= 1` ASCII `[A-Za-z0-9]`, derived `1..32` `template_key`
 * (`c-<digits>` prefix when starting with a digit), and zero `db_template_key` or `name` collisions.
 */
export function resolveCustomChannelDraft(
  rawDraft: string,
  existingChannels: readonly StarterChannelDescriptor[]
): string | null {
  const derivedKey = slugifyChannelKey(rawDraft)
  if (derivedKey === null) return null
  const candidateDbKey = dbChannelKey(derivedKey)
  for (const existing of existingChannels) {
    if (dbChannelKey(existing.templateKey) === candidateDbKey || existing.name === derivedKey) {
      return null
    }
  }
  return derivedKey
}

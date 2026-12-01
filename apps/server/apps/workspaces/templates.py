"""Official industry workspace templates for Kodera onboarding and warm-pool claim, and the two
vocabularies a claim names them with (docs/specs/WORKSPACE_TEMPLATES.md, contract 0.42.0).

- **Template identifiers** (`WorkspaceTemplateId`). `proximity` is canonical; `crisis-cell` is its
  permanent deprecated alias and resolves to the same template, never a different one.
- **Theme identifiers** (`ThemeId`, `ThemeIdAlias`). `light`, `dark`, `black`, `ciel` and
  `ciel-nuit` are canonical; `givre`, `ardoise` and `real-black` are the deprecated aliases of the
  first three.

An identifier is canonicalised in one place each, `canonical_template_id` and `canonical_theme_id`,
by the claim that sends it and by the reader of a stored provisioning plan alike, so that a claim
sending `light` matches a plan prepared as `givre`.
"""

from dataclasses import dataclass
from typing import Any

from .models import TEMPLATE_KEY, Channel


class UnknownWorkspaceTemplateError(ValueError):
    """Raised when a requested workspace template identifier is not in the official catalogue."""

    def __init__(self, template_id: str) -> None:
        super().__init__(f"unknown workspace template: {template_id}")
        self.template_id = template_id


@dataclass(frozen=True, slots=True)
class CategoryBlueprint:
    key: str
    name: str

    @property
    def db_template_key(self) -> str:
        """Database-safe template_key conforming to models.TEMPLATE_KEY."""
        return self.key.replace("-", "_")


@dataclass(frozen=True, slots=True)
class ChannelBlueprint:
    category_key: str
    template_key: str
    name: str
    kind: str
    topic: str = ""

    @property
    def db_template_key(self) -> str:
        """Database-safe template_key conforming to models.TEMPLATE_KEY."""
        return self.template_key.replace("-", "_")


@dataclass(frozen=True, slots=True)
class CollectionBlueprint:
    key: str
    title: str
    properties: tuple[dict[str, Any], ...]
    views: tuple[dict[str, Any], ...]

    @property
    def db_template_key(self) -> str:
        """Database-safe template_key conforming to models.TEMPLATE_KEY."""
        return self.key.replace("-", "_")


@dataclass(frozen=True, slots=True)
class DocumentBlueprint:
    key: str
    title: str
    markdown: str
    channel_key: str | None = None
    collection_key: str | None = None
    collection_values: tuple[tuple[str, dict[str, Any]], ...] = ()

    @property
    def db_template_key(self) -> str:
        """Database-safe template_key conforming to models.TEMPLATE_KEY."""
        return self.key.replace("-", "_")


@dataclass(frozen=True, slots=True)
class WorkspaceTemplate:
    id: str
    label_fr: str
    categories: tuple[CategoryBlueprint, ...]
    channels: tuple[ChannelBlueprint, ...]
    default_connectors: tuple[str, ...]
    recommended_roles: tuple[str, ...]
    default_theme_id: str
    # The English display label, where Core owns one. Never an identifier: a label is read by a
    # person, an identifier is ASCII and is what is sent and stored.
    label_en: str | None = None
    persona: str | None = None
    collections: tuple[CollectionBlueprint, ...] = ()
    documents: tuple[DocumentBlueprint, ...] = ()
    version: int = 2


# The unified theme vocabulary (contract `ThemeId`), the same on every client and in Core.
THEME_IDS = ("light", "dark", "black", "ciel", "ciel-nuit")
# The identifiers in use before 0.42.0 (contract `ThemeIdAlias`): accepted wherever a ThemeId is,
# and read as the ThemeId each names. `ciel` and `ciel-nuit` have no alias.
THEME_ALIASES = {"givre": "light", "ardoise": "dark", "real-black": "black"}
DEFAULT_THEME_ID = "light"
# The identifier a template took before 0.42.0 (contract `WorkspaceTemplateId`): permanent.
TEMPLATE_ALIASES = {"crisis-cell": "proximity"}

# The proximity channel's own words, where Core carries them: what the room is, and that it is
# not an emergency service, in English and in French.
PROXIMITY_NOT_AN_EMERGENCY_SERVICE = (
    "Proximity is not an emergency service: in an emergency, call your local emergency number "
    "(112 in the EU). / Proximité n'est pas un service d'urgence : en cas d'urgence, appelez le "
    "numéro d'urgence local (112 dans l'UE)."
)


def canonical_theme_id(value: object) -> str | None:
    """The `ThemeId` `value` names, itself or through its alias, or None when it names none."""
    if not isinstance(value, str):
        return None
    theme_id = THEME_ALIASES.get(value, value)
    return theme_id if theme_id in THEME_IDS else None


def canonical_template_id(value: object) -> str | None:
    """The official template `value` names, itself or through its alias, or None."""
    if not isinstance(value, str):
        return None
    template_id = TEMPLATE_ALIASES.get(value, value)
    return template_id if template_id in TEMPLATES else None


def canonical_plan(plan: Any) -> Any:
    """A stored provisioning plan read with today's identifiers: its `theme_id` and `template_id`
    are replaced by the identifiers they name. Everything else is the plan's own, compared as it
    is; a value that names nothing is left alone, and then matches no claim."""
    if not isinstance(plan, dict):
        return plan
    canonical = dict(plan)
    theme_id = canonical_theme_id(plan.get("theme_id"))
    if theme_id is not None:
        canonical["theme_id"] = theme_id
    template_id = canonical_template_id(plan.get("template_id"))
    if template_id is not None:
        canonical["template_id"] = template_id
    return canonical


# The customizable onboarding personas, including the three vertical templates in 0.67.0.
PERSONA_TEMPLATE_IDS = (
    "tech-studio",
    "b2b-advisory",
    "association-coop",
    "open-source-community",
    "public-sector",
    "blank",
    "hackathon",
    "higher-education",
    "nonprofit-foundation",
)

_STATUS_PROPERTY: dict[str, Any] = {
    "id": "status",
    "name": "Statut",
    "type": "select",
    "options": [
        {"id": "todo", "label": "À faire"},
        {"id": "in_progress", "label": "En cours"},
        {"id": "done", "label": "Terminé"},
    ],
}
_PRIORITY_PROPERTY: dict[str, Any] = {
    "id": "priority",
    "name": "Priorité",
    "type": "select",
    "options": [
        {"id": "high", "label": "Haute"},
        {"id": "normal", "label": "Normale"},
        {"id": "low", "label": "Basse"},
    ],
}
_DEFAULT_TABLE_VIEW: dict[str, Any] = {
    "id": "overview",
    "name": "Vue d'ensemble",
    "type": "table",
    "columns": ["status", "priority"],
}
_DEFAULT_BOARD_VIEW: dict[str, Any] = {
    "id": "kanban",
    "name": "Tableau par statut",
    "type": "board",
    "groupByPropertyId": "status",
    "showEmptyGroups": True,
}


# Shared workflow for the vertical trackers; each collection adds its own typed fields.
_VERTICAL_STATUS_PROPERTY: dict[str, Any] = {
    "id": "status",
    "name": "Status",
    "type": "select",
    "options": [
        {"id": "planned", "label": "Planned"},
        {"id": "active", "label": "Active"},
        {"id": "completed", "label": "Completed"},
    ],
}
_VERTICAL_BOARD_VIEW: dict[str, Any] = {
    "id": "workflow",
    "name": "By status",
    "type": "board",
    "groupByPropertyId": "status",
    "showEmptyGroups": True,
}


TEMPLATES: dict[str, WorkspaceTemplate] = {
    "audiovisual-production": WorkspaceTemplate(
        id="audiovisual-production",
        label_fr="Société de production audiovisuelle",
        categories=(
            CategoryBlueprint("production", "Production & Tournage"),
            CategoryBlueprint("post-production", "Post-Production & Rushes"),
            CategoryBlueprint("plateaux", "Plateaux & Salles Vocales"),
        ),
        channels=(
            ChannelBlueprint(
                "production",
                "production",
                "production",
                Channel.Kind.TEXT,
                "Coordination générale des projets et plannings de production",
            ),
            ChannelBlueprint(
                "production",
                "tournage",
                "tournage",
                Channel.Kind.TEXT,
                "Feuilles de service, repérages et logistique plateau",
            ),
            ChannelBlueprint(
                "post-production",
                "post-production",
                "post-production",
                Channel.Kind.TEXT,
                "Montage, étalonnage, mixage et validations Frame.io",
            ),
            ChannelBlueprint(
                "post-production",
                "dailies-rushes",
                "dailies-rushes",
                Channel.Kind.TEXT,
                "Retours quotidiens sur les rushes et notes timecodées",
            ),
            ChannelBlueprint(
                "plateaux",
                "plateau-regie",
                "plateau-regie",
                Channel.Kind.AUDIO,
                "Canal vocal direct plateau et régie",
            ),
            ChannelBlueprint(
                "plateaux",
                "salle-montage",
                "salle-montage",
                Channel.Kind.AUDIO,
                "Session vocale de revue montage et post-production",
            ),
        ),
        default_connectors=("frameio-review-bridge", "nextcloud-drive-notifier"),
        recommended_roles=(
            "Producteur",
            "Réalisateur",
            "post-production",
            "Superviseur VFX/Son",
        ),
        default_theme_id="black",
        label_en="Audiovisual Production Studio",
        collections=(
            CollectionBlueprint(
                key="postprod-tracker",
                title="Suivi de Post-Production",
                properties=(_STATUS_PROPERTY, _PRIORITY_PROPERTY),
                views=(_DEFAULT_TABLE_VIEW, _DEFAULT_BOARD_VIEW),
            ),
        ),
        documents=(
            DocumentBlueprint(
                key="call-sheet",
                title="Feuille de Service — Modèle",
                markdown="# Feuille de Service\n\n## Plateau & Horaires\n\n## Équipe & Contacts\n",
                channel_key="tournage",
                collection_key="postprod-tracker",
                collection_values=(
                    ("status", {"type": "select", "value": "in_progress"}),
                    ("priority", {"type": "select", "value": "high"}),
                ),
            ),
        ),
    ),
    "tech-studio": WorkspaceTemplate(
        id="tech-studio",
        label_fr="Studio Tech & Produit",
        label_en="Startup & Product",
        persona="startup-product",
        categories=(
            CategoryBlueprint("general", "Général"),
            CategoryBlueprint("engineering", "Ingénierie & Produit"),
            CategoryBlueprint("voice", "Salons Vocaux"),
        ),
        channels=(
            ChannelBlueprint(
                "general",
                "general",
                "general",
                Channel.Kind.TEXT,
                "Annonces d'équipe et coordination quotidienne",
            ),
            ChannelBlueprint(
                "engineering",
                "releases",
                "releases",
                Channel.Kind.TEXT,
                "Suivi des déploiements, changelogs et mises en production",
            ),
            ChannelBlueprint(
                "engineering",
                "incidents",
                "incidents",
                Channel.Kind.TEXT,
                "Gestion des alertes de production et post-mortems",
            ),
            ChannelBlueprint(
                "voice",
                "standup",
                "standup",
                Channel.Kind.AUDIO,
                "Point quotidien d'équipe à faible latence",
            ),
            ChannelBlueprint(
                "voice",
                "pairing",
                "pairing",
                Channel.Kind.AUDIO,
                "Session vocale de pair-programming et revue de code",
            ),
        ),
        default_connectors=("github-webhook", "linear-sync", "sentry-alerts"),
        recommended_roles=("Lead Tech", "Product", "SRE", "Security"),
        default_theme_id="dark",
        collections=(
            CollectionBlueprint(
                key="product-roadmap",
                title="Roadmap & Releases",
                properties=(_STATUS_PROPERTY, _PRIORITY_PROPERTY),
                views=(_DEFAULT_TABLE_VIEW, _DEFAULT_BOARD_VIEW),
            ),
        ),
        documents=(
            DocumentBlueprint(
                key="product-handbook",
                title="Guide Produit & Architecture",
                markdown="# Guide Produit & Architecture\n\n## Principes\n\n## Décisions (ADR)\n",
                channel_key="general",
                collection_key="product-roadmap",
                collection_values=(
                    ("status", {"type": "select", "value": "in_progress"}),
                    ("priority", {"type": "select", "value": "normal"}),
                ),
            ),
            DocumentBlueprint(
                key="incident-runbook",
                title="Runbook d'Astreinte & Incidents",
                markdown="# Runbook\n\n## Diagnostic\n\n## Escalade\n\n## Post-mortem\n",
                channel_key="incidents",
            ),
        ),
    ),
    "b2b-advisory": WorkspaceTemplate(
        id="b2b-advisory",
        label_fr="Cabinet & Conseil B2B",
        label_en="Agency & Clients",
        persona="agency-clients",
        categories=(
            CategoryBlueprint("cabinet", "Vie du Cabinet"),
            CategoryBlueprint("missions", "Missions & Livrables"),
            CategoryBlueprint("salles", "Salles de Réunion"),
        ),
        channels=(
            ChannelBlueprint(
                "cabinet",
                "general",
                "general",
                Channel.Kind.TEXT,
                "Coordination interne du cabinet et annonces",
            ),
            ChannelBlueprint(
                "missions",
                "missions-clients",
                "missions-clients",
                Channel.Kind.TEXT,
                "Suivi des mandats, cadrages et comités de pilotage",
            ),
            ChannelBlueprint(
                "missions",
                "livrables",
                "livrables",
                Channel.Kind.TEXT,
                "Revue des rapports, synthèses et propositions commerciales",
            ),
            ChannelBlueprint(
                "salles",
                "salle-associes",
                "salle-associes",
                Channel.Kind.AUDIO,
                "Salle vocale des associés et directeurs",
            ),
            ChannelBlueprint(
                "salles",
                "point-client",
                "point-client",
                Channel.Kind.AUDIO,
                "Pont audio pour réunions et restitutions",
            ),
        ),
        default_connectors=(
            "qonto-treasury-alerts",
            "stripe-revenue-events",
            "calcom-booking-sync",
        ),
        recommended_roles=("Associé", "Directeur de mission", "Consultant", "Finance"),
        default_theme_id="light",
        collections=(
            CollectionBlueprint(
                key="client-missions",
                title="Portefeuille Missions & Livrables",
                properties=(_STATUS_PROPERTY, _PRIORITY_PROPERTY),
                views=(_DEFAULT_TABLE_VIEW, _DEFAULT_BOARD_VIEW),
            ),
        ),
        documents=(
            DocumentBlueprint(
                key="client-charter",
                title="Cadre de Mission & Comité de Pilotage",
                markdown="# Cadre de Mission\n\n## Objectifs\n\n## Jalons & Livrables\n",
                channel_key="missions-clients",
                collection_key="client-missions",
                collection_values=(
                    ("status", {"type": "select", "value": "in_progress"}),
                    ("priority", {"type": "select", "value": "high"}),
                ),
            ),
        ),
    ),
    "association-coop": WorkspaceTemplate(
        id="association-coop",
        label_fr="Association & Coopérative",
        label_en="Association & Coop",
        persona="association-coop",
        categories=(
            CategoryBlueprint("vie-collective", "Vie Collective & Gouvernance"),
            CategoryBlueprint("projets", "Projets & Commissions"),
            CategoryBlueprint("salons-vocaux", "Permanences & Assemblées"),
        ),
        channels=(
            ChannelBlueprint(
                "vie-collective",
                "accueil",
                "accueil",
                Channel.Kind.TEXT,
                "Bienvenue, annonces et vie quotidienne du collectif",
            ),
            ChannelBlueprint(
                "vie-collective",
                "gouvernance",
                "gouvernance",
                Channel.Kind.TEXT,
                "Ordres du jour, décisions collectives et comptes-rendus d'AG",
            ),
            ChannelBlueprint(
                "projets",
                "entraide-projets",
                "entraide-projets",
                Channel.Kind.TEXT,
                "Coordination des groupes de travail et actions bénévoles",
            ),
            ChannelBlueprint(
                "salons-vocaux",
                "foyer",
                "foyer",
                Channel.Kind.AUDIO,
                "Salon vocal permanent d'accueil et d'échange",
            ),
            ChannelBlueprint(
                "salons-vocaux",
                "assemblee",
                "assemblee",
                Channel.Kind.AUDIO,
                "Salle vocale pour conseils d'administration et assemblées",
            ),
        ),
        default_connectors=("nextcloud-drive-notifier", "calcom-booking-sync"),
        recommended_roles=("Bureau", "Sociétaire", "Référent commission", "Bénévole"),
        default_theme_id="ciel",
        collections=(
            CollectionBlueprint(
                key="decisions-collectives",
                title="Registre des Décisions & Actions",
                properties=(_STATUS_PROPERTY, _PRIORITY_PROPERTY),
                views=(_DEFAULT_TABLE_VIEW, _DEFAULT_BOARD_VIEW),
            ),
        ),
        documents=(
            DocumentBlueprint(
                key="governance-charter",
                title="Charte & Gouvernance Partagée",
                markdown="# Charte du Collectif\n\n## Fonctionnement\n\n## Prise de décision\n",
                channel_key="gouvernance",
                collection_key="decisions-collectives",
                collection_values=(
                    ("status", {"type": "select", "value": "done"}),
                    ("priority", {"type": "select", "value": "normal"}),
                ),
            ),
        ),
    ),
    "open-source-community": WorkspaceTemplate(
        id="open-source-community",
        label_fr="Communauté Open-Source",
        label_en="Open-Source Community",
        persona="open-source-community",
        categories=(
            CategoryBlueprint("community", "Communauté"),
            CategoryBlueprint("contributors", "Contributions & Support"),
            CategoryBlueprint("voice", "Salons Vocaux"),
        ),
        channels=(
            ChannelBlueprint(
                "community",
                "general",
                "general",
                Channel.Kind.TEXT,
                "Discussions générales de la communauté",
            ),
            ChannelBlueprint(
                "community",
                "announcements",
                "announcements",
                Channel.Kind.TEXT,
                "Versions publiées, feuilles de route et annonces",
            ),
            ChannelBlueprint(
                "contributors",
                "contributing",
                "contributing",
                Channel.Kind.TEXT,
                "Guide de contribution, revues et RFCs",
            ),
            ChannelBlueprint(
                "contributors",
                "support",
                "support",
                Channel.Kind.TEXT,
                "Entraide utilisateurs et résolution de problèmes",
            ),
            ChannelBlueprint(
                "voice",
                "community-lounge",
                "community-lounge",
                Channel.Kind.AUDIO,
                "Salon vocal ouvert aux mainteneurs et contributeurs",
            ),
        ),
        default_connectors=("github-webhook", "sentry-alerts"),
        recommended_roles=("Mainteneur", "Triage", "Contributeur", "Membre"),
        default_theme_id="dark",
        collections=(
            CollectionBlueprint(
                key="rfcs-tracker",
                title="RFCs & Propositions Communautaires",
                properties=(_STATUS_PROPERTY, _PRIORITY_PROPERTY),
                views=(_DEFAULT_TABLE_VIEW, _DEFAULT_BOARD_VIEW),
            ),
        ),
        documents=(
            DocumentBlueprint(
                key="contributing-guide",
                title="Guide de Contribution (CONTRIBUTING)",
                markdown="# Contribuer au Projet\n\n## Environnement\n\n## Processus de Revue\n",
                channel_key="contributing",
                collection_key="rfcs-tracker",
                collection_values=(
                    ("status", {"type": "select", "value": "done"}),
                    ("priority", {"type": "select", "value": "high"}),
                ),
            ),
        ),
    ),
    "public-sector": WorkspaceTemplate(
        id="public-sector",
        label_fr="Collectivité & Secteur Public",
        label_en="Public Sector & Collectivité",
        persona="public-sector",
        categories=(
            CategoryBlueprint("collectivite", "Services & Direction"),
            CategoryBlueprint("deliberations", "Projets & Délibérations"),
            CategoryBlueprint("permanence", "Permanence Vocale"),
        ),
        channels=(
            ChannelBlueprint(
                "collectivite",
                "accueil",
                "accueil",
                Channel.Kind.TEXT,
                "Informations générales des agents et de la direction",
            ),
            ChannelBlueprint(
                "collectivite",
                "services-generaux",
                "services-generaux",
                Channel.Kind.TEXT,
                "Coordination inter-services et logistique",
            ),
            ChannelBlueprint(
                "deliberations",
                "deliberations",
                "deliberations",
                Channel.Kind.TEXT,
                "Préparation des dossiers, arrêtés et séances",
            ),
            ChannelBlueprint(
                "permanence",
                "salle-du-conseil",
                "salle-du-conseil",
                Channel.Kind.AUDIO,
                "Salle vocale pour réunions de direction et commissions",
            ),
            ChannelBlueprint(
                "permanence",
                "permanence",
                "permanence",
                Channel.Kind.AUDIO,
                "Canal vocal d'astreinte et de continuité de service",
            ),
        ),
        default_connectors=("nextcloud-drive-notifier",),
        recommended_roles=("Direction", "Secrétariat général", "Agent", "Astreinte"),
        default_theme_id="light",
        collections=(
            CollectionBlueprint(
                key="suivi-deliberations",
                title="Suivi des Dossiers & Délibérations",
                properties=(_STATUS_PROPERTY, _PRIORITY_PROPERTY),
                views=(_DEFAULT_TABLE_VIEW, _DEFAULT_BOARD_VIEW),
            ),
        ),
        documents=(
            DocumentBlueprint(
                key="deliberation-template",
                title="Trame de Note de Service & Délibération",
                markdown="# Note de Service\n\n## Objet\n\n## Proposition de Délibération\n",
                channel_key="deliberations",
                collection_key="suivi-deliberations",
                collection_values=(
                    ("status", {"type": "select", "value": "todo"}),
                    ("priority", {"type": "select", "value": "normal"}),
                ),
            ),
        ),
    ),
    "blank": WorkspaceTemplate(
        id="blank",
        label_fr="Espace vierge",
        label_en="Blank",
        persona="blank",
        categories=(CategoryBlueprint("general", "Général"),),
        channels=(
            ChannelBlueprint(
                "general",
                "general",
                "general",
                Channel.Kind.TEXT,
                "",
            ),
        ),
        default_connectors=(),
        recommended_roles=(),
        default_theme_id="light",
    ),
    "hackathon": WorkspaceTemplate(
        id="hackathon",
        label_fr="Hackathon & Sprint d’innovation",
        label_en="Hackathon & Innovation Sprint",
        persona="hackathon",
        categories=(
            CategoryBlueprint("event-hub", "Event Hub"),
            CategoryBlueprint("projects", "Teams & Projects"),
            CategoryBlueprint("voice", "Live Demos & Mentoring"),
        ),
        channels=(
            ChannelBlueprint(
                "event-hub",
                "announcements",
                "announcements",
                Channel.Kind.TEXT,
                "Official schedule updates, challenge briefs and judging announcements",
            ),
            ChannelBlueprint(
                "event-hub",
                "general",
                "general",
                Channel.Kind.TEXT,
                "Participant introductions, event logistics and shared discoveries",
            ),
            ChannelBlueprint(
                "projects",
                "team-formation",
                "team-formation",
                Channel.Kind.TEXT,
                "Pitch an idea, share your skills and find teammates",
            ),
            ChannelBlueprint(
                "projects",
                "mentor-helpdesk",
                "mentor-helpdesk",
                Channel.Kind.TEXT,
                "Ask a focused question and request a mentor review",
            ),
            ChannelBlueprint(
                "projects",
                "project-submissions",
                "project-submissions",
                Channel.Kind.TEXT,
                "Share your project page, repository and demo before the submission cutoff",
            ),
            ChannelBlueprint(
                "voice",
                "stage-demos",
                "stage-demos",
                Channel.Kind.AUDIO,
                "Live project demos, mentor feedback and closing presentations",
            ),
        ),
        default_connectors=("github-webhook", "calcom-booking-sync"),
        recommended_roles=("Organizer", "Mentor", "Participant", "Judge"),
        default_theme_id="dark",
        collections=(
            CollectionBlueprint(
                key="project-submissions",
                title="Project Submissions",
                properties=(
                    _VERTICAL_STATUS_PROPERTY,
                    {"id": "team", "name": "Team", "type": "text"},
                    {"id": "demo_url", "name": "Demo URL", "type": "url"},
                    {"id": "ready", "name": "Ready for judging", "type": "checkbox"},
                ),
                views=(
                    {
                        "id": "overview",
                        "name": "All projects",
                        "type": "table",
                        "columns": ["status", "team", "demo_url", "ready"],
                    },
                    _VERTICAL_BOARD_VIEW,
                ),
            ),
        ),
        documents=(
            DocumentBlueprint(
                key="hackathon-rules",
                title="Hackathon Rules & Schedule",
                markdown=(
                    "# Hackathon Rules & Schedule\n\n"
                    "## Challenge and eligibility\nDefine the problem, eligible participants and team size. "
                    "Publish the code of conduct and an organizer contact.\n\n"
                    "## Sprint schedule\nSet the kickoff, team formation, mentor sessions, "
                    "submission cutoff and demo order with an explicit time zone.\n\n"
                    "## Judging\nConfirm criteria for impact, originality, execution and presentation. "
                    "Declare conflicts of interest before assigning judges.\n"
                ),
                channel_key="announcements",
            ),
            DocumentBlueprint(
                key="submission-guide",
                title="Submission Guide",
                markdown=(
                    "# Submission Guide\n\n"
                    "1. Create a project page in Project Submissions and name your team.\n"
                    "2. Explain the problem, intended users and what you built during the sprint.\n"
                    "3. Link the repository and a working demo; document setup and dependencies.\n"
                    "4. Check licenses, remove credentials and obtain consent for shared media.\n"
                    "5. Mark Ready for judging and post the page in #project-submissions.\n"
                ),
                channel_key="project-submissions",
            ),
            DocumentBlueprint(
                key="sample-project",
                title="Example Project — Accessible Campus Map",
                markdown=(
                    "# Accessible Campus Map\n\n"
                    "Starter example: replace this page with your team's submission.\n\n"
                    "## Problem\nHelp visitors find step-free routes between event spaces.\n\n"
                    "## Prototype and demo\nDescribe the route prototype, evidence and limitations.\n\n"
                    "## Next steps\nValidate routes with accessibility volunteers before publishing.\n"
                ),
                channel_key="project-submissions",
                collection_key="project-submissions",
                collection_values=(
                    ("status", {"type": "select", "value": "planned"}),
                    ("team", {"type": "text", "value": "Example team"}),
                    ("ready", {"type": "checkbox", "value": False}),
                ),
            ),
        ),
    ),
    "higher-education": WorkspaceTemplate(
        id="higher-education",
        label_fr="Enseignement supérieur & Laboratoire de recherche",
        label_en="Higher Education & Research Lab",
        persona="higher-education",
        categories=(
            CategoryBlueprint("campus", "Campus & Department"),
            CategoryBlueprint("learning-research", "Learning & Research"),
            CategoryBlueprint("voice", "Office Hours"),
        ),
        channels=(
            ChannelBlueprint(
                "campus",
                "campus-announcements",
                "campus-announcements",
                Channel.Kind.TEXT,
                "Department notices, academic calendar updates and campus resources",
            ),
            ChannelBlueprint(
                "learning-research",
                "courses-seminars",
                "courses-seminars",
                Channel.Kind.TEXT,
                "Course materials, seminar agendas and reading discussions",
            ),
            ChannelBlueprint(
                "learning-research",
                "research-groups",
                "research-groups",
                Channel.Kind.TEXT,
                "Research methods, lab coordination and reproducibility reviews",
            ),
            ChannelBlueprint(
                "learning-research",
                "student-qna",
                "student-qna",
                Channel.Kind.TEXT,
                "Student questions, peer support and teaching assistant guidance",
            ),
            ChannelBlueprint(
                "voice",
                "office-hours",
                "office-hours",
                Channel.Kind.AUDIO,
                "Live faculty office hours, supervision and small-group tutorials",
            ),
        ),
        default_connectors=("nextcloud-drive-notifier", "calcom-booking-sync"),
        recommended_roles=("Department Lead", "Faculty", "Researcher", "Student"),
        default_theme_id="dark",
        collections=(
            CollectionBlueprint(
                key="course-lab-tracker",
                title="Course & Lab Tracker",
                properties=(
                    _VERTICAL_STATUS_PROPERTY,
                    {"id": "lead", "name": "Course or lab lead", "type": "text"},
                    {"id": "next_session", "name": "Next session", "type": "date"},
                    {
                        "id": "format",
                        "name": "Format",
                        "type": "select",
                        "options": [
                            {"id": "course", "label": "Course"},
                            {"id": "seminar", "label": "Seminar"},
                            {"id": "lab", "label": "Research lab"},
                        ],
                    },
                ),
                views=(
                    {
                        "id": "overview",
                        "name": "Courses and labs",
                        "type": "table",
                        "columns": ["status", "lead", "next_session", "format"],
                    },
                    _VERTICAL_BOARD_VIEW,
                ),
            ),
        ),
        documents=(
            DocumentBlueprint(
                key="department-handbook",
                title="Department Handbook",
                markdown=(
                    "# Department Handbook\n\n"
                    "## Welcome and contacts\nList department services, student support and lab contacts.\n\n"
                    "## Teaching and supervision\nDescribe course access, office hours, "
                    "assessment expectations and accommodations.\n\n"
                    "## Research practice\nRecord ethics review, data management, authorship "
                    "and reproducibility requirements. Share restricted research only with authorized groups.\n"
                ),
                channel_key="campus-announcements",
            ),
            DocumentBlueprint(
                key="seminar-notes",
                title="Seminar Notes",
                markdown=(
                    "# Seminar Notes\n\n"
                    "## Session details\nAdd the speaker, topic, date, time zone and reading links.\n\n"
                    "## Discussion\nCapture key arguments, evidence and open questions together.\n\n"
                    "## Follow-up\nAssign reading or experiments, an owner and the next review. "
                    "Ask permission before sharing a recording or participant details.\n"
                ),
                channel_key="courses-seminars",
            ),
            DocumentBlueprint(
                key="sample-lab",
                title="Example Lab — Reproducible Research",
                markdown=(
                    "# Reproducible Research Lab\n\n"
                    "Starter example: replace the lead and session details before sharing.\n\n"
                    "## Objective\nReproduce a published result using an openly licensed dataset.\n\n"
                    "## Preparation\nList readings, environment requirements and accessibility needs.\n\n"
                    "## Deliverable\nShare methods, results and limitations in #research-groups.\n"
                ),
                channel_key="research-groups",
                collection_key="course-lab-tracker",
                collection_values=(
                    ("status", {"type": "select", "value": "planned"}),
                    ("format", {"type": "select", "value": "lab"}),
                    ("next_session", {"type": "date", "value": None}),
                ),
            ),
        ),
    ),
    "nonprofit-foundation": WorkspaceTemplate(
        id="nonprofit-foundation",
        label_fr="Organisation à but non lucratif & Fondation",
        label_en="Non-Profit & Foundation",
        persona="nonprofit-foundation",
        categories=(
            CategoryBlueprint("foundation", "Foundation & Governance"),
            CategoryBlueprint("programs", "Programs & Partnerships"),
            CategoryBlueprint("voice", "Community Meetings"),
        ),
        channels=(
            ChannelBlueprint(
                "foundation",
                "announcements",
                "announcements",
                Channel.Kind.TEXT,
                "Foundation updates, key decisions and community notices",
            ),
            ChannelBlueprint(
                "foundation",
                "governance-board",
                "governance-board",
                Channel.Kind.TEXT,
                "Board agendas, approved minutes and governance actions",
            ),
            ChannelBlueprint(
                "programs",
                "field-programs",
                "field-programs",
                Channel.Kind.TEXT,
                "Program delivery, field coordination and impact evidence",
            ),
            ChannelBlueprint(
                "programs",
                "volunteers",
                "volunteers",
                Channel.Kind.TEXT,
                "Volunteer onboarding, available shifts and peer support",
            ),
            ChannelBlueprint(
                "programs",
                "grants-partnerships",
                "grants-partnerships",
                Channel.Kind.TEXT,
                "Funding opportunities, grant applications and partner commitments",
            ),
            ChannelBlueprint(
                "voice",
                "townhall",
                "townhall",
                Channel.Kind.AUDIO,
                "Live community townhalls, volunteer briefings and program reviews",
            ),
        ),
        default_connectors=("nextcloud-drive-notifier", "calcom-booking-sync"),
        recommended_roles=("Board Member", "Program Lead", "Volunteer", "Partnership Lead"),
        default_theme_id="dark",
        collections=(
            CollectionBlueprint(
                key="grant-program-tracker",
                title="Grant & Program Tracker",
                properties=(
                    _VERTICAL_STATUS_PROPERTY,
                    {"id": "owner", "name": "Program owner", "type": "text"},
                    {"id": "budget", "name": "Budget amount", "type": "number"},
                    {"id": "due_date", "name": "Next reporting date", "type": "date"},
                ),
                views=(
                    {
                        "id": "overview",
                        "name": "Grants and programs",
                        "type": "table",
                        "columns": ["status", "owner", "budget", "due_date"],
                    },
                    _VERTICAL_BOARD_VIEW,
                ),
            ),
        ),
        documents=(
            DocumentBlueprint(
                key="foundation-charter",
                title="Foundation Charter & Governance",
                markdown=(
                    "# Foundation Charter & Governance\n\n"
                    "## Purpose\nState the mission, communities served and intended public benefit.\n\n"
                    "## Decision process\nRecord board responsibilities, quorum, delegated authority "
                    "and how conflicts of interest are declared.\n\n"
                    "## Transparency\nPublish approved decisions and reporting practices. "
                    "Set restricted access before sharing confidential board or beneficiary records.\n"
                ),
                channel_key="governance-board",
            ),
            DocumentBlueprint(
                key="impact-playbook",
                title="Impact Playbook",
                markdown=(
                    "# Impact Playbook\n\n"
                    "## Outcomes\nDefine the change each program seeks and how participants shape it.\n\n"
                    "## Delivery\nAssign a program owner, volunteer briefing and escalation contact.\n\n"
                    "## Evidence and reporting\nAgree indicators, a reporting cadence and a learning review. "
                    "Collect only necessary data and obtain consent before sharing stories or photos.\n"
                ),
                channel_key="field-programs",
            ),
            DocumentBlueprint(
                key="sample-program",
                title="Example Program — Community Learning",
                markdown=(
                    "# Community Learning Program\n\n"
                    "Starter example: confirm the scope, owner, currency and budget before launch.\n\n"
                    "## Outcome\nImprove access to community learning sessions.\n\n"
                    "## Funding and delivery\nRecord the funding source, partner commitments and milestones.\n\n"
                    "## Review\nTrack attendance in aggregate and discuss participant feedback.\n"
                ),
                channel_key="grants-partnerships",
                collection_key="grant-program-tracker",
                collection_values=(
                    ("status", {"type": "select", "value": "planned"}),
                    ("budget", {"type": "number", "value": None}),
                    ("due_date", {"type": "date", "value": None}),
                ),
            ),
        ),
    ),
    "proximity": WorkspaceTemplate(
        id="proximity",
        label_fr="#proximité",
        label_en="#proximity",
        categories=(CategoryBlueprint("proximity", "Proximité"),),
        # Exactly one default channel: the proximity room itself. People add further proximity
        # channels with `createChannel` and invite members with the channel's access document.
        channels=(
            ChannelBlueprint(
                "proximity",
                "proximity",
                "proximity",
                Channel.Kind.TEXT,
                PROXIMITY_NOT_AN_EMERGENCY_SERVICE,
            ),
        ),
        default_connectors=(),
        recommended_roles=("Référent", "Membre"),
        default_theme_id="black",
    ),
}


def resolve_template(template_id: str) -> WorkspaceTemplate:
    """Return the official WorkspaceTemplate `template_id` names, by its identifier or by a
    deprecated alias of it, or raise UnknownWorkspaceTemplateError."""
    canonical = canonical_template_id(template_id)
    if canonical is None:
        raise UnknownWorkspaceTemplateError(str(template_id))
    return TEMPLATES[canonical]


def list_templates() -> list[WorkspaceTemplate]:
    """Return the ordered catalogue of official workspace templates."""
    return list(TEMPLATES.values())


__all__ = [
    "DEFAULT_THEME_ID",
    "PERSONA_TEMPLATE_IDS",
    "PROXIMITY_NOT_AN_EMERGENCY_SERVICE",
    "TEMPLATE_ALIASES",
    "TEMPLATE_KEY",
    "TEMPLATES",
    "THEME_ALIASES",
    "THEME_IDS",
    "CategoryBlueprint",
    "ChannelBlueprint",
    "CollectionBlueprint",
    "DocumentBlueprint",
    "UnknownWorkspaceTemplateError",
    "WorkspaceTemplate",
    "canonical_plan",
    "canonical_template_id",
    "canonical_theme_id",
    "list_templates",
    "resolve_template",
]

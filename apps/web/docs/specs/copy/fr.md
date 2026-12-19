# Message catalogue — French (default)

**Status:** Proposed · **Owner:** zôÖma

French is the product's default language. This file is the source of truth for meaning; `en.md`
is the translation. The runtime file `src/i18n/fr.json` is generated from this table and CI fails
when a key is present here and missing there, or present in one language and not the other.

## Rules applied throughout

- **Vouvoiement** everywhere. Never "tu".
- **Verb-led buttons** that name the outcome: "Envoyer les invitations", never "OK" or "Valider".
- **Errors state the cause, then the next action**, in that order, in one or two sentences.
- **No product jargon**: never "tenant", "realm", "provisioning", "job", "SSO". The customer
  reads "vos comptes", "installation", "connexion avec les comptes de votre entreprise".
  **"Instance" is customer vocabulary**, not jargon: the owner-approved copy in the design drop
  uses "votre instance" throughout and its glossary makes it the customer phrase for a tenant.
  "Votre espace" survives in the strings written before the drop and means the same thing; new
  copy uses "instance". The glossary in [`../README.md`](../README.md) is the authority.
- **Money**: comma decimal separator and a no-break space before the sign — `5,99 €`,
  `403,20 €`, `1 490 €`. Format examples only; the runtime formats with `Intl`.
- **Dates** in body copy are written in full: `31 décembre 2026`, `1er mars 2027`. Tables may use
  `31/12/2026`. Times use `15 h 30`. Format examples only.
- **Placeholders** are named: `{count}`, `{organisation}`, `{host}`, `{amount}`, `{date}`,
  `{person}`, `{provider}`. Plurals use ICU `plural`.
- Feminine and masculine agreement: copy is written to avoid gendered participles addressed to
  the reader wherever possible ("Vous serez redirigé·e" is avoided by rewriting to "Nous vous
  redirigeons"). Where a wireframe in the specs shows a gendered form, this catalogue is the
  authority.

---

## 1. Common

| Key | Texte |
|---|---|
| `console.common.action-continue` | Continuer |
| `console.common.action-back` | Retour |
| `console.common.action-cancel` | Annuler |
| `console.common.action-retry` | Réessayer |
| `console.common.action-copy` | Copier |
| `console.common.action-copy-all` | Tout copier |
| `console.common.action-download` | Télécharger |
| `console.common.action-close` | Fermer |
| `console.common.action-open` | Ouvrir |
| `console.common.action-resend` | Relancer |
| `console.common.action-contact-support` | Nous écrire |
| `console.common.action-load-more` | Afficher {count} de plus |
| `console.common.toast-copied` | Copié |
| `console.common.a11y-copied` | {field} copié dans le presse-papiers. |
| `console.common.a11y-opens-new-tab` | Ouvre un nouvel onglet |
| `console.common.a11y-page-loaded` | Page {title} chargée. |
| `console.common.hint-optional` | Facultatif |
| `console.common.hint-required` | Obligatoire |
| `console.common.error-unavailable` | Le service est momentanément indisponible. Réessayez dans quelques minutes ; si cela persiste, écrivez-nous à {email}. |
| `console.common.error-rate-limited` | Trop de tentatives. Réessayez dans {seconds} secondes. |
| `console.common.error-offline` | Votre connexion à Internet est interrompue. Les modifications sont mises en pause et reprendront automatiquement. |
| `console.common.error-unexpected` | Une opération n'a pas abouti. Réessayez ; si cela persiste, écrivez-nous à {email} en indiquant la référence {requestId}. |
| `console.common.label-request-reference` | Référence : {requestId} |
| `console.common.title-not-found` | Organisation introuvable |
| `console.common.body-not-found-organisation` | Aucune organisation ne correspond à cette adresse. Vérifiez le lien, ou connectez-vous pour retrouver la vôtre. |
| `console.common.title-page-not-found` | Page introuvable |
| `console.common.body-page-not-found` | Cette page n’existe pas. Retournez à votre espace de travail pour continuer. |
| `console.common.action-back-to-workspace` | Retour à l’espace de travail |
| `console.common.body-area-pending` | Cette page n'est pas encore disponible. |
| `console.common.a11y-loading` | Chargement |
| `console.common.a11y-notification` | Notification |
| `console.common.a11y-notifications-region` | Notifications temporaires |
| `console.common.app-title` | Kodera |
| `console.common.product-name` | Kodera |

## 2. Shell

| Key | Texte |
|---|---|
| `console.shell.nav.title-home` | Accueil |
| `console.shell.nav.title-apps` | Applications |
| `console.shell.nav.title-people` | Personnes |
| `console.shell.nav.title-domain` | Domaine & identité |
| `console.shell.nav.title-invoices` | Facturation |
| `console.shell.nav.title-help` | Aide |
| `console.shell.nav.hint-provisioning` | Disponible dès que votre instance est prête. |
| `console.shell.nav.action-skip-to-content` | Aller au contenu |
| `console.shell.nav.a11y-label` | Navigation principale |
| `console.shell.rail.a11y-label` | Modules |
| `console.shell.rail.a11y-home` | Accueil de {organisation} |
| `console.shell.rail.title-console` | Console |
| `console.shell.rail.title-settings` | Réglages |
| `console.shell.tabs.a11y-label` | Navigation par onglets |
| `console.shell.tabs.title-more` | Plus |
| `console.shell.topbar.title-menu` | Compte et organisation |
| `console.shell.topbar.title-menu-button` | {initials} · Compte et organisation |
| `console.shell.switcher.label` | Organisation |
| `console.shell.switcher.placeholder-search` | Rechercher une organisation |
| `console.shell.switcher.action-sign-out` | Se déconnecter |
| `console.shell.switcher.a11y-current` | Organisation actuelle |
| `console.shell.account.title` | Votre compte |
| `console.shell.account.action-security` | Sécurité et connexion |
| `console.shell.account.action-appearance` | Apparence |
| `console.shell.account.action-language` | Langue |
| `console.shell.account.language-fr` | Français |
| `console.shell.account.language-en` | English |
| `console.shell.account.action-sign-out` | Se déconnecter |
| `console.shell.account.status-role-owner` | Propriétaire |
| `console.shell.account.status-role-admin` | Administratrice / Administrateur |
| `console.shell.account.status-role-billing` | Facturation |
| `console.shell.account.status-role-member` | Membre |
| `console.shell.capacity.status-summary` | {used} sur {limit} places |
| `console.shell.banner.status-incident` | {component} : service perturbé depuis {time}. |
| `console.shell.banner.action-incident-details` | En savoir plus |
| `console.shell.banner.status-maintenance` | Maintenance prévue {date} à {time}, environ {minutes} minutes. |
| `console.shell.banner.status-capacity` | Vous approchez de la limite de {limit} personnes en réunion en même temps. |
| `console.shell.banner.status-dunning` | Une facture est en retard de paiement ({amount}). |
| `console.shell.banner.status-dunning-no-amount` | Une facture est en retard de paiement. |
| `console.shell.banner.status-dunning-member` | Un paiement est en attente. Pour toute question, contactez le propriétaire de votre organisation. |
| `console.shell.banner.action-dunning-invoice` | Voir la facture |
| `console.shell.banner.status-offline` | Pas de connexion Internet. Les données affichées datent de {time}. |
| `console.shell.session.status-restoring` | Restauration de votre session… |
| `console.shell.session.title-expiring` | Votre session va expirer |
| `console.shell.session.subtitle-expiring` | Par sécurité, votre session se fermera dans {minutes} minutes. |
| `console.shell.session.action-stay` | Garder la session ouverte |
| `console.shell.session.action-sign-out` | Se déconnecter |
| `console.shell.session.error-expired` | Reconnectez-vous pour continuer. |
| `console.shell.session.action-sign-in-again` | Se reconnecter |
| `console.shell.session.a11y-countdown` | Déconnexion dans {seconds} secondes. |
| `console.shell.session.title-expired` | Votre session a expiré |
| `console.shell.session.body-expired` | Reconnectez-vous pour reprendre là où vous en étiez. |
| `console.shell.session.title-unrecognized` | Votre session n'est pas reconnue |
| `console.shell.session.body-unrecognized` | Reconnectez-vous pour continuer. |
| `console.shell.session.title-restore-failed` | Nous n'avons pas pu rétablir votre session |
| `console.shell.session.body-restore-failed` | Déconnectez-vous, puis reconnectez-vous. Si cela persiste, écrivez-nous à {email}. |
| `console.shell.session.title-no-organisation` | Pas encore d'organisation |
| `console.shell.session.body-no-organisation` | Votre connexion a réussi, mais votre compte n'est rattaché à aucune organisation. Si vous avez reçu une invitation, rouvrez le lien de l'e-mail d'invitation pour la rejoindre. Sinon, demandez aux propriétaires de l'organisation de vous y ajouter. |
| `console.shell.access.error-role` | Cette page est réservée aux administrateurs. Demandez à {owner} de vous donner ce rôle. |
| `console.shell.access.label-owner-fallback` | un⋅e administrateur⋅trice de votre organisation |
| `console.shell.access.error-tier` | Cette fonctionnalité est incluse à partir de la formule {pack}. |
| `console.shell.access.action-see-plans` | Voir les formules |
| `console.shell._.error-load-failed` | Impossible de charger votre console. Réessayez ; si cela persiste, écrivez-nous à {email}. |
| `console.shell._.title-load-failed` | Impossible d'afficher votre console |
| `console.shell._.body-load-failed` | Réessayez dans quelques instants. Si cela persiste, écrivez-nous à {email}. |
| `console.shell.staff.badge` | Personnel Kodera |

## 3. Login

### 3.1 `realm`

| Key | Texte |
|---|---|
| `console.login._.sign-out-finishing` | Déconnexion en cours pour tous les espaces liés à cette connexion. |
| `console.login.realm.title` | Se connecter à votre console |
| `console.login.realm.subtitle` | Indiquez votre adresse e-mail professionnelle. |
| `console.login.realm.subtitle-slug` | Indiquez l'identifiant de votre organisation. |
| `console.login.realm.label-email` | Adresse e-mail |
| `console.login.realm.placeholder-email` | prenom.nom@votreentreprise.fr |
| `console.login.realm.action-continue` | Continuer |
| `console.login.realm.action-use-slug` | Utiliser l'identifiant de votre organisation |
| `console.login.realm.label-slug` | Identifiant de votre organisation |
| `console.login.realm.placeholder-slug` | acme-sa |
| `console.login.realm.hint-slug` | Il figure dans votre e-mail de bienvenue. |
| `console.login.realm.action-use-email` | Utiliser une adresse e-mail |
| `console.login.realm.action-help` | Besoin d'aide ? |
| `console.login.realm.action-create-workspace` | Créer un espace |
| `console.login.realm.status-opening-sign-in` | Ouverture de la connexion sécurisée… |
| `console.login.realm.error-sign-in` | La connexion n'a pas pu démarrer. Réessayez. |
| `console.login.realm.error-email-required` | Saisissez votre adresse e-mail pour continuer. |
| `console.login.realm.error-email-format` | Cette adresse ne semble pas complète. Vérifiez qu'elle contient un @ et un nom de domaine. |
| `console.login.realm.error-email-invalid` | Cette adresse n'est pas valide. Vérifiez qu'elle ne contient ni espace ni lettre accentuée. |
| `console.login.realm.error-domain-unknown` | Aucune organisation n'utilise le domaine {domain}. Utilisez l'identifiant de votre organisation, ou écrivez-nous à {email}. |
| `console.login.realm.error-rate-limited` | {count, plural, one {Trop de tentatives. Réessayez dans {count} seconde.} many {Trop de tentatives. Réessayez dans {count} secondes.} other {Trop de tentatives. Réessayez dans {count} secondes.}} |
| `console.login.realm.error-rate-limited-minutes` | {count, plural, one {Trop de tentatives. Réessayez dans {count} minute.} many {Trop de tentatives. Réessayez dans {count} minutes.} other {Trop de tentatives. Réessayez dans {count} minutes.}} |
| `console.login.realm.error-rate-limited-hours` | {count, plural, one {Trop de tentatives. Réessayez dans {count} heure.} many {Trop de tentatives. Réessayez dans {count} heures.} other {Trop de tentatives. Réessayez dans {count} heures.}} |
| `console.login.realm.a11y-retry-ready` | Vous pouvez réessayer. |
| `console.login.realm.error-rate-limited-no-wait` | Trop de tentatives. Réessayez. |
| `console.login.realm.error-unavailable` | {count, plural, one {Le service est momentanément indisponible. Réessayez dans {count} seconde ; si cela persiste, écrivez-nous à {email}.} many {Le service est momentanément indisponible. Réessayez dans {count} secondes ; si cela persiste, écrivez-nous à {email}.} other {Le service est momentanément indisponible. Réessayez dans {count} secondes ; si cela persiste, écrivez-nous à {email}.}} |
| `console.login.realm.error-slug-format` | Un identifiant contient de 5 à 20 caractères : lettres sans accent, chiffres et tirets. Il ne commence ni ne finit par un tiret. |
| `console.login.realm.error-slug-unknown` | Cet identifiant ne correspond à aucune organisation. Vérifiez votre e-mail de bienvenue. |

### 3.2 `organisation`

| Key | Texte |
|---|---|
| `console.login.organisation.title` | {count, plural, one {{count} organisation utilise cette adresse} other {{count} organisations utilisent cette adresse}} |
| `console.login.organisation.subtitle` | Choisissez celle à laquelle vous voulez vous connecter. |
| `console.login.organisation.action-back` | Utiliser une autre adresse |
| `console.login.organisation.error-load-failed` | Impossible d'afficher vos organisations. Réessayez. |

### 3.3 `handoff`

| Key | Texte |
|---|---|
| `console.login.handoff.title` | Redirection vers la page de connexion de {organisation}… |
| `console.login.handoff.action-continue` | Continuer |
| `console.login.handoff.error-blocked` | La redirection a été bloquée par votre navigateur. Cliquez sur « Continuer », ou autorisez les redirections pour ce site. |
| `console.login.handoff.a11y-redirecting` | Redirection en cours. |
| `console.login.handoff.android-return-failed` | La connexion n’a pas abouti dans Kodera. Fermez cet onglet, revenez dans l’application Kodera et réessayez. Si vous n’avez pas annulé la connexion, vérifiez que Kodera peut ouvrir les liens compatibles dans les réglages de l’appareil. |

### 3.4 `mfa`

| Key | Texte |
|---|---|
| `console.login.mfa.title-unavailable` | Double authentification requise |
| `console.login.mfa.body-unavailable` | Votre compte doit être protégé par une deuxième vérification. Son activation n’est pas encore disponible dans cette console. Contactez l’administrateur de votre organisation avant de réessayer. |
| `console.login.mfa.warning-simulation` | Démonstration uniquement : cette simulation ne sécurise pas votre compte. N’utilisez pas les codes affichés pour un compte réel. |
| `console.login.mfa.status-loading-simulation` | Chargement de la démonstration… |
| `console.login.mfa.title` | Sécurisez votre compte |
| `console.login.mfa.subtitle` | Une deuxième vérification est demandée à chaque administrateur. |
| `console.login.mfa.title-passkey` | La clé de votre appareil |
| `console.login.mfa.subtitle-passkey` | Face ID, empreinte ou code de votre appareil. Rien à retenir, rien à installer. |
| `console.login.mfa.action-passkey` | Configurer la clé de cet appareil |
| `console.login.mfa.title-totp` | Une application d'authentification |
| `console.login.mfa.subtitle-totp` | Google Authenticator, Authy, FreeOTP ou équivalent. |
| `console.login.mfa.action-totp` | Utiliser une application |
| `console.login.mfa.hint-no-sms` | Ces deux méthodes fonctionnent hors ligne. Nous n'envoyons jamais de code par SMS. |
| `console.login.mfa.title-totp-step1` | Scannez ce code dans votre application |
| `console.login.mfa.hint-totp-secret` | Ou saisissez cette clé à la main : |
| `console.login.mfa.title-totp-step2` | Saisissez les six chiffres affichés |
| `console.login.mfa.label-code` | Code à six chiffres |
| `console.login.mfa.title-totp-step3` | Conservez vos codes de secours |
| `console.login.mfa.subtitle-recovery` | Ils vous permettent de vous connecter si vous perdez votre téléphone. Conservez-les hors de votre ordinateur. |
| `console.login.mfa.action-download-recovery` | Télécharger les codes de secours |
| `console.login.mfa.action-print-recovery` | Imprimer |
| `console.login.mfa.action-finish` | Terminer |
| `console.login.mfa.error-code-format` | Le code comporte six chiffres. |
| `console.login.mfa.error-code-invalid` | Ce code n'est pas valide. Vérifiez l'heure de votre téléphone, puis saisissez le code affiché maintenant. |
| `console.login.mfa.error-locked` | Trop de tentatives. Réessayez dans {seconds} secondes. |
| `console.login.mfa.error-passkey-unsupported` | Votre navigateur ou votre appareil ne permet pas cette méthode. Utilisez une application d'authentification. |
| `console.login.mfa.error-required` | Cette action demande une deuxième vérification. Configurez-la maintenant : cela prend deux minutes. |
| `console.login.mfa.error-passkey-cancelled` | La configuration a été interrompue. Relancez-la, ou utilisez une application d'authentification. |
| `console.login.mfa.warning-recovery-not-saved` | Vos codes de secours n'ont pas encore été enregistrés. Téléchargez-les avant de continuer. |
| `console.login.mfa.a11y-enrolled` | Deuxième vérification configurée. |

## 4. Order

### 4.1 `plan`

| Key | Texte |
|---|---|
| `console.order.plan.title` | Choisissez votre formule |
| `console.order.plan.subtitle` | Nous facturons la capacité, pas le nombre de comptes : vos collaborateurs et vos invités sont illimités. |
| `console.order.plan.label-headcount` | Combien de personnes dans votre organisation ? |
| `console.order.plan.hint-headcount` | Nous dimensionnons sur les pics : environ 30 % de vos effectifs en réunion au même moment. Les invités extérieurs comptent, les comptes non. |
| `console.order.plan.status-recommendation` | Nous vous recommandons {plan}. Elle est prévue pour {min} à {max} personnes : environ 30 % de vos équipes en réunion en même temps. |
| `console.order.plan.status-recommendation-quote` | {count, plural, one {Aucune formule en ligne n'est prévue pour {count} personne : nous dimensionnons votre espace avec vous, sur devis.} other {Aucune formule en ligne n'est prévue pour {count} personnes : nous dimensionnons votre espace avec vous, sur devis.}} |
| `console.order.plan.action-quote` | Demander un devis |
| `console.order.plan.status-recommended` | {count, plural, one {Recommandé · {count} personne} other {Recommandé · {count} personnes}} |
| `console.order.plan.label-price-monthly-note` | {amount} en mensuel · HT · Docs inclus |
| `console.order.plan.label-ngo` | Association, ONG, éducation · −15 % |
| `console.order.plan.hint-ngo-verified` | Nous vérifions votre éligibilité avant d'émettre la facture ; la réduction y figure. |
| `console.order.plan.hint-capacity` | {count} participants simultanés |
| `console.order.plan.label-designed-for` | Conçu pour {min} à {max} personnes |
| `console.order.plan.label-price-annual` | {amount} par mois, facturé annuellement |
| `console.order.plan.label-price-monthly` | {amount} par mois sans engagement |
| `console.order.plan.label-price-per-month` | /mois HT |
| `console.order.plan.label-price-per-month-billed-annually` | /mois HT, facturé annuellement |
| `console.order.plan.label-price-annual-total` | soit {amount} HT par an |
| `console.order.plan.status-docs-included` | Docs est inclus dans la formule {plan} : rien à ajouter. |
| `console.order.plan.hint-yearly-only` | La formule {plan} est facturée annuellement uniquement. |
| `console.order.plan.action-choose` | Continuer avec {plan} |
| `console.order.plan.status-chosen` | Formule choisie |
| `console.order.plan.title-addons` | Options |
| `console.order.plan.label-addon-docs` | Docs — documents collaboratifs |
| `console.order.plan.label-billing-period` | Paiement |
| `console.order.plan.label-monthly` | Mensuel, sans engagement |
| `console.order.plan.label-annual` | Annuel · −10 % |
| `console.order.plan.action-enterprise` | Plus de {max} personnes ? Parlons-en. |
| `console.order.plan.warning-below-recommendation` | Cette formule est prévue pour {max} personnes au maximum. Au-delà de {capacity} participants simultanés, les nouvelles connexions sont refusées jusqu'à ce qu'une place se libère. |
| `console.order.plan.error-headcount-range` | Indiquez un nombre de personnes compris entre 1 et 100 000. |
| `console.order.plan.error-plan-required` | Choisissez une formule pour continuer. |
| `console.order.plan.error-plan-unavailable` | Cette formule n'est plus disponible. Choisissez-en une autre ou demandez-nous un devis. |
| `console.order.plan.empty-catalogue` | Les formules sont momentanément indisponibles. Réessayez dans quelques minutes ou écrivez-nous à {email}. |
| `console.order.plan.a11y-card-name` | {plan}, {price}, {capacity}. |

### 4.2 `contacts`

| Key | Texte |
|---|---|
| `console.order.contacts.title` | Votre organisation |
| `console.order.contacts.label-legal-name` | Raison sociale |
| `console.order.contacts.label-slug` | Identifiant souhaité |
| `console.order.contacts.hint-slug` | Votre instance sera accessible à l'adresse {preview}. Vous pourrez connecter votre propre domaine ensuite, gratuitement. |
| `console.order.contacts.hint-slug-no-domain` | Cet identifiant formera l'adresse de votre instance. Vous pourrez connecter votre propre domaine ensuite, gratuitement. |
| `console.order.contacts.label-registration` | SIREN ou numéro d'entreprise |
| `console.order.contacts.label-vat` | Numéro de TVA intracommunautaire |
| `console.order.contacts.hint-vat` | Facultatif. Sans numéro valide, la TVA française de 20 % s'applique. |
| `console.order.contacts.title-address` | Adresse de facturation |
| `console.order.contacts.label-address-line1` | Adresse |
| `console.order.contacts.label-postal-code` | Code postal |
| `console.order.contacts.label-city` | Ville |
| `console.order.contacts.label-country` | Pays |
| `console.order.contacts.label-reference` | Référence à faire figurer sur la facture |
| `console.order.contacts.hint-reference` | Par exemple votre numéro de bon de commande. |
| `console.order.contacts.title-contacts` | Contacts |
| `console.order.contacts.label-admin-email` | Administrateur |
| `console.order.contacts.label-billing-email` | Facturation |
| `console.order.contacts.label-security-email` | Sécurité et confidentialité |
| `console.order.contacts.hint-contacts` | Ces adresses reçoivent respectivement les accès, les factures et les alertes de sécurité. |
| `console.order.contacts.hint-admin-email` | Elle recevra les accès et pourra ajouter d'autres administrateurs. |
| `console.order.contacts.error-name-required` | Indiquez la raison sociale de votre organisation. |
| `console.order.contacts.error-slug-format` | L'identifiant contient de 3 à 32 caractères : lettres sans accent, chiffres et tirets. |
| `console.order.contacts.error-slug-taken` | Ce nom est déjà pris — essayez « {suggestion} ». |
| `console.order.contacts.error-registration-required` | Indiquez votre SIREN (9 chiffres) ou votre numéro d'entreprise. |
| `console.order.contacts.error-vat-format` | Ce numéro ne correspond pas au format du pays choisi. Vérifiez-le ou laissez le champ vide. |
| `console.order.contacts.error-vat-invalid` | Ce numéro de TVA n'a pas pu être vérifié. Corrigez-le, ou laissez-le vide : la TVA française sera appliquée. |
| `console.order.contacts.error-address-required` | Complétez l'adresse de facturation. |
| `console.order.contacts.error-email-format` | Cette adresse ne semble pas complète. |
| `console.order.contacts.error-reference-length` | La référence ne peut pas dépasser 60 caractères. |

### 4.3 `agreements`

| Key | Texte |
|---|---|
| `console.order.agreements.title` | Documents à accepter |
| `console.order.agreements.subtitle` | Trois documents, générés pour {organisation}. Vous pouvez les lire ici ou les télécharger avant de signer. Rien n'est facturé avant votre signature. |
| `console.order.agreements.label-cgv` | Conditions générales de vente |
| `console.order.agreements.label-dpa` | Contrat de sous-traitance (RGPD) |
| `console.order.agreements.label-dpa-annex-c` | Annexe C — liste des sous-traitants |
| `console.order.agreements.label-sla` | Engagement de service |
| `console.order.agreements.label-aup` | Charte d'usage |
| `console.order.agreements.label-version` | Version {version} |
| `console.order.agreements.action-read` | Lire |
| `console.order.agreements.action-pdf` | PDF |
| `console.order.agreements.label-acceptance` | J'ai lu les CGV et le DPA et je les accepte au nom de {organisation}. |
| `console.order.agreements.label-signatory` | Signataire : {person} · {email} |
| `console.order.agreements.label-callback` | Je souhaite être rappelée avant la mise en service (30 min, gratuit). |
| `console.order.agreements.action-submit` | Signer et recevoir la facture |
| `console.order.agreements.error-acceptance-required` | Cochez la case d'acceptation pour valider la commande. |
| `console.order.agreements.error-document-unavailable` | Ce document n'a pas pu s'afficher. Téléchargez-le en PDF, ou réessayez. |
| `console.order.agreements.error-version-changed` | Une nouvelle version d'un document a été publiée depuis l'ouverture de cette page. Rechargez la liste avant d'accepter. |
| `console.order.agreements.error-slug-taken` | Cette adresse vient d'être prise. Revenez à l'étape précédente pour en choisir une autre. |
| `console.order.agreements.error-dpa-changed` | Le contrat de sous-traitance a été mis à jour. Relisez-le, puis validez de nouveau. |
| `console.order.agreements.action-reload-documents` | Recharger les documents |
| `console.order.agreements.a11y-toc` | Sommaire du document |
| `console.order.agreements.a11y-progress` | Progression de lecture |

### 4.4 `confirmation`

| Key | Texte |
|---|---|
| `console.order.confirmation.title` | Merci, {firstName}. Votre instance se prépare. |
| `console.order.confirmation.subtitle` | Nous vous écrivons à chaque étape. |
| `console.order.confirmation.status-eta` | sous un jour ouvré |
| `console.order.confirmation.label-invoice` | Facture {number} |
| `console.order.confirmation.action-download-invoice` | Télécharger la facture |
| `console.order.confirmation.action-pay` | Payer en ligne |
| `console.order.confirmation.hint-transfer` | Vous pouvez aussi régler par virement : les coordonnées figurent sur la facture. |
| `console.order.confirmation.title-next-steps` | Pendant ce temps |
| `console.order.confirmation.action-prepare-people` | Préparer la liste de vos collaborateurs |
| `console.order.confirmation.action-prepare-domain` | Réserver votre adresse |
| `console.order.confirmation.action-go-status` | Aller à l'état de mon espace |
| `console.order.confirmation.action-create-workspace` | Créer votre espace de travail |
| `console.order.confirmation.error-invoice-deferred` | Votre commande est enregistrée. La facture est en cours de préparation et vous parviendra par e-mail. |
| `console.order.confirmation.error-payment-link` | Le paiement en ligne est momentanément indisponible. Réglez par virement avec les coordonnées de la facture, ou réessayez. |

### 4.5 `summary` et divers

| Key | Texte |
|---|---|
| `console.order.summary.title` | Votre commande |
| `console.order.summary.label-total-monthly` | Total mensuel |
| `console.order.summary.label-total-annual` | Soit {amount} par an hors taxes |
| `console.order.summary.label-vat` | TVA {rate} % |
| `console.order.summary.label-billed-annually` | Facturé annuellement |
| `console.order._.error-role` | Seul le propriétaire peut passer commande. Demandez à {owner}. |
| `console.order._.error-role-generic` | Seul le propriétaire peut passer commande. Demandez à un⋅e administrateur⋅trice de votre organisation. |
| `console.order._.error-owner-role` | Seul le propriétaire de l’organisation peut préparer cette commande et générer son DPA. |
| `console.order._.error-owner-unavailable` | Nous n’avons pas pu vérifier vos droits pour cette commande. Réessayez avant de poursuivre. |
| `console.order._.error-outcome-held` | Une commande pourrait déjà avoir été envoyée. Écrivez-nous à {email} avant d’en créer une autre. |
| `console.order._.error-order-exists` | Une commande existe déjà pour cette organisation. Contactez-nous à {email}. |
| `console.order._.error-draft-storage` | Votre brouillon reste sur cet écran, mais nous n’avons pas pu l’enregistrer dans ce navigateur. |
| `console.order._.error-draft-refused` | Ce brouillon ne peut pas être repris. Aucun de ses champs n’a été restauré. |
| `console.order._.status-submission-held` | L’envoi des commandes est temporairement suspendu. Vous pouvez préparer votre brouillon. |
| `console.order._.banner-draft-resumed` | Nous avons repris votre commande en cours. |
| `console.order._.action-restart` | Recommencer |
| `console.order._.title` | Commander votre instance |
| `console.order._.subtitle` | Dix minutes. Votre instance est en ligne sous un jour ouvré. |
| `console.order._.label-step-plan` | Pack |
| `console.order._.label-step-contacts` | Organisation |
| `console.order._.label-step-agreements` | Contrat |
| `console.order._.label-step-confirmation` | Confirmation |
| `console.order._.a11y-steps` | Étapes de la commande |
| `console.order._.a11y-step-announcement` | Étape {step} sur {total} : {label}. |
| `console.order.quote.title` | Parlons de votre projet |
| `console.order.quote.subtitle` | Au-delà de {max} personnes, nous dimensionnons votre espace avec vous. |
| `console.order.quote.subtitle-no-count` | Au-delà de nos formules en ligne, nous dimensionnons votre espace avec vous. |
| `console.order.quote.label-headcount` | Combien de personnes dans votre organisation ? |
| `console.order.quote.label-country` | Pays |
| `console.order.quote.label-needs` | Décrivez votre besoin |
| `console.order.quote.label-contact-email` | Votre adresse e-mail |
| `console.order.quote.error-headcount-range` | Indiquez un nombre de personnes. |
| `console.order.quote.error-country-required` | Indiquez votre pays. |
| `console.order.quote.error-needs-required` | Décrivez votre besoin en quelques mots. |
| `console.order.quote.error-email-format` | Cette adresse ne semble pas complète. |
| `console.order.quote.action-submit` | Envoyer ma demande |
| `console.order.quote.status-submitted` | Demande envoyée. Nous vous répondons sous {hours} heures ouvrées. |

## 5. Home

The Accueil dashboard (`08-home.md`). Three of its elements — the thirty-day availability figure,
the backup line and the planned applications — depend on fields the Core API contract does not
carry yet; their keys exist so the screen can say what it is waiting for, never so it can invent
a number.

| Key | Texte |
|---|---|
| `console.home.overview.title` | Bonjour {firstName} |
| `console.home.overview.subtitle` | {date} · tout fonctionne |
| `console.home.overview.subtitle-incident` | {date} · incident en cours |
| `console.home.overview.subtitle-maintenance` | {date} · maintenance en cours |
| `console.home.overview.action-invite` | Inviter des personnes |
| `console.home.overview.label-capacity` | Capacité · maintenant |
| `console.home.overview.hint-capacity` | participants simultanés · alerte à {threshold} % |
| `console.home.overview.status-capacity` | {used} sur {limit} |
| `console.home.overview.status-capacity-near-limit` | Proche de la limite |
| `console.home.overview.status-capacity-at-limit` | Limite atteinte · dernier refus à {time} |
| `console.home.overview.action-see-plans` | Voir les formules |
| `console.home.overview.label-next-invoice` | Prochaine facture |
| `console.home.overview.hint-next-invoice` | HT / mois · {cycle} · prélèvement le {date} |
| `console.home.overview.action-see-invoices` | Factures |
| `console.home.overview.label-availability` | Disponibilité 30 jours |
| `console.home.overview.status-availability-met` | Engagement 99,5 % tenu |
| `console.home.overview.status-availability-measuring` | Mesure en cours. L'écran Applications montre l'état de chaque service. |
| `console.home.overview.action-see-status` | Voir les applications |
| `console.home.overview.status-pending-invitations` | {count, plural, one {{count} invitation attend depuis plus de 3 jours.} other {{count} invitations attendent depuis plus de 3 jours.}} |
| `console.home.overview.status-pending-invitations-partial` | Au moins {count} invitations attendent depuis plus de 3 jours. |
| `console.home.overview.action-resend-invitations` | Relancer |
| `console.home.overview.toast-invitations-resent` | {count, plural, one {{count} invitation renvoyée} other {{count} invitations renvoyées}} |
| `console.home.overview.error-resend-partial` | {sent} invitations renvoyées, {failed} n'ont pas abouti. Réessayez pour celles-ci uniquement. |
| `console.home.overview.error-invitations-unavailable` | Les invitations en attente n'ont pas pu être lues. Le reste de la page est à jour. |
| `console.home.overview.title-apps` | Applications |
| `console.home.overview.hint-backup` | Sauvegarde cette nuit {time} · restauration testée le {date} |
| `console.home.overview.status-app-planned` | Inclus · {quarter} |
| `console.home.overview.action-open-app` | Ouvrir {app} |
| `console.home.overview.title-contract` | Votre contrat |
| `console.home.overview.label-commitment` | Engagement jusqu'au {date} |
| `console.home.overview.label-dpa-version` | DPA version {version} |
| `console.home.overview.action-read-contract` | Lire |
| `console.home.overview.title-support` | Nous vous répondons sous {hours} heures ouvrées |
| `console.home.overview.hint-support` | L'Aide vous indique quoi préciser dans votre message. |
| `console.home.overview.action-support` | Écrire au support |
| `console.home.overview.empty-title` | Aucune instance pour l'instant |
| `console.home.overview.empty-body` | Votre organisation n'a pas encore d'instance. La commande prend une dizaine de minutes. |
| `console.home.overview.empty-title-member` | Votre espace n'est pas encore prêt |
| `console.home.overview.empty-body-member` | Un propriétaire ou un administrateur de votre organisation doit d'abord le mettre en place. Vous n'avez rien à faire pour l'instant. |
| `console.home.overview.empty-body-unbilled` | Le propriétaire de votre organisation crée l’espace. Vous n’avez rien à faire pour l’instant. |
| `console.home.overview.action-order` | Commander |
| `console.home.create.title` | Créez votre espace |
| `console.home.create.body` | Choisissez le nom et l’adresse de l’espace de votre organisation. Vous pourrez y inviter vos collègues dès sa création. |
| `console.home.create.label-name` | Nom de l’espace |
| `console.home.create.error-name-empty` | Donnez un nom à votre espace. |
| `console.home.create.error-name-too-long` | Le nom compte 200 caractères au maximum. |
| `console.home.create.error-name-characters` | Le nom contient un caractère non autorisé. |
| `console.home.create.label-address` | Adresse |
| `console.home.create.action-edit-address` | Modifier |
| `console.home.create.hint-address-final` | L’adresse est définitive. |
| `console.home.create.hint-address-rule` | De 3 à 32 caractères : lettres minuscules sans accent, chiffres et tirets, sans tiret au début ni à la fin. |
| `console.home.create.status-address-checking` | Vérification de l’adresse… |
| `console.home.create.status-address-free` | Cette adresse est libre. |
| `console.home.create.error-address-invalid` | Cette adresse ne suit pas la règle ci-dessous. |
| `console.home.create.error-address-taken` | Cette adresse est déjà prise. |
| `console.home.create.error-address-reserved` | Cette adresse est réservée. |
| `console.home.create.label-suggestions` | Adresses libres : |
| `console.home.create.a11y-use-suggestion` | Utiliser l’adresse {slug} |
| `console.home.create.a11y-address-suggestions` | Adresses libres proposées : {slugs}. |
| `console.home.create.label-documents` | Documents acceptés en créant l’espace : |
| `console.home.create.label-document` | {title}, version {version} |
| `console.home.create.action-create` | Créer l’espace — j’accepte les CGV et le DPA |
| `console.home.create.action-creating` | Création de l’espace… |
| `console.home.create.error-documents-unavailable` | Les conditions de service ne sont pas disponibles pour le moment. Réessayez dans quelques minutes. |
| `console.home.create.error-documents-changed` | Les conditions ont été mises à jour. Lisez les nouvelles versions ci-dessous, puis créez l’espace. |
| `console.home.create.error-unavailable` | La création d’espaces est momentanément indisponible. Réessayez dans quelques minutes. |
| `console.home.create.error-not-ready` | Votre organisation n’est pas encore prête pour créer un espace. Réessayez dans quelques minutes. |
| `console.home.create.error-failed` | L’espace n’a pas pu être créé. Réessayez : un seul espace sera créé. |
| `console.home.create.error-not-shown` | Votre espace est créé, mais cette page n’a pas pu se mettre à jour. Rechargez la page. |
| `console.home.create.self-serve-subtitle` | Démarrez gratuitement sans carte bancaire jusqu’à 5 membres, avec salons de discussion, appels et documents prêts en quelques secondes. |
| `console.home.create.sovereign-subtitle` | Configurez l’organisation qui portera votre instance souveraine dédiée sur infrastructure isolée, puis choisissez votre capacité. |
| `console.home.create.label-plan` | Formule d’hébergement |
| `console.home.create.plan-freemium` | Espace gratuit sans carte (jusqu’à 5 membres) |
| `console.home.create.plan-sovereign` | Instance souveraine dédiée |
| `console.home.create.hint-org-slug-rule` | De 5 à 20 caractères : lettres minuscules sans accent, chiffres et tirets, sans tiret au début ni à la fin. |
| `console.home.create.action-create-free` | Créer mon espace gratuit |
| `console.home.create.action-continue-sovereign` | Continuer vers la configuration dédiée |
| `console.home.create.error-rate-limit` | Vous avez atteint la limite de 3 espaces gratuits actifs. Passez un espace existant sur une offre payante pour continuer. |
| `console.home.overview.error-discovery-unavailable` | Impossible de vérifier si votre organisation possède déjà une instance. Réessayez avant de commander. |
| `console.home.overview.error-summary-unavailable` | Impossible d'actualiser ces chiffres. Les valeurs affichées datent de {time}. |
| `console.home.overview.error-invoice-unavailable` | Le montant de votre prochaine facture n'a pas pu être lu. Ouvrez Facturation pour le détail. |
| `console.home.overview.a11y-capacity` | {used} personnes en réunion en même temps sur {limit} possibles. |
| `console.home.overview.label-billing-period-monthly` | mensuel |
| `console.home.overview.label-billing-period-yearly` | annuel |
| `console.home.overview.action-prepare-domain` | Préparer votre domaine |
| `console.home.overview.a11y-apps-table` | Vos applications |
| `console.home.overview.label-app-column-name` | Application |
| `console.home.overview.label-app-column-address` | Adresse |
| `console.home.overview.label-app-column-status` | Statut |
| `console.home.overview.a11y-app-actions` | Actions |
| `console.home.overview.status-app-live` | En ligne |
| `console.home.overview.status-app-pending` | Installation en cours |
| `console.home.overview.status-app-degraded` | Perturbé |
| `console.home.overview.status-app-unavailable` | Interrompu |
| `console.home.overview.status-app-maintenance` | Maintenance |
| `console.home.overview.status-app-unknown` | État inconnu |
| `console.home.overview.status-invoice-overdue` | Facture en retard de {amount}. Réglez-la depuis Facturation. |

## 6. Applications

| Key | Texte |
|---|---|
| `console.status.overview.title-provisioning` | Votre espace est en cours d'installation |
| `console.status.overview.subtitle-provisioning` | Prêt sous un jour ouvré. Nous vous écrivons dès que c'est fait. |
| `console.status.overview.status-step-order` | Commande enregistrée |
| `console.status.overview.status-step-server` | Serveur réservé à Paris |
| `console.status.overview.status-step-apps` | Installation des applications |
| `console.status.overview.status-step-addresses` | Adresses et certificats |
| `console.status.overview.status-step-accounts` | Comptes et connexion |
| `console.status.overview.status-step-backups` | Sauvegardes et surveillance |
| `console.status.overview.status-done` | Terminé |
| `console.status.overview.status-running` | En cours |
| `console.status.overview.status-pending` | À venir |
| `console.status.overview.status-failed` | Échec |
| `console.status.overview.status-skipped` | Ignorée |
| `console.status.overview.a11y-progress` | Étape {index} sur {total} terminée : {step}. |
| `console.status.overview.title-live` | {organisation} |
| `console.status.overview.subtitle-live` | Vos adresses, l'état de chaque service et les mises à jour. |
| `console.status.overview.status-all-operational` | Tout fonctionne |
| `console.status.overview.status-degraded` | {component} perturbé |
| `console.status.overview.status-stale` | Nous ne recevons plus d'informations |
| `console.status.overview.status-updated` | Mis à jour il y a {duration} |
| `console.status.overview.title-apps` | Vos applications |
| `console.status.overview.label-app-visio` | Visio |
| `console.status.overview.label-app-docs` | Docs |
| `console.status.overview.label-app-login` | Connexion |
| `console.status.overview.action-open-app` | Ouvrir {app} |
| `console.status.overview.label-app-fallback` | Secours |
| `console.status.overview.label-docs-export` | Export DOCX/PDF : sur devis |
| `console.status.overview.title-capacity` | Capacité |
| `console.status.overview.status-capacity-not-measured` | Pas encore mesurée. Aucun chiffre n’est affiché avant la première mesure. |
| `console.status.overview.status-capacity` | {used} personnes en réunion en même temps, sur {limit} possibles. |
| `console.status.overview.status-capacity-near-limit` | Proche de la limite |
| `console.status.overview.status-capacity-at-limit` | Limite atteinte · dernier refus à {time} |
| `console.status.overview.label-capacity-peak` | Pointe des sept derniers jours : {peak}. |
| `console.status.overview.warning-capacity-near-limit` | Vous approchez de la limite. Au-delà de {limit} personnes en même temps, les nouvelles connexions sont refusées jusqu'à ce qu'une place se libère. |
| `console.status.overview.error-capacity-reached` | La limite de {limit} personnes en même temps est atteinte : les nouvelles connexions sont refusées. Une formule supérieure augmente cette limite. |
| `console.status.overview.action-see-plans` | Voir les formules |
| `console.status.overview.action-talk-to-us` | Nous en parler |
| `console.status.overview.title-components` | État du service |
| `console.status.overview.label-component-web` | Site web |
| `console.status.overview.label-component-calls` | Appels vidéo |
| `console.status.overview.label-component-console` | Console |
| `console.status.overview.label-component-documents` | Documents |
| `console.status.overview.label-component-identity` | Connexion |
| `console.status.overview.label-component-mail` | E-mails |
| `console.status.overview.status-component-operational` | Opérationnel |
| `console.status.overview.status-component-degraded` | Perturbé |
| `console.status.overview.status-component-down` | Interrompu |
| `console.status.overview.status-component-maintenance` | Maintenance |
| `console.status.overview.status-component-unknown` | État inconnu |
| `console.status.overview.status-component-checking` | Vérification… |
| `console.status.overview.action-history` | Historique sur sept jours |
| `console.status.overview.title-plan` | Votre formule |
| `console.status.overview.label-plan-pack` | Pack |
| `console.status.overview.label-plan-tier` | Palier de capacité |
| `console.status.overview.label-next-invoice` | Prochaine facture : {date} |
| `console.status.overview.action-see-invoices` | Voir mes factures |
| `console.status.overview.title-maintenance` | Prochaine maintenance |
| `console.status.overview.status-maintenance` | {date} à {time}, environ {minutes} minutes. Les appels en cours ne sont pas coupés. |
| `console.status.overview.title-no-tenant` | Pas encore d'instance |
| `console.status.overview.empty-no-tenant` | Aucun espace n'est encore associé à votre organisation. |
| `console.status.overview.action-order` | Commander |
| `console.status.overview.error-summary-unavailable` | Impossible d'actualiser l'état de votre espace. Les informations affichées datent de {time}. |
| `console.status.overview.error-heartbeat-stale` | Nous ne recevons plus d'informations de votre espace depuis {duration}. Vos applications peuvent fonctionner normalement. Écrivez-nous à {email} pour que nous vérifiions. |
| `console.status.overview.error-step-failed` | Une étape de l'installation n'a pas abouti. Écrivez-nous à {email} pour que nous la reprenions avec vous. |
| `console.status.overview.error-state-conflict` | Cette action n'est pas possible tant que votre espace est dans l'état « {status} ». {next} |
| `console.status.overview.error-provisioning-late` | L'installation prend plus de temps que prévu. Écrivez-nous à {email}, nous vous dirons où nous en sommes. |
| `console.status.incident.title` | {component} perturbé |
| `console.status.incident.label-since` | Depuis {time} |
| `console.status.incident.label-next-update` | Prochaine mise à jour à {time} |
| `console.status.incident.title-impact` | Ce que vous constatez |
| `console.status.incident.title-actions` | Ce que nous faisons |
| `console.status.incident.empty-updates` | Nous mettons cette page à jour dès que nous en savons plus. |
| `console.status.incident.action-open-ticket` | Ouvrir un ticket |
| `console.status.incident.error-unavailable` | Le détail de l'incident n'est pas disponible pour le moment. Réessayez dans quelques minutes. |
| `console.status.incident.body-impact-generic` | Nous suivons la situation et publierons le détail dès qu'il est disponible. |
| `console.status.incident.body-update-generic` | Mise à jour en cours. |
| `console.status.history.title` | Sept derniers jours |
| `console.status.history.hint-schedule` | Mises à jour le mardi soir, annoncées 48 h avant. Les appels en cours ne sont jamais coupés. |
| `console.status.history.label-degraded-minutes` | {minutes} minutes de perturbation |
| `console.status.history.empty-day` | Données indisponibles |

## 7. People

### 7.1 `list`

| Key | Texte |
|---|---|
| `console.people.list.title` | Personnes |
| `console.people.list.subtitle` | {members} membres · Administration : {admins} · {invitations} invitations en attente |
| `console.people.list.label-tab-members` | Membres |
| `console.people.list.label-tab-invitations` | Invitations |
| `console.people.list.label-tab-on-site` | Accès sur site |
| `console.people.list.placeholder-search` | Rechercher un nom ou un e-mail |
| `console.people.list.placeholder-search-name` | Rechercher un nom |
| `console.people.list.label-unnamed` | Personne sans nom affiché |
| `console.people.list.sr-no-email` | Aucune adresse e-mail |
| `console.people.list.label-filter-role` | Rôle |
| `console.people.list.label-filter-all` | Toutes |
| `console.people.list.label-filter-admins` | Admins |
| `console.people.list.label-filter-pending` | En attente |
| `console.people.list.action-invite` | Inviter |
| `console.people.list.action-invite-email` | Inviter par e-mail |
| `console.people.list.action-invite-import` | Importer un CSV |
| `console.people.list.action-invite-on-site` | Créer un accès sur site |
| `console.people.list.label-column-name` | Nom |
| `console.people.list.label-column-email` | E-mail |
| `console.people.list.label-column-role` | Rôle |
| `console.people.list.label-column-last-sign-in` | Dernière connexion |
| `console.people.list.status-role-owner` | Propriétaire |
| `console.people.list.status-role-admin` | Administrateur |
| `console.people.list.status-role-billing` | Facturation |
| `console.people.list.status-role-member` | Membre |
| `console.people.list.status-never-signed-in` | Jamais connecté |
| `console.people.list.status-on-site` | Accès sur site |
| `console.people.list.status-active` | Active |
| `console.people.list.status-invited` | En attente |
| `console.people.list.status-expired` | Invitation expirée |
| `console.people.list.status-suspended` | Suspendu |
| `console.people.list.status-removed` | Retiré |
| `console.people.list.a11y-row-actions` | Actions pour {person} |
| `console.people.list.action-make-owner` | Rendre propriétaire |
| `console.people.list.action-make-admin` | Rendre administrateur |
| `console.people.list.action-make-billing` | Donner accès à la facturation |
| `console.people.list.action-make-member` | Rendre membre |
| `console.people.list.label-column-actions` | Actions |
| `console.people.list.label-column-expires` | Expire le |
| `console.people.list.empty-invitations` | Aucune invitation en attente. |
| `console.people.list.empty-title` | Personne pour l'instant |
| `console.people.list.empty-body` | Invitez vos collègues par e-mail ou importez un fichier CSV. Ils recevront un lien pour activer leur compte. |
| `console.people.list.empty-body-email` | Invitez vos collègues par e-mail. Ils recevront un lien pour activer leur compte. |
| `console.people.list.empty-search` | Aucune personne ne correspond à « {query} ». |
| `console.people.list.action-clear-search` | Effacer la recherche |
| `console.people.list.error-load-failed` | Impossible de charger la liste. Réessayez. |
| `console.people.list.title-federation-nudge` | Laissez vos comptes existants se connecter |
| `console.people.list.hint-federation-nudge` | Plus rien à inviter : vos collègues arrivent avec leur identifiant habituel, et quelqu'un qui quitte l'entreprise perd l'accès en même temps. |
| `console.people.list.hint-federated` | Les comptes arrivent de {provider}. Inviter reste possible pour les personnes extérieures. |

### 7.2 `invite`

| Key | Texte |
|---|---|
| `console.people.invite.title` | Inviter des personnes |
| `console.people.invite.label-emails` | Adresses e-mail, une par ligne |
| `console.people.invite.hint-emails` | Séparez-les par une virgule, un point-virgule ou un retour à la ligne. Vous pouvez coller une colonne depuis un tableur. |
| `console.people.invite.hint-validity` | Elles recevront une invitation valable 14 jours. |
| `console.people.invite.status-counts` | {valid} adresses reconnues · {duplicates} en double · {invalid} invalides |
| `console.people.invite.hint-duplicates` | {count} adresses en double ont été regroupées. |
| `console.people.invite.a11y-remove-address` | Retirer {address} |
| `console.people.invite.label-role` | Rôle |
| `console.people.invite.label-role-member` | Membre — peut participer aux réunions et aux documents |
| `console.people.invite.label-role-admin` | Administrateur — peut inviter et retirer, sans accès à la facturation |
| `console.people.invite.label-role-billing` | Facturation — peut consulter et payer, sans gérer les accès |
| `console.people.invite.label-message` | Message d'accompagnement |
| `console.people.invite.action-send` | {count, plural, one {Envoyer {count} invitation} other {Envoyer {count} invitations}} |
| `console.people.invite.toast-sent` | {count, plural, one {{count} invitation envoyée} other {{count} invitations envoyées}} |
| `console.people.invite.title-partial` | {sent} invitations envoyées, {failed} n'ont pas abouti |
| `console.people.invite.action-retry-failed` | {count, plural, one {Réessayer l'adresse en échec} other {Réessayer les {count} adresses en échec}} |
| `console.people.invite.error-emails-required` | Saisissez au moins une adresse e-mail. |
| `console.people.invite.error-address-invalid` | Adresse invalide |
| `console.people.invite.error-too-many` | Vous pouvez inviter 200 personnes à la fois. Envoyez-les en plusieurs fois, ou importez un fichier. |
| `console.people.invite.error-too-many-batches` | Vous pouvez inviter 200 personnes à la fois. Envoyez-les en plusieurs fois. |
| `console.people.invite.error-message-length` | Le message ne peut pas dépasser 500 caractères. |
| `console.people.invite.error-already-member` | Déjà membre de votre organisation |
| `console.people.invite.error-already-invited` | Invitation déjà envoyée. Vous pouvez la renvoyer depuis l'onglet Invitations. |
| `console.people.invite.error-mailbox-unreachable` | Cette boîte aux lettres n'existe pas. Vérifiez l'adresse, ou créez un accès sur site. |
| `console.people.invite.error-seat-limit` | Cette invitation n'a pas pu être créée. Écrivez-nous à {email}. |
| `console.people.invite.error-freemium-seat-limit` | Votre espace gratuit a atteint la limite de 5 membres. Passez à une formule supérieure pour inviter toute votre équipe. |
| `console.people.invite.action-upgrade-plan` | Passer à l’offre supérieure |
| `console.people.invite.error-send-failed` | Aucune invitation n'a été envoyée. Vos adresses sont conservées : réessayez. |
| `console.people.invite.error-send-unconfirmed` | Le résultat de l'envoi n'a pas pu être confirmé. Pour réessayer le même envoi, utilisez ses adresses et son rôle d'origine. Les champs actuels peuvent avoir été modifiés. |
| `console.people.invite.error-send-refused` | Cette demande d'invitation a été refusée. Vérifiez les informations ou contactez l'assistance. |
| `console.people.invite.error-result-finalization` | Le résultat de cet envoi est confirmé, mais l'écran n'a pas pu être finalisé. Vérifiez les invitations avant un nouvel envoi. |

### 7.3 `import`

| Key | Texte |
|---|---|
| `console.people.import.title` | Importer une liste |
| `console.people.import.label-drop` | Déposez votre fichier ici, ou parcourez vos dossiers |
| `console.people.import.hint-formats` | CSV · 5 000 lignes maximum · 2 Mo |
| `console.people.import.hint-columns` | Votre fichier doit contenir une colonne d'adresses e-mail. Les colonnes prénom, nom et rôle sont facultatives. |
| `console.people.import.hint-raw-deleted` | Le fichier est supprimé par le serveur dès qu'il est lu. |
| `console.people.import.hint-staging-expiry` | Les lignes encore en échec seront supprimées au plus tard le {date}. |
| `console.people.import.action-template` | Télécharger un modèle |
| `console.people.import.title-mapping` | Nous avons trouvé {rows} lignes. |
| `console.people.import.label-column-file` | Colonne du fichier |
| `console.people.import.label-column-field` | Champ |
| `console.people.import.label-field-ignore` | Ignorer |
| `console.people.import.status-ready` | {count} prêtes à être invitées |
| `console.people.import.status-already-member` | {count} déjà membres — elles seront ignorées |
| `console.people.import.status-duplicate` | {count} adresses en double dans le fichier — une seule sera conservée |
| `console.people.import.status-invalid` | {count} adresses illisibles |
| `console.people.import.action-detail` | Voir le détail ligne par ligne |
| `console.people.import.action-execute` | {count, plural, one {Inviter {count} personne} other {Inviter {count} personnes}} |
| `console.people.import.status-sending` | Envoi en cours… {done} sur {total} |
| `console.people.import.title-result` | {sent} invitations envoyées |
| `console.people.import.title-failures` | {count} n'ont pas pu être envoyées : |
| `console.people.import.label-line` | ligne {line} |
| `console.people.import.action-retry-failed` | Réessayer les {count} lignes en échec |
| `console.people.import.action-download-failures` | Télécharger les lignes en échec |
| `console.people.import.error-file-type` | Ce format n'est pas accepté. Utilisez un fichier CSV. |
| `console.people.import.error-file-too-large` | Le fichier dépasse la limite de 2 Mo ou de 5 000 lignes. Découpez-le en plusieurs fichiers. |
| `console.people.import.error-role-not-allowed` | Ce rôle ne peut pas être attribué depuis ce fichier. Choisissez membre, administrateur ou facturation selon vos droits. |
| `console.people.import.error-email-column-required` | Indiquez quelle colonne contient les adresses e-mail. |
| `console.people.import.error-parse-failed` | La lecture du fichier s'est arrêtée à la ligne {line}. Vérifiez cette ligne, ou repartez du modèle. |
| `console.people.import.empty-no-usable-rows` | Aucune adresse exploitable n'a été trouvée dans ce fichier. |
| `console.people.import.label-field-email` | E-mail |
| `console.people.import.label-field-given-name` | Prénom |
| `console.people.import.label-field-family-name` | Nom |
| `console.people.import.label-field-role` | Rôle |
| `console.people.import.a11y-field-for-column` | Champ pour la colonne {column} |
| `console.people.import.label-column-number` | Colonne {number} |
| `console.people.import.label-sample` | Exemple : {sample} |
| `console.people.import.label-mapping-caption` | Correspondance entre les colonnes du fichier et les champs |
| `console.people.import.label-default-role` | Rôle attribué |
| `console.people.import.status-already-invited` | {count} déjà invitées — elles seront ignorées |
| `console.people.import.hint-preview-expiry` | Cette liste est conservée jusqu'au {date} au plus tard, le temps de l'importer. |
| `console.people.import.label-failures-caption` | Lignes en échec |
| `console.people.import.label-column-line` | Ligne |
| `console.people.import.label-column-reason` | Motif |
| `console.people.import.body-completed` | Les personnes invitées apparaissent dans l'onglet Invitations jusqu'à ce qu'elles activent leur compte. |
| `console.people.import.action-view-invitations` | Voir les invitations |
| `console.people.import.error-parse-failed-unknown-line` | Ce fichier n'a pas pu être lu. Vérifiez qu'il s'agit bien d'un fichier CSV, ou repartez du modèle. |
| `console.people.import.error-upload-failed` | Le fichier n'a pas pu être envoyé. Vérifiez votre connexion, puis déposez-le à nouveau. |
| `console.people.import.error-execute-failed` | Aucune invitation n'a été envoyée. Votre liste est conservée : réessayez. |
| `console.people.import.label-template-filename` | modele-import.csv |
| `console.people.import.label-failures-filename` | lignes-en-echec.csv |

### 7.4 `on-site`

| Key | Texte |
|---|---|
| `console.people.on-site.title` | Accès sur site |
| `console.people.on-site.subtitle` | Pour les personnes sans adresse e-mail professionnelle. |
| `console.people.on-site.title-how` | Comment ça marche |
| `console.people.on-site.hint-step1` | Vous créez des places, par exemple douze. |
| `console.people.on-site.hint-step2` | Vous imprimez la feuille et vous l'affichez. |
| `console.people.on-site.hint-step3` | Chaque personne scanne le code avec son téléphone et enregistre son empreinte ou son visage. Une place par personne. |
| `console.people.on-site.hint-step4` | Le code expire à la date et à l'heure imprimées sur la feuille. |
| `console.people.on-site.title-qr` | Enrôlement par QR code |
| `console.people.on-site.hint-qr` | Générez un jeton à usage unique, valable jusqu'à l'heure imprimée sur la feuille. La personne le scanne, choisit son mot de passe et active une clé d'accès. |
| `console.people.on-site.label-count` | Combien de places ? |
| `console.people.on-site.action-create` | {count, plural, one {Créer {count} place} other {Créer {count} places}} |
| `console.people.on-site.title-active` | Feuilles actives |
| `console.people.on-site.status-sheet` | {count} places · {used} utilisées · expire le {date} à {time} |
| `console.people.on-site.action-print` | Imprimer |
| `console.people.on-site.action-show-code` | Voir le code |
| `console.people.on-site.action-deactivate` | Désactiver |
| `console.people.on-site.confirm-deactivate-title` | Désactiver cette feuille ? |
| `console.people.on-site.confirm-deactivate-body` | Les {remaining} places non utilisées ne pourront plus être réclamées. Les personnes déjà enregistrées gardent leur accès. |
| `console.people.on-site.title-sheet` | Rejoignez la visio de {organisation} |
| `console.people.on-site.hint-sheet-manual` | Ou saisissez : {url}, code {code} |
| `console.people.on-site.hint-sheet-validity` | Valable jusqu'au {date} à {time}. Une place par personne. |
| `console.people.on-site.error-count-range` | Indiquez un nombre de places compris entre 1 et 200. |
| `console.people.on-site.error-token-expired` | Cette feuille a expiré. Créez-en une nouvelle. |
| `console.people.on-site.error-qr-unavailable` | Le code à scanner n'a pas pu s'afficher. Le code à saisir ci-dessous fonctionne et peut être imprimé. |
| `console.people.on-site.empty-body` | Aucune feuille active. Créez des places pour permettre à vos équipes de s'enregistrer sur place. |
| `console.people.on-site.label-code` | Code à saisir |
| `console.people.on-site.label-address` | Adresse |
| `console.people.on-site.a11y-qr` | Code QR à scanner. Code à saisir : {code} |
| `console.people.on-site.status-qr-unavailable` | Image indisponible |
| `console.people.on-site.hint-code-once` | Le code d'une feuille ne s'affiche qu'au moment de sa création. Pour réimprimer une autre feuille, désactivez-la et créez-en une nouvelle. |

### 7.5 `members`

| Key | Texte |
|---|---|
| `console.people.members.title` | {person} |
| `console.people.members.label-role` | Rôle |
| `console.people.members.label-state` | État |
| `console.people.members.label-joined` | Rejoint le {date} |
| `console.people.members.label-last-sign-in` | Dernière connexion {duration} |
| `console.people.members.action-remove` | Retirer de l'organisation |
| `console.people.members.action-resend` | Renvoyer l'invitation |
| `console.people.members.action-revoke` | Annuler l'invitation |
| `console.people.members.confirm-remove-title` | Retirer {person} ? |
| `console.people.members.confirm-remove-body` | {person} ne pourra plus utiliser la console de votre organisation. Son accès à Visio et à Docs n'est pas encore coupé : si vous devez le couper maintenant, écrivez-nous à {email}. Ses documents restent dans l'espace de l'organisation. |
| `console.people.members.action-confirm-remove` | Retirer {person} |
| `console.people.members.confirm-owner-title` | Nommer {person} propriétaire ? |
| `console.people.members.confirm-owner-body` | Cette personne pourra gérer la facturation, les rôles et la suppression de l'organisation. |
| `console.people.members.action-confirm-owner` | Nommer propriétaire |
| `console.people.members.toast-removed` | {person} a été retirée. |
| `console.people.members.status-role-saved-refreshing` | Le changement de rôle a été enregistré.{refreshing} |
| `console.people.members.status-role-saved-refresh-failed` | Le changement de rôle a été enregistré, mais la fiche n'a pas pu être actualisée. Actualisez-la avant toute autre modification. |
| `console.people.members.status-role-unconfirmed` | Le résultat du changement de rôle n'a pas pu être confirmé. Actualisez la fiche avant de réessayer. |
| `console.people.members.action-refresh-member` | Actualiser la fiche |
| `console.people.members.label-last-known-role` | Dernier rôle connu |
| `console.people.members.toast-role-changed` | {person} est maintenant {role}. |
| `console.people.members.action-suspend` | Suspendre dans la console |
| `console.people.members.action-reactivate` | Réactiver dans la console |
| `console.people.members.confirm-suspend-title` | Suspendre {person} dans la console ? |
| `console.people.members.confirm-suspend-body` | {person} ne pourra plus utiliser la console de votre organisation jusqu'à sa réactivation. Son accès à Visio et à Docs n'est pas encore coupé : si vous devez le couper maintenant, écrivez-nous à {email}. |
| `console.people.members.action-confirm-suspend` | Suspendre {person} |
| `console.people.members.toast-suspended` | Suspension de {person} enregistrée. |
| `console.people.members.toast-reactivated` | Réactivation de {person} enregistrée. |
| `console.people.members.error-state-change-failed` | La suspension n'a pas pu être modifiée. Réessayez. |
| `console.people.members.error-changed-meanwhile` | Cette personne vient d'être modifiée par quelqu'un d'autre. Vérifiez sa fiche, puis réessayez. |
| `console.people.members.error-forbidden` | Cette modification n'est pas possible pour le moment. Si cela vous semble anormal, écrivez-nous à {email}. |
| `console.people.members.toast-resent` | Invitation renvoyée à {person}. |
| `console.people.members.error-resend-gone` | Cette invitation a expiré ou a été annulée : elle ne peut plus être renvoyée. Invitez de nouveau cette adresse. |
| `console.people.members.toast-revoked` | Invitation de {person} annulée. |
| `console.people.members.error-last-owner` | Votre organisation doit conserver au moins un propriétaire. Nommez quelqu'un d'autre avant de modifier ce rôle. |
| `console.people.members.error-last-admin` | Il faut au moins une administratrice. Nommez-en une autre d'abord. |
| `console.people.members.error-owner-only-role` | Seul un propriétaire peut attribuer ou retirer les rôles propriétaire et facturation. |
| `console.people.members.error-self-removal` | Vous ne pouvez pas vous retirer vous-même. Demandez à un autre administrateur. |
| `console.people.members.error-self-change` | Vous ne pouvez pas modifier votre propre rôle. Demandez à un autre administrateur. |
| `console.people.members.error-staff-managed` | Ce compte est géré par notre équipe. Écrivez-nous à {email} pour le modifier. |
| `console.people.members.error-role-change-failed` | Le rôle n'a pas pu être modifié. Réessayez. |

## 8. Domain

| Key | Texte |
|---|---|
| `console.domain.list.title` | Domaine |
| `console.domain.list.subtitle` | Vos propres adresses pour Visio et Docs, et la manière dont vos collègues se connectent. |
| `console.domain.list.label-tab-domains` | Domaines |
| `console.domain.list.label-tab-federation` | Connexion (Google / Microsoft) |
| `console.domain.list.label-column-address` | Adresse |
| `console.domain.list.label-column-app` | Application |
| `console.domain.list.label-column-state` | État |
| `console.domain.list.status-active` | Vérifié |
| `console.domain.list.status-verifying` | Vérification en cours |
| `console.domain.list.status-pending` | En attente de configuration |
| `console.domain.list.status-failed` | Échec |
| `console.domain.list.badge-primary` | Principale |
| `console.domain.list.badge-provided` | Secours |
| `console.domain.list.action-add` | Ajouter une adresse |
| `console.domain.list.action-manage` | Gérer |
| `console.domain.list.empty-title` | Utilisez votre propre adresse |
| `console.domain.list.empty-body` | Vos réunions et vos documents peuvent être accessibles à une adresse à votre nom, par exemple visio.votreentreprise.fr. |
| `console.domain.list.empty-body-none-yet` | Aucune adresse à votre nom n'a encore été ajoutée. |
| `console.domain.list.label-role-media` | Appels vidéo |
| `console.domain.new.title` | Quelle adresse voulez-vous utiliser ? |
| `console.domain.new.label-host` | Adresse |
| `console.domain.new.label-app` | Pour l'application |
| `console.domain.new.hint-intro` | Deux lignes à ajouter chez votre hébergeur de domaine (OVH, Gandi, Cloudflare…). Nous vérifions d'abord que le domaine est bien à vous, puis nous le rattachons. Comptez 5 à 30 minutes. |
| `console.domain.new.label-step-proof` | Prouver que le domaine est à vous |
| `console.domain.new.label-step-point` | Pointer l'adresse vers votre instance |
| `console.domain.new.label-step-certificate` | Certificat émis automatiquement |
| `console.domain.new.hint-apex` | Nous recommandons une sous-adresse (visio.votreentreprise.fr) plutôt que votre adresse principale : elle est plus simple à mettre en place et à déplacer. |
| `console.domain.new.error-host-required` | Saisissez l'adresse que vous souhaitez utiliser. |
| `console.domain.new.error-host-format` | Cette adresse n'est pas un nom de domaine valide. Saisissez par exemple visio.votreentreprise.fr. |
| `console.domain.new.error-host-taken` | Cette adresse est déjà utilisée. Choisissez-en une autre, ou écrivez-nous. |
| `console.domain.new.error-host-reserved` | Cette adresse nous appartient et ne peut pas être ajoutée. |
| `console.domain.new.error-app-required` | Indiquez l'application concernée. |
| `console.domain.verify.title` | Prouvez que ce domaine est le vôtre |
| `console.domain.verify.subtitle` | Ajoutez cet enregistrement chez votre hébergeur de domaine. Il ne change rien à votre site actuel. |
| `console.domain.verify.title-line1` | Ligne 1 · preuve de propriété |
| `console.domain.verify.label-record-type` | Type |
| `console.domain.verify.label-record-name` | Nom |
| `console.domain.verify.label-record-value` | Valeur |
| `console.domain.verify.label-record-ttl` | Durée de vie (TTL) |
| `console.domain.verify.hint-ttl` | 300 secondes, ou la valeur la plus basse que propose votre hébergeur. |
| `console.domain.verify.action-copy-all` | Copier les trois lignes |
| `console.domain.verify.action-download` | Télécharger la marche à suivre |
| `console.domain.verify.action-share` | Envoyer à quelqu'un |
| `console.domain.verify.hint-delegate` | Vous ne gérez pas le domaine ? Transmettez cette page à la personne ou à l'agence qui s'en occupe. |
| `console.domain.verify.action-check` | Vérifier maintenant |
| `console.domain.verify.action-check-again` | Vérifier à nouveau |
| `console.domain.verify.status-last-check` | Dernière vérification il y a {duration} |
| `console.domain.verify.status-auto-recheck` | Nous réessayons automatiquement toutes les dix minutes. |
| `console.domain.verify.status-checking` | Vérification en cours… |
| `console.domain.verify.status-not-yet-visible` | Pas encore visible. La propagation prend 5 à 30 minutes ; nous réessayons toutes les 10 minutes. |
| `console.domain.verify.action-guide-per-registrar` | Guide par hébergeur |
| `console.domain.verify.status-verified` | Domaine vérifié. |
| `console.domain.verify.label-expected` | Attendu |
| `console.domain.verify.label-found` | Trouvé |
| `console.domain.verify.label-found-nothing` | (rien) |
| `console.domain.verify.title-causes` | Causes les plus fréquentes |
| `console.domain.verify.hint-check-throttled` | Nouvelle vérification possible dans {seconds} secondes. |
| `console.domain.verify.action-reissue-nonce` | Générer une nouvelle valeur |
| `console.domain.verify.error-txt-missing` | Aucun enregistrement TXT n'a été trouvé sur {recordName}. Ajoutez-le chez votre hébergeur, puis vérifiez à nouveau. |
| `console.domain.verify.cause-propagation` | L'enregistrement vient d'être ajouté : un changement DNS peut mettre jusqu'à une heure à être visible partout. |
| `console.domain.verify.cause-full-name` | Le nom complet a été saisi alors que votre hébergeur n'attend que la partie relative, {relativeName}. |
| `console.domain.verify.cause-wrong-domain` | L'enregistrement a été ajouté sur un autre domaine. |
| `console.domain.verify.error-txt-mismatch` | Un enregistrement TXT existe, mais sa valeur ne correspond pas. Remplacez-le par la valeur ci-dessus, ou générez une nouvelle valeur. |
| `console.domain.verify.cause-old-value` | Une valeur plus ancienne est encore publiée. |
| `console.domain.verify.cause-quotes` | Des guillemets ont été copiés avec la valeur. |
| `console.domain.verify.error-servfail` | Les serveurs de noms de {host} ont répondu par une erreur. Le problème est chez votre hébergeur de domaine : c'est à lui qu'il faut s'adresser. |
| `console.domain.verify.error-nonce-expired` | Le code de vérification a expiré au bout de 72 heures. Nous en avons préparé un nouveau : remplacez l'ancien enregistrement par celui-ci. |
| `console.domain.verify.error-nxdomain` | Le domaine {host} ne répond pas du tout. Vérifiez son orthographe et qu'il est bien actif. |
| `console.domain.verify.error-resolver` | Notre vérification n'a pas pu s'exécuter. Cela ne signifie pas que votre configuration est incorrecte : réessayez dans quelques instants. |
| `console.domain.point.title` | Dirigez l'adresse vers votre espace |
| `console.domain.point.title-line2` | Ligne 2 · adresse (après la preuve) |
| `console.domain.point.hint-media` | Pour les appels vidéo, ajoutez également cet enregistrement : |
| `console.domain.point.hint-apex-records` | Votre adresse principale ne peut pas utiliser un CNAME : ajoutez ces deux enregistrements A. |
| `console.domain.point.error-cname-missing` | Aucun enregistrement CNAME n'a été trouvé sur {recordName}. Ajoutez-le, puis vérifiez à nouveau. |
| `console.domain.point.error-cname-wrong` | Le CNAME pointe vers {found} au lieu de {expected}. Corrigez la valeur, sans oublier le point final si votre hébergeur l'exige. |
| `console.domain.point.error-a-missing` | L'enregistrement pour les appels vidéo est absent. Votre adresse fonctionnera, mais les appels ne passeront pas. |
| `console.domain.point.error-a-wrong` | L'enregistrement pour les appels vidéo pointe vers {found} au lieu de {expected}. |
| `console.domain.certificate.status-issuing` | Certificat de sécurité en cours d'émission, comptez quelques minutes. |
| `console.domain.certificate.status-issued` | Certificat émis. Votre adresse est prête. |
| `console.domain.certificate.error-caa` | Un enregistrement CAA de votre domaine interdit à notre autorité de certification d'émettre le certificat. Ajoutez {record}, puis réessayez. |
| `console.domain.certificate.error-failed` | Le certificat de sécurité n'a pas pu être émis. Réessayez ; si cela persiste, écrivez-nous en indiquant l'adresse concernée. |
| `console.domain.detail.action-make-primary` | Faire de {host} l'adresse principale |
| `console.domain.detail.confirm-primary-title` | Utiliser {host} comme adresse principale ? |
| `console.domain.detail.confirm-primary-body` | Les invitations et les liens que vous enverrez à partir de maintenant utiliseront {host}. L'ancienne adresse continue de fonctionner et redirige vers la nouvelle. |
| `console.domain.detail.action-confirm-primary` | Utiliser cette adresse |
| `console.domain.detail.action-remove` | Retirer cette adresse |
| `console.domain.detail.confirm-remove-title` | Retirer {host} ? |
| `console.domain.detail.confirm-remove-body` | Les liens vers {host} cesseront de fonctionner. Vos réunions et vos documents restent accessibles à votre adresse fournie. |
| `console.domain.detail.error-not-ready-for-primary` | Cette adresse doit être vérifiée et disposer de son certificat avant de devenir l'adresse principale. |
| `console.domain.detail.error-primary-removal` | L'adresse principale ne peut pas être retirée. Désignez d'abord une autre adresse principale. |
| `console.domain.detail.status-removal-queued` | Retrait en cours. |

## 9. Invoices

| Key | Texte |
|---|---|
| `console.invoices.list.error-dunning-invoice` | La facture en retard n’a pas pu être chargée. Réessayez pour consulter ses détails. |
| `console.invoices.list.title` | Factures |
| `console.invoices.list.subtitle` | Votre abonnement, vos factures et votre moyen de paiement. |
| `console.invoices.list.status-up-to-date` | À jour |
| `console.invoices.list.title-subscription` | Votre abonnement |
| `console.invoices.list.label-subscription` | {plan} · facturé {period} |
| `console.invoices.list.label-recurring` | {amount} par mois, soit {annual} par an hors taxes |
| `console.invoices.list.label-next-invoice` | Prochaine facture : {date} |
| `console.invoices.list.label-monthly-ex-vat` | Mensualité HT |
| `console.invoices.list.label-next-charge` | Prochain prélèvement |
| `console.invoices.list.action-change-plan` | Changer de formule |
| `console.invoices.list.label-column-number` | Numéro |
| `console.invoices.list.label-column-date` | Date |
| `console.invoices.list.label-column-amount` | Montant TTC |
| `console.invoices.list.label-column-state` | État |
| `console.invoices.list.status-paid` | Payée |
| `console.invoices.list.status-open` | À régler |
| `console.invoices.list.status-overdue` | {count, plural, one {En retard de {count} jour} other {En retard de {count} jours}} |
| `console.invoices.list.status-credit-note` | Avoir |
| `console.invoices.list.status-void` | Annulée |
| `console.invoices.list.status-overdue-short` | En retard |
| `console.invoices.list.action-pdf` | Télécharger le PDF de la facture {number} |
| `console.invoices.list.action-pay` | Payer {amount} |
| `console.invoices.list.action-bank-details` | Coordonnées bancaires |
| `console.invoices.list.empty-title` | Votre première facture arrive |
| `console.invoices.list.empty-body` | Elle sera émise le {date} et envoyée à {billingEmail}. |
| `console.invoices.list.error-amount-unavailable` | Montant indisponible — consultez le PDF. |
| `console.invoices.list.error-load-failed` | Impossible de charger vos factures. Réessayez. |
| `console.invoices.list.hint-payment-method` | Le prélèvement automatique arrivera après le lancement. Jusque-là, chaque facture contient un lien de paiement par carte ou virement. |
| `console.invoices.list.hint-issuer` | Émises par Samouraï Coop via Qonto · Factur-X |
| `console.invoices.detail.title` | Facture {number} |
| `console.invoices.detail.label-due` | Échéance le {date} |
| `console.invoices.detail.title-to-pay` | À régler |
| `console.invoices.detail.action-pay` | Payer en ligne |
| `console.invoices.detail.hint-payment-methods` | Le paiement en ligne accepte la carte et le prélèvement SEPA ponctuel. Vous quittez la console pour rejoindre notre prestataire de paiement. |
| `console.invoices.detail.action-bank-details` | Voir les coordonnées bancaires |
| `console.invoices.detail.title-lines` | Détail |
| `console.invoices.detail.label-total-excl-tax` | Total hors taxes |
| `console.invoices.detail.label-column-amount-excl-tax` | Montant HT |
| `console.invoices.detail.label-tax` | TVA {rate} % |
| `console.invoices.detail.label-total-incl-tax` | Total TTC |
| `console.invoices.detail.label-issued` | Émise le {date} |
| `console.invoices.detail.label-reference` | Référence : {reference} |
| `console.invoices.detail.action-pdf` | Télécharger le PDF |
| `console.invoices.detail.action-support` | Un problème avec cette facture ? |
| `console.invoices.detail.error-not-found` | Cette facture n'existe pas ou n'appartient pas à votre organisation. |
| `console.invoices.detail.error-pdf-unavailable` | Le PDF de cette facture n'est pas disponible pour le moment. Écrivez-nous à {email} en indiquant son numéro. |
| `console.invoices.detail.error-pdf-download-failed` | Le PDF n'est pas disponible pour le moment. Réessayez ; si cela persiste, écrivez-nous à {email} en indiquant le numéro de facture. |
| `console.invoices.detail.error-payment-link` | Le paiement en ligne est momentanément indisponible. Réessayez dans quelques instants, ou réglez par virement avec les coordonnées indiquées sur la facture PDF. |
| `console.invoices.detail.error-payment-link-no-pdf` | Le paiement en ligne est momentanément indisponible. Réessayez dans quelques instants, ou écrivez-nous à {email} en indiquant le numéro de facture. |
| `console.invoices.detail.hint-transfer` | Vous pouvez aussi régler par virement : les coordonnées figurent sur la facture PDF. |
| `console.invoices.detail.hint-payment-pending` | Nous n'avons pas encore reçu de règlement pour cette facture. Un paiement peut mettre quelques minutes à apparaître. |
| `console.invoices.detail.action-refresh` | Actualiser |
| `console.invoices.detail.hint-already-paid` | Cette facture est réglée. Merci. |
| `console.invoices.bank.title` | Coordonnées bancaires |
| `console.invoices.bank.label-holder` | Titulaire |
| `console.invoices.bank.label-iban` | IBAN |
| `console.invoices.bank.label-bic` | BIC |
| `console.invoices.bank.error-copy` | La copie a échoué. Sélectionnez la référence pour la copier manuellement. |
| `console.invoices.bank.label-reference` | Référence |
| `console.invoices.bank.hint-reference` | Indiquez la référence {reference} sur votre virement pour que le règlement soit rapproché automatiquement. |
| `console.invoices.bank.error-unavailable` | Les coordonnées bancaires figurent sur votre facture au format PDF. |
| `console.invoices.dunning.title` | Échéances de règlement |
| `console.invoices.dunning.label-overdue-since` | Échéance dépassée le {date} |
| `console.invoices.dunning.status-reminder-1` | {date} — rappel envoyé |
| `console.invoices.dunning.status-reminder-2` | {date} — second rappel |
| `console.invoices.dunning.status-formal-notice` | {date} — mise en demeure, pénalités de retard et indemnité forfaitaire de 40 € |
| `console.invoices.dunning.status-suspension-notice` | {date} — préavis de suspension, sept jours |
| `console.invoices.dunning.status-suspension` | {date} — suspension des connexions. Vos données sont conservées et les réunions en cours se terminent normalement. |
| `console.invoices.dunning.status-suspension-held` | Suspension des connexions : en pause pendant l'examen de votre contestation. |
| `console.invoices.dunning.status-reminder-1-held` | Rappel : en pause pendant l'examen de votre contestation. |
| `console.invoices.dunning.status-reminder-2-held` | Second rappel : en pause pendant l'examen de votre contestation. |
| `console.invoices.dunning.status-formal-notice-held` | Mise en demeure et pénalités de retard : en pause pendant l'examen de votre contestation. |
| `console.invoices.dunning.status-suspension-notice-held` | Préavis de suspension : en pause pendant l'examen de votre contestation. |
| `console.invoices.dunning.hint-restore` | Le règlement rétablit l'accès sous un jour ouvré. |
| `console.invoices.dunning.action-pay-now` | Payer maintenant |
| `console.invoices.subscription.title` | Votre formule |
| `console.invoices.subscription.label-capacity` | {count} personnes en réunion en même temps |
| `console.invoices.subscription.hint-price-changes` | Nos tarifs changent au plus une fois par an, avec 60 jours de préavis. |
| `console.invoices.subscription.empty-active` | Aucun abonnement actif pour cette organisation. |
| `console.invoices.subscription.label-commitment` | Engagement jusqu’au |
| `console.invoices.subscription.hint-included` | Inclus : Visio {count} participants simultanés, Docs, sauvegardes 30 jours, support sous {hours} h ouvrées, SLA 99,5 % avec crédits. |
| `console.invoices.subscription.hint-upgrade-prorata` | La montée de formule prend effet immédiatement. Montant au prorata : {amount}. |
| `console.invoices.subscription.hint-downgrade` | La baisse de formule prend effet à l'échéance, le {date}. |
| `console.invoices._.banner-suspended` | Votre espace est suspendu pour une facture impayée. Le règlement rétablit l'accès sous un jour ouvré ; vos données sont conservées. |
| `console.invoices._.error-role` | Les factures sont réservées au propriétaire et aux administrateurs. Demandez à {owner}. |
| `console.invoices._.error-role-generic` | Les factures sont réservées au propriétaire et aux administrateurs de l'organisation. |
| `console.invoices._.a11y-breadcrumb` | Fil d'Ariane |
| `console.invoices._.a11y-loading` | Chargement… |
| `console.invoices._.vat-regime-eu-reverse-charge` | TVA non applicable, autoliquidation par le preneur (article 196 de la directive 2006/112/CE). |
| `console.invoices._.vat-regime-exempt` | TVA non applicable, article 293 B du Code général des impôts. |
| `console.invoices._.vat-regime-outside-eu` | TVA non applicable, exportation hors de l'Union européenne. |
| `console.invoices.list.banner-overdue` | {count, plural, one {La facture {number} est en retard de {count} jour.} other {La facture {number} est en retard de {count} jours.}} |
| `console.invoices.list.banner-overdue-no-days` | La facture {number} est en retard de paiement. |
| `console.invoices.list.banner-overdue-unnumbered` | {count, plural, one {Une facture est en retard de {count} jour.} other {Une facture est en retard de {count} jours.}} |
| `console.invoices.list.banner-overdue-unnumbered-no-days` | Une facture est en retard de paiement. |
| `console.invoices.list.detail-suspension` | Sans règlement avant le {date}, l'accès sera suspendu. |
| `console.invoices.list.detail-hold` | Une contestation est en cours : les relances sont suspendues jusqu'au {date}, le temps de l'examiner. |
| `console.invoices.list.caption` | Liste de vos factures |
| `console.invoices.list.label-period-monthly` | mensuellement |
| `console.invoices.list.label-period-yearly` | annuellement |
| `console.invoices.list.label-annual-ex-vat` | Montant annuel HT |
| `console.invoices.list.label-state-filter` | Filtrer par état |
| `console.invoices.list.option-all` | Toutes |
| `console.invoices.list.action-view-detail` | Voir le détail |
| `console.invoices.list.action-view-subscription` | Voir mon abonnement |
| `console.invoices.list.empty-body-date` | Elle sera émise le {date}. |
| `console.invoices.list.a11y-row-actions` | Actions pour la facture {number} |
| `console.invoices.list.a11y-pagination` | Pagination des factures |
| `console.invoices.list.a11y-more-loaded` | {count} factures supplémentaires affichées. |
| `console.invoices.detail.action-open-payment` | Ouvrir le paiement |
| `console.invoices.detail.title-payment-link-ready` | Lien de paiement prêt |
| `console.invoices.detail.title-payment-in-progress` | Paiement en cours ? |
| `console.invoices.detail.action-check-payment` | J'ai payé |
| `console.invoices.detail.caption-lines` | Détail de la facture {number} |
| `console.invoices.dunning.status-word-pending` | À venir |
| `console.invoices.dunning.status-word-running` | En cours |
| `console.invoices.dunning.status-word-done` | Fait |
| `console.invoices.dunning.status-word-failed` | Échoué |
| `console.invoices.dunning.status-word-skipped` | Ignoré |
| `console.invoices.dunning.status-word-paused` | En pause |

## 10. Support

| Key | Texte |
|---|---|
| `console.support.help.title` | Aide |
| `console.support.help.subtitle` | Une question, un problème : écrivez-nous, nous vous répondons par e-mail. |
| `console.support.help.title-write` | Écrire à l'assistance |
| `console.support.help.body-write` | Écrivez-nous à {email}. Nous vous répondons à l'adresse depuis laquelle vous écrivez. |
| `console.support.help.label-address` | Adresse |
| `console.support.help.error-copy` | La copie a échoué. Sélectionnez l'adresse pour la copier. |
| `console.support.help.title-include` | À indiquer dans votre message |
| `console.support.help.label-include-organisation` | Le nom de votre organisation : {organisation} |
| `console.support.help.label-include-topic` | Le sujet : {topic} |
| `console.support.help.label-include-page` | La page sur laquelle vous étiez |
| `console.support.help.label-include-time` | L'heure à laquelle c'est arrivé, même approximative |
| `console.support.help.label-include-time-if-problem` | S'il s'agit d'un problème, l'heure à laquelle c'est arrivé |
| `console.support.help.label-include-question` | Votre question, en quelques mots |
| `console.support.help.action-write` | Écrire un e-mail |
| `console.support.help.hint-write` | Si une messagerie est configurée sur cet appareil, ce bouton l'ouvre avec ces informations déjà indiquées ; sinon, copiez l'adresse. Ne nous envoyez jamais votre mot de passe. |
| `console.support.help.mail-subject` | Demande d'aide — {organisation} |
| `console.support.help.mail-subject-topic` | {topic} — {organisation} |
| `console.support.help.mail-line-organisation` | Organisation : {organisation} ({slug}) |
| `console.support.help.mail-line-topic` | Sujet : {topic} |
| `console.support.help.mail-line-page` | Page concernée : |
| `console.support.help.mail-line-time` | Heure du problème : |
| `console.support.help.mail-line-description` | Que se passe-t-il ? |
| `console.support.help.mail-line-time-if-problem` | Heure du problème, le cas échéant : |
| `console.support.help.mail-line-question` | Votre question : |
| `console.support.help.mail-line-question-or-description` | Votre question, ou ce qui se passe : |
| `console.support.help.title-links` | Liens utiles |
| `console.support.help.action-status` | Voir l'état de votre instance |
| `console.support.help.hint-status` | Les perturbations en cours y sont signalées. |
| `console.support.help.action-invoices` | Voir vos factures |
| `console.support.help.hint-invoices` | Chaque facture se télécharge en PDF ; les coordonnées de virement y figurent. |
| `console.support.help.about-stale` | Votre instance ne donne plus de nouvelles |
| `console.support.help.about-step-failed` | Une étape de la mise en service a échoué |
| `console.support.help.about-step-failed-reference` | Une étape de la mise en service a échoué (référence {reference}) |
| `console.support.help.about-provisioning` | Mise en service de votre instance |
| `console.support.help.about-incident` | Incident en cours sur votre instance |
| `console.support.help.about-invoice` | Facture {number} |
| `console.support.help.about-change-plan` | Changement de formule |
| `console.support.help.about-capacity` | Capacité de votre formule |
| `console.support.help.about-dunning` | Retard de paiement |
| `console.support.help.about-order` | Votre commande |
| `console.support.help.about-state-ready` | Votre instance est prête à vous être remise |
| `console.support.help.about-state-upgrading` | Mise à jour de votre instance en cours |
| `console.support.help.about-state-maintenance` | Maintenance en cours sur votre instance |
| `console.support.help.about-state-suspended` | Votre instance est suspendue |
| `console.support.help.about-state-decommissioning` | Fermeture de votre instance en cours |
| `console.support.help.about-state-deleted` | Votre instance est fermée |
| `console.support.help.about-state-failed` | Une opération sur votre instance a échoué |
| `console.support.panel.title` | Aide |
| `console.support.panel.subtitle` | Un humain, un statut en temps réel, et les réponses aux questions fréquentes. |
| `console.support.panel.title-articles` | Sur cette page |
| `console.support.panel.title-write` | Vous ne trouvez pas ? |
| `console.support.panel.action-write` | Écrire à l'équipe |
| `console.support.panel.status-sla` | Réponse sous {hours} heures ouvrées · {businessHours} |
| `console.support.panel.status-sla-unknown` | Nous vous répondons dès que possible. |
| `console.support.panel.action-follow-incident` | Suivre l'incident |
| `console.support.panel.action-tickets` | Vos demandes en cours ({count}) |
| `console.support.panel.hint-shortcut` | Raccourci clavier : Alt + / |
| `console.support.panel.title-status` | Statut de votre instance |
| `console.support.panel.label-component-web` | Web (Visio, Docs) |
| `console.support.panel.label-component-calls` | Appels (audio, vidéo) |
| `console.support.panel.label-component-login` | Connexion |
| `console.support.panel.status-maintenance` | Maintenance planifiée : {date}, {start}–{end}. Les appels en cours ne sont pas coupés. |
| `console.support.panel.title-faq` | Questions fréquentes |
| `console.support.new.title` | Écrire au support |
| `console.support.new.subtitle` | Réponse sous {hours} heures ouvrées ({plan}). Le contexte de votre instance est joint automatiquement — vous n'avez rien à expliquer de technique. |
| `console.support.new.label-category` | De quoi s'agit-il ? |
| `console.support.new.label-category-accounts` | Connexion et comptes |
| `console.support.new.label-category-calls` | Appels vidéo |
| `console.support.new.label-category-docs` | Documents |
| `console.support.new.label-category-domain` | Adresse et domaine |
| `console.support.new.label-category-billing` | Facturation |
| `console.support.new.label-category-security` | Sécurité |
| `console.support.new.label-category-other` | Autre |
| `console.support.new.label-impact` | Quel est l'impact ? |
| `console.support.new.label-impact-blocking` | Personne ne peut travailler |
| `console.support.new.label-impact-partial` | Une partie de l'équipe est gênée |
| `console.support.new.label-impact-question` | C'est une question, rien n'est bloqué |
| `console.support.new.label-subject` | Sujet |
| `console.support.new.label-body` | Que s'est-il passé ? |
| `console.support.new.hint-body` | Dites-nous ce que vous avez déjà essayé, cela nous fait gagner du temps. |
| `console.support.new.placeholder-body` | Décrivez en quelques mots. Si vous avez l'heure et le nom de la salle, c'est encore mieux. |
| `console.support.new.label-attachments` | Pièces jointes |
| `console.support.new.hint-attachments` | PNG, JPG, PDF ou fichier texte · 10 Mo par fichier · 5 fichiers maximum |
| `console.support.new.title-context` | Informations jointes automatiquement |
| `console.support.new.label-context-organisation` | Organisation et formule ({organisation}, {tier}) |
| `console.support.new.label-context-tenant` | État de votre espace ({state}) |
| `console.support.new.label-context-screen` | Page depuis laquelle vous écrivez ({screen}) |
| `console.support.new.label-context-request` | Référence de la dernière erreur ({requestId}) |
| `console.support.new.label-context-browser` | Navigateur et système ({browser}) |
| `console.support.new.hint-context-privacy` | Nous n'ajoutons ni le contenu de vos réunions ni vos documents. |
| `console.support.new.hint-context-required` | Le nom de votre organisation est toujours joint : sans lui, nous ne pouvons pas vous répondre. |
| `console.support.new.status-context-attached` | Joint : instance {slug} · {plan} · v{version} · Paris |
| `console.support.new.action-edit-context` | Modifier ce qui est joint |
| `console.support.new.status-sla` | Réponse attendue sous {hours} heures ouvrées. |
| `console.support.new.status-sla-out-of-hours` | Vous écrivez en dehors des heures ouvrées : première réponse attendue {day} avant {time}. |
| `console.support.new.action-submit` | Envoyer la demande |
| `console.support.new.status-submitted` | Demande {reference} envoyée. Réponse attendue avant {deadline}. |
| `console.support.new.error-category-required` | Choisissez le sujet de votre demande. |
| `console.support.new.error-impact-required` | Indiquez l'impact pour que nous priorisions correctement. |
| `console.support.new.error-subject-required` | Résumez votre demande en quelques mots. |
| `console.support.new.error-body-too-short` | Décrivez ce qui se passe en quelques phrases : cela nous évite un aller-retour. |
| `console.support.new.error-body-too-long` | Votre description dépasse 10 000 caractères. Joignez le détail en pièce jointe. |
| `console.support.new.hint-secret-detected` | Ce texte contient peut-être un mot de passe ou une clé. Retirez-le : nous n'en avons jamais besoin. |
| `console.support.new.error-file-type` | Ce format de fichier n'est pas accepté. |
| `console.support.new.error-file-too-large` | Ce fichier dépasse 10 Mo. Compressez-le ou envoyez-le par e-mail en citant la référence. |
| `console.support.new.error-submit-failed` | Votre demande n'a pas pu être envoyée. Rien n'est perdu : réessayez, ou écrivez à {email}. |
| `console.support.tickets.title` | Vos demandes |
| `console.support.tickets.status-open` | En cours |
| `console.support.tickets.status-waiting-on-you` | En attente de votre réponse |
| `console.support.tickets.status-answered` | Répondu |
| `console.support.tickets.status-closed` | Clôturée |
| `console.support.tickets.status-deadline` | Réponse attendue avant {time} |
| `console.support.tickets.empty-title` | Aucune demande pour l'instant |
| `console.support.tickets.empty-body` | Écrivez-nous dès que quelque chose vous bloque : nous préférons une question de trop. |
| `console.support.ticket.label-author-you` | Vous |
| `console.support.ticket.label-author-team` | Équipe Kodera |
| `console.support.ticket.title-context` | Informations jointes |
| `console.support.ticket.label-reply` | Votre réponse |
| `console.support.ticket.action-reply` | Envoyer la réponse |
| `console.support.ticket.error-reply-required` | Saisissez votre réponse. |
| `console.support.ticket.error-attachment-failed` | La pièce jointe {filename} n'a pas pu être envoyée. Réessayez, ou envoyez-la par e-mail en citant la référence {reference}. |
| `console.support.ticket.error-closed` | Cette demande est close. Nous en ouvrons une nouvelle qui cite celle-ci, pour que le contexte suive. |
| `console.support.ticket.error-not-found` | Cette demande n'existe pas ou n'appartient pas à votre organisation. |
| `console.support.signin.title` | Vous n'arrivez pas à vous connecter ? |
| `console.support.signin.label-email` | Votre adresse e-mail |
| `console.support.signin.label-organisation-hint` | Identifiant de votre organisation, si vous le connaissez |
| `console.support.signin.label-body` | Que se passe-t-il ? |
| `console.support.signin.action-submit` | Envoyer |
| `console.support.signin.hint-privacy` | Nous vous répondons à cette adresse. Ne nous envoyez jamais votre mot de passe. |
| `console.support.signin.status-submitted` | Si cette adresse est connue de nos services, vous recevrez une réponse par e-mail. |
| `console.support.signin.error-email-required` | Saisissez l'adresse e-mail à laquelle vous répondre. |
| `console.support.signin.error-rate-limited` | Nous avons déjà reçu une demande pour cette adresse. Réessayez dans {minutes} minutes, ou écrivez à {email}. |

## 11. Federation

| Key | Texte |
|---|---|
| `console.federation.overview.title` | Connexion avec les comptes de votre entreprise |
| `console.federation.overview.subtitle` | Vos collaborateurs se connectent avec leur compte Microsoft 365 ou Google Workspace. Aucun mot de passe supplémentaire. |
| `console.federation.overview.title-provider` | Connexion {provider} — en trois étapes, avec nous |
| `console.federation.overview.subtitle-guided` | Vous (ou votre prestataire informatique) créez une « application » dans la console {provider} avec les valeurs ci-contre, puis collez ici l'identifiant et le secret. Un membre de l'équipe Kodera vérifie avec vous avant l'activation — c'est prévu, pas une panne. |
| `console.federation.overview.warning-effort` | Comptez environ vingt minutes, avec la personne qui administre vos comptes Microsoft ou Google. Nous pouvons vous accompagner. |
| `console.federation.overview.action-book-checkin` | Réserver un accompagnement |
| `console.federation.overview.label-microsoft` | Microsoft 365 (Entra ID) |
| `console.federation.overview.label-google` | Google Workspace |
| `console.federation.overview.action-configure` | Configurer {provider} |
| `console.federation.overview.action-other-provider` | Autre fournisseur ? Écrivez-nous. |
| `console.federation.overview.status-active` | Actif |
| `console.federation.overview.status-configured` | Configuré, jamais testé |
| `console.federation.overview.status-disabled` | Désactivé |
| `console.federation.overview.status-pending-review` | Demande reçue le {date}. Nous vous confirmons sous un jour ouvré. Un test de connexion sera fait avec vous. |
| `console.federation.overview.status-eta` | Réponse sous un jour ouvré |
| `console.federation.overview.action-edit-request` | Modifier |
| `console.federation.overview.label-domains` | Domaines acceptés : {domains} |
| `console.federation.overview.label-last-test` | Dernier test réussi : {date} |
| `console.federation.overview.label-login-mode-both` | Les deux méthodes de connexion restent proposées |
| `console.federation.overview.label-login-mode-redirect` | Redirection automatique activée |
| `console.federation.overview.action-test-again` | Refaire un test |
| `console.federation.overview.action-edit-domains` | Modifier les domaines |
| `console.federation.overview.action-disable` | Désactiver |
| `console.federation.overview.confirm-disable-title` | Désactiver la connexion {provider} ? |
| `console.federation.overview.confirm-disable-body` | Vos collaborateurs devront à nouveau se connecter avec une adresse e-mail et un mot de passe. Les comptes ne sont pas supprimés. |
| `console.federation.overview.warning-secret-expiring` | Le secret fourni par {provider} expire le {date}. Renouvelez-le avant cette date pour éviter une interruption : la marche à suivre est ici. |
| `console.federation.overview.hint-deprovisioning` | Une fois activée, une personne désactivée dans {provider} ne peut plus se connecter ici. Ses sessions expirent sous 24 h. |
| `console.federation.overview.empty-body` | Aucune connexion d'entreprise n'est configurée. Vos collaborateurs se connectent avec une adresse e-mail. |
| `console.federation.domains.title` | Quels domaines de messagerie utilisez-vous ? |
| `console.federation.domains.hint` | Une personne dont l'adresse se termine par l'un de ces domaines sera envoyée vers {provider} pour se connecter. |
| `console.federation.domains.hint-ownership` | Ces domaines doivent vous appartenir. Nous vérifions la propriété comme pour une adresse personnalisée. |
| `console.federation.domains.label` | Domaine e-mail autorisé |
| `console.federation.domains.hint-restriction` | Seules les adresses de ce domaine pourront se connecter. |
| `console.federation.domains.error-required` | Indiquez au moins un domaine. |
| `console.federation.domains.error-format` | Saisissez un domaine seul, par exemple votreentreprise.fr, sans arobase ni adresse complète. |
| `console.federation.domains.error-not-verified` | La propriété de {domain} n'est pas encore prouvée. Prouvez-la, puis revenez ici. |
| `console.federation.domains.action-prove-domain` | Prouver la propriété de {domain} |
| `console.federation.domains.error-claimed-elsewhere` | {domain} est déjà utilisé par une autre organisation. Écrivez-nous. |
| `console.federation.domains.error-too-many` | Vous pouvez déclarer jusqu'à dix domaines. |
| `console.federation.values.title` | Valeurs à saisir côté {provider} |
| `console.federation.values.subtitle` | Transmettez cette page à la personne qui administre vos comptes. |
| `console.federation.values.label-application-name` | Nom de l'application |
| `console.federation.values.label-redirect-uri` | URI de redirection |
| `console.federation.values.label-logout-uri` | URL de déconnexion |
| `console.federation.values.label-scopes` | Autorisations |
| `console.federation.values.label-account-types` | Types de comptes |
| `console.federation.values.action-copy-all` | Copier toutes les valeurs |
| `console.federation.values.action-download-runbook` | Guide en une page (PDF) |
| `console.federation.values.action-share-runbook` | Envoyer par e-mail |
| `console.federation.values.title-runbook` | Marche à suivre |
| `console.federation.values.error-generation-failed` | Les valeurs n'ont pas pu être générées. Réessayez ; si cela persiste, écrivez-nous. |
| `console.federation.values.error-pdf-failed` | Le téléchargement n'est pas disponible pour le moment. La marche à suivre ci-dessous reste complète et peut être copiée. |
| `console.federation.credentials.title` | Collez les deux valeurs |
| `console.federation.credentials.label-client-id` | Identifiant client (Client ID) |
| `console.federation.credentials.hint-client-id` | Il ressemble à : {example} |
| `console.federation.credentials.label-secret` | Secret client |
| `console.federation.credentials.hint-secret` | Nous le conservons chiffré. Il ne sera plus jamais affiché. |
| `console.federation.credentials.label-secret-expiry` | Date d'expiration indiquée par {provider} |
| `console.federation.credentials.hint-secret-expiry` | Nous vous préviendrons trente jours avant. |
| `console.federation.credentials.action-save-and-test` | Enregistrer et demander la vérification |
| `console.federation.credentials.error-client-id-required` | Saisissez l'identifiant d'application. |
| `console.federation.credentials.error-client-id-format` | Cet identifiant ne correspond pas au format attendu par {provider}. |
| `console.federation.credentials.error-secret-required` | Saisissez le secret client. |
| `console.federation.credentials.error-secret-looks-like-id` | Vous avez collé l'identifiant du secret, pas sa valeur. Dans {provider}, copiez la colonne « Valeur » — elle n'est affichée qu'une fois, juste après la création. |
| `console.federation.credentials.error-expiry-range` | Indiquez une date située dans les cinq prochaines années. |
| `console.federation.credentials.error-save-failed` | Les identifiants n'ont pas pu être enregistrés. Le secret a été effacé du formulaire : collez-le à nouveau. |
| `console.federation.test.title` | Testons avant d'activer |
| `console.federation.test.subtitle` | Ce test n'affecte personne d'autre. Nous vous envoyons vers {provider}, puis nous vous ramenons ici. |
| `console.federation.test.action-run` | Lancer le test de connexion |
| `console.federation.test.status-running` | Test en cours… |
| `console.federation.test.status-success` | Connexion réussie |
| `console.federation.test.label-account` | Compte reçu |
| `console.federation.test.label-display-name` | Nom |
| `console.federation.test.label-domain-allowed` | Domaine autorisé |
| `console.federation.test.status-failed` | La connexion a échoué |
| `console.federation.test.action-fix-credentials` | Corriger les identifiants |
| `console.federation.test.action-retry` | Refaire le test |
| `console.federation.test.error-test-required` | Un test réussi est nécessaire avant d'activer. Lancez le test de connexion. |
| `console.federation.test.error-invalid-client` | {provider} ne reconnaît pas l'identifiant d'application. Vérifiez qu'il s'agit bien de l'identifiant de l'application et non de celui de votre annuaire. |
| `console.federation.test.error-invalid-secret` | {provider} a refusé le secret. L'erreur la plus fréquente est d'avoir copié l'identifiant du secret au lieu de sa valeur. |
| `console.federation.test.error-redirect-mismatch` | L'URI de redirection déclarée dans {provider} ne correspond pas. Vérifiez qu'elle est complète et qu'elle a été ajoutée comme application « Web » et non « SPA ». |
| `console.federation.test.error-consent-required` | Un administrateur de votre annuaire doit accorder son consentement à l'application. |
| `console.federation.test.error-tenant-mismatch` | Le compte utilisé pour le test appartient à un autre annuaire, ou l'application a été déclarée comme multi-organisation. |
| `console.federation.test.error-domain-not-allowed` | La connexion a fonctionné, mais l'adresse utilisée n'appartient pas aux domaines déclarés. Ajoutez ce domaine pour que vos collaborateurs puissent se connecter. |
| `console.federation.test.action-add-domain` | Ajouter ce domaine |
| `console.federation.test.error-domain-not-verified` | Le domaine {domain} est déclaré mais pas encore vérifié. Terminez sa vérification avant d'activer la connexion {provider}. |
| `console.federation.test.error-cancelled` | Le test a été interrompu avant la fin. Rien n'est en cause dans votre configuration : relancez-le. |
| `console.federation.test.error-provider` | {provider} a refusé la connexion sans en donner la raison. Écrivez-nous en citant la référence {request_id} : nous avons le détail. |
| `console.federation.test.error-provider-unreachable` | {provider} n'a pas répondu. Votre configuration n'est pas en cause : réessayez dans quelques instants. |
| `console.federation.test.error-token-expired` | Le secret a expiré. Créez-en un nouveau dans {provider}, puis collez-le ici. |
| `console.federation.activate.title` | Comment vos collaborateurs se connecteront |
| `console.federation.activate.label-mode-both` | Les deux méthodes restent proposées — recommandé pour démarrer |
| `console.federation.activate.label-mode-redirect` | Redirection automatique vers {provider} |
| `console.federation.activate.action-activate` | Activer |
| `console.federation.activate.confirm-redirect-title` | Activer la redirection automatique ? |
| `console.federation.activate.confirm-redirect-body` | Vos collaborateurs n'auront plus l'écran de mot de passe : ils seront envoyés directement vers {provider}. Les {count} personnes invitées par e-mail ou par code sur site ne pourront plus se connecter. Vous pouvez revenir en arrière à tout moment depuis cette page. |
| `console.federation.activate.action-confirm-redirect` | Activer la redirection vers {provider} |
| `console.federation.activate.toast-activated` | Connexion {provider} activée. |
| `console.federation.activate.error-count-changed` | Le nombre de comptes a changé pendant la confirmation. Vérifiez le nouveau chiffre, puis confirmez à nouveau. |
| `console.federation.overview.error-last-route` | Désactiver {provider} ne laisserait plus personne en mesure de se connecter. Créez d'abord un compte propriétaire avec mot de passe. |
| `console.federation.activate.error-failed` | L'activation n'a pas abouti. Rien n'a été modifié : réessayez. |

## 12. Mock identity provider (test tooling)

Not a customer screen: the stand-in for Keycloak's own hosted login page under
`VITE_AUTH_MODE=mock` (ADR-0007), gated out of every build that is not the mock one. Listed here,
not written inline, for the same reason every other string in this file is — a hand-written
sentence in a component is untranslated to every English reader with nothing failing.

| Key | Texte |
|---|---|
| `console.mockidp._.title` | Continuer vers {realm} |

---

## Changelog

- The product is named Kodera wherever the console speaks as the product: the tab title
  (`console.common.app-title`, now « Kodera » alone), the staff badge, the support team's label,
  the federation check-in and the messaging demo subtitle (UX audit OL-14). The login wordmark
  prints `console.common.product-name`, so the tab title can change without renaming the product.
  The legal entity keeps its name in `console.invoices.list.hint-issuer` alone: it issues the
  invoice.

- Merged with the design drop's owner-approved French copy: the drop's wording wins wherever both
  catalogues covered the same string, its keys are renamed into `console.<area>.<screen>.<key>`
  and mapped in [`MAPPING.md`](MAPPING.md), the navigation is the delivered six-item sidebar,
  a `console.home.*` section is added for the Accueil dashboard, and "instance" moves from the
  jargon list to the glossary.

- Initial version: full French catalogue for the shell, login, and the seven launch areas,
  including empty states, errors and confirmation dialogs.
- Keys added for the states the Core API contract makes reachable: second-factor required,
  tenant-state conflict, DNS `servfail` and an expired verification nonce, the suspension banner,
  a closed support request, three federation test outcomes, the stale acknowledgement count and
  the last-sign-in-route guard. `error-tier` now names the pack rather than a tier.

## Home recovery states

| Key | Copy |
|---|---|
| `console.home.overview.error-copy-failed` | Copie impossible. Sélectionnez l’adresse pour la copier. |
| `console.home.overview.title-space-state` | État de votre espace |
| `console.home.overview.state-upgrading` | Une mise à niveau de votre espace est en cours. |
| `console.home.overview.state-maintenance` | Une opération de maintenance est en cours sur votre espace. |
| `console.home.overview.state-suspended` | Votre espace est suspendu. Consultez son état ou écrivez-nous à {email}. |
| `console.home.overview.state-decommissioning` | La fermeture de votre espace est en cours. |
| `console.home.overview.state-deleted` | Votre espace a été supprimé. Pour toute question, écrivez-nous à {email}. |
| `console.home.overview.state-failed` | Une opération sur votre espace a échoué. Consultez son état ou écrivez-nous à {email}. |

## Status lifecycle recovery

| Key | Copy |
| --- | --- |
| `console.status.overview.title-state` | État de votre espace |
| `console.status.overview.state-ready` | Votre espace est prêt à vous être remis. |
| `console.status.overview.state-upgrading` | Une mise à jour de votre espace est en cours. |
| `console.status.overview.state-maintenance` | Une opération de maintenance est en cours sur votre espace. |
| `console.status.overview.state-suspended` | Votre espace est suspendu. Écrivez-nous à {email} pour connaître la suite. |
| `console.status.overview.state-decommissioning` | La fermeture de votre espace est en cours. |
| `console.status.overview.state-deleted` | Votre espace est fermé. |
| `console.status.overview.state-failed` | La dernière opération sur votre espace a échoué. Écrivez-nous à {email}. |
| `console.status.overview.state-last-operation` | Dernière opération signalée |
| `console.status.overview.state-health-unknown` | État des services indisponible |
| `console.status.overview.status-loading-subscription` | Chargement de votre formule |

## Messaging demo preview (demo tooling)

Not a customer screen, and not a messenger this repository implements. Tchap is La Suite’s
Matrix-based messaging service; Kodera installs and operates it for a customer
(`contracts/core-api.openapi.yaml`, `TenantApp.app`). These strings label a *picture* of that
application, shown so an owner can demonstrate the suite. The surface is gated out of every build
that is not the mock one, exactly like the mock identity provider above. The fictional people,
channels and messages the preview displays are data and live in
`src/features/messaging/demo-fixture.ts`; everything written around them is here.

The rows below themselves ship in every build, because the whole catalogue does — measured: 32
`console.messaging.demo.*` keys are present in an `oidc`/no-MSW bundle, exactly as the two
`console.mockidp` keys above already are. Unreachable strings in a JSON blob, not a screen: the
route, the surface and the fixture are what `scripts/check-production-bundle.sh` proves absent,
and no build that omits those can render a word of this section.

| Key | Texte |
|---|---|
| `console.messaging.demo.badge` | Aperçu de démonstration |
| `console.messaging.demo.title` | Messagerie Tchap |
| `console.messaging.demo.subtitle` | Messagerie de La Suite, installée et exploitée par Kodera pour {organisation} |
| `console.messaging.demo.notice` | Cet aperçu montre à quoi ressemble Tchap dans votre instance. Il n’est relié à aucune messagerie : les personnes, les canaux et les messages affichés sont fictifs. |
| `console.messaging.demo.navigation-label` | Canaux et salons de l’aperçu |
| `console.messaging.demo.channels-title` | Canaux |
| `console.messaging.demo.unread` | {count, plural, one {{count} message non lu} other {{count} messages non lus}} |
| `console.messaging.demo.rooms-title` | Salons — audio et visio |
| `console.messaging.demo.rooms-hint` | Ces salons restent ouverts en permanence : on y entre et on en sort sans réunion à organiser. |
| `console.messaging.demo.room-occupancy` | {count, plural, one {{count} personne sur {capacity}} other {{count} personnes sur {capacity}}} |
| `console.messaging.demo.room-empty` | Salon vide, {capacity} places |
| `console.messaging.demo.room-occupants-label` | Personnes présentes dans {room} |
| `console.messaging.demo.room-kind-audio` | Audio |
| `console.messaging.demo.room-kind-video` | Visio |
| `console.messaging.demo.room-kind-screen` | Écran partagé |
| `console.messaging.demo.state-speaking` | parle |
| `console.messaging.demo.state-muted` | micro coupé |
| `console.messaging.demo.state-sharing` | partage son écran |
| `console.messaging.demo.state-available` | disponible |
| `console.messaging.demo.state-listening` | à l’écoute |
| `console.messaging.demo.conversation-label` | Conversation du canal {channel} |
| `console.messaging.demo.members-title` | {count, plural, one {{count} membre} other {{count} membres}} |
| `console.messaging.demo.members-label` | Membres du canal {channel} |
| `console.messaging.demo.composer-label` | Message à {channel} |
| `console.messaging.demo.composer-hint` | Le champ est là pour montrer la mise en page ; cet aperçu n’envoie rien. |
| `console.messaging.demo.composer-send` | Envoyer |
| `console.messaging.demo.composer-sent` | Rien n’a été envoyé : cet aperçu n’est relié à aucune messagerie. |
| `console.messaging.demo.empty-title` | Canal absent de l’aperçu |
| `console.messaging.demo.empty-body` | Seul le canal {channel} est illustré ici. |

## Appearance

The Apparence page (`docs/specs/10-appearance.md`): the theme choice, reached from the account menu.

| Key | Copy |
|---|---|
| `console.shell.appearance.title` | Apparence |
| `console.shell.appearance.subtitle` | Thème de la console |
| `console.shell.appearance.hint-choice` | Le thème s’applique immédiatement à toute la console. Il est enregistré dans ce navigateur seulement : sur un autre appareil ou un autre navigateur, choisissez-le à nouveau. |
| `console.shell.appearance.label-theme` | Thème |
| `console.shell.appearance.label-system` | Automatique |
| `console.shell.appearance.hint-system` | le thème clair ou sombre, selon le réglage de votre appareil |
| `console.shell.appearance.label-ciel` | Ciel |
| `console.shell.appearance.hint-ciel` | le thème officiel, du verre sur un ciel clair |
| `console.shell.appearance.label-ciel-nuit` | Ciel nuit |
| `console.shell.appearance.hint-ciel-nuit` | le ciel de nuit, faible luminosité |
| `console.shell.appearance.label-light` | Clair |
| `console.shell.appearance.hint-light` | bureau, plein jour |
| `console.shell.appearance.label-dark` | Sombre |
| `console.shell.appearance.hint-dark` | faible luminosité, fin de journée |
| `console.shell.appearance.label-black` | Noir |
| `console.shell.appearance.hint-black` | écrans OLED, usage nocturne |
| `console.shell.appearance.warning-not-kept` | Ce navigateur n’a pas enregistré votre choix : il s’applique à cette page, pas au prochain chargement. Pour le conserver, autorisez ce site à enregistrer des données dans les réglages de votre navigateur. |

## Application cards

| Key | Text |
| --- | --- |
| `console.status.app.status-pending` | En préparation |
| `console.status.app.status-live` | Opérationnel |
| `console.status.app.status-degraded` | Service perturbé |
| `console.status.app.status-unavailable` | Indisponible |
| `console.status.app.status-maintenance` | En maintenance |
| `console.status.app.status-unknown` | État inconnu |
| `console.status.app.label-version` | Version {version} |

## Desktop page header

| Key | Text |
| --- | --- |
| `console.shell.header.a11y-label` | En-tête de la page |
| `console.shell.header.action-hide-navigation` | Masquer la navigation |
| `console.shell.header.action-show-navigation` | Afficher la navigation |

## Billing summary blocks

| Key | Text |
| --- | --- |
| `console.invoices.summary.title-address` | Adresse de facturation |
| `console.invoices.summary.title-payment` | Moyens de paiement |
| `console.invoices.summary.empty-address` | Adresse de facturation non renseignée. |
| `console.invoices.summary.loading-address` | Chargement de l’adresse de facturation |
| `console.invoices.summary.label-next-invoice` | Prochaine facture |

## Theme codes and polls

| Key | Text |
| --- | --- |
| `console.appearance.theme.error-too-long` | Code refusé : un code de thème fait au plus 2048 octets. |
| `console.appearance.theme.error-prefix` | Code refusé : il doit commencer par kodera-theme:v1: |
| `console.appearance.theme.error-base64` | Code refusé : l’encodage base64 n’est pas canonique. |
| `console.appearance.theme.error-utf8` | Code refusé : le contenu n’est pas de l’UTF-8 valide. |
| `console.appearance.theme.error-json` | Code refusé : le contenu n’est pas un JSON valide. |
| `console.appearance.theme.error-duplicate-field` | Code refusé : un champ apparaît deux fois. |
| `console.appearance.theme.error-unknown-field` | Code refusé : il contient un champ inconnu. |
| `console.appearance.theme.error-missing-field` | Code refusé : un champ obligatoire manque. |
| `console.appearance.theme.error-field-type` | Code refusé : un champ n’a pas le type attendu. |
| `console.appearance.theme.error-version` | Code refusé : seule la version v=1 est prise en charge. |
| `console.appearance.theme.error-id` | Thème refusé : l’identifiant compte 1 à 64 caractères a-z, 0-9 ou tiret. |
| `console.appearance.theme.error-name` | Thème refusé : le nom compte 1 à 64 octets, sans espace en bordure ni caractère de contrôle. |
| `console.appearance.theme.error-author` | Thème refusé : l’auteur compte 1 à 64 octets, sans espace en bordure ni caractère de contrôle. |
| `console.appearance.theme.error-base-mode` | Thème refusé : le mode de base est light, dark ou black. |
| `console.appearance.theme.error-colour` | Thème refusé : chaque couleur s’écrit rgb(r, g, b), avec des entiers de 0 à 255. |

## Docs channel panel

| Key | Text |
| --- | --- |
| `console.docs.panel.title` | Docs — Documents collaboratifs |
| `console.docs.panel.label-active-channel` | Salon actif : |
| `console.docs.panel.status-in-development` | En développement |
| `console.docs.panel.region-label` | Document collaboratif actif |
| `console.docs.panel.default-pad-title` | Notes — {channel} |
| `console.docs.panel.action-copy-link` | Copier le lien |
| `console.docs.panel.action-copy-link-named` | Copier le lien du document {title} |
| `console.docs.panel.label-link-copied` | Lien copié |
| `console.docs.panel.action-open` | Ouvrir dans Docs ↗ |
| `console.docs.panel.action-open-named` | Ouvrir {title} dans Docs — nouvel onglet |
| `console.docs.panel.editor-title` | Brouillon de notes |
| `console.docs.panel.editor-notice` | La co-édition en direct est en développement : ce brouillon reste dans cet onglet et n’est partagé avec personne. |
| `console.docs.panel.editor-label` | Brouillon de notes du salon |
| `console.docs.panel.draft-initial` | Brouillon local, non partagé |
| `console.docs.panel.draft-edited` | Brouillon modifié, non partagé |
| `console.docs.panel.draft-kept` | Brouillon conservé pour {title}, non partagé |
| `console.docs.panel.draft-heading` | Compte-rendu — {channel} |
| `console.docs.panel.draft-first-item` | Actions et décisions d’équipe à consigner |
| `console.docs.panel.action-insert-heading` | Titre H2 |
| `console.docs.panel.snippet-heading` | Nouvelle section |
| `console.docs.panel.action-insert-action` | Point d’action |
| `console.docs.panel.snippet-action` | Point d’action à suivre |
| `console.docs.panel.action-insert-decision` | Décision |
| `console.docs.panel.snippet-decision` | Décision validée en séance. |
| `console.docs.panel.action-keep-draft` | Conserver le brouillon |
| `console.docs.panel.pads-count` | Documents liés au salon ({count}) |
| `console.docs.panel.pads-label` | Documents du salon |
| `console.docs.panel.label-new-pad` | Nouveau document collaboratif |
| `console.docs.panel.placeholder-new-pad` | Ordre du jour, compte-rendu… |
| `console.docs.panel.action-create-pad` | Créer le pad |
| `console.docs.collab.tree-title` | Pages de l’espace |
| `console.docs.collab.action-new-page` | Nouvelle page |
| `console.docs.collab.action-new-subpage` | Ajouter une sous-page |
| `console.docs.collab.label-parent-page` | Page parente |
| `console.docs.collab.option-root-page` | Racine de l’espace |
| `console.docs.collab.action-move-up` | Monter la page |
| `console.docs.collab.action-move-down` | Descendre la page |
| `console.docs.share.choose-subteam` | Choisir une sous-équipe… |
| `console.docs.share.readonly` | Seuls les éditeurs peuvent gérer les accès des sous-équipes. |
| `console.docs.share.saved` | Les accès des sous-équipes ont été mis à jour. |
| `console.docs.share.subteams` | Accès des sous-équipes |
| `console.docs.share.loading` | Chargement des accès des sous-équipes… |
| `console.docs.share.unavailable` | Les accès à ce document sont indisponibles. Fermez puis rouvrez le partage pour réessayer. |
| `console.docs.share.roles-unavailable` | La liste des sous-équipes est indisponible. Vous pouvez consulter les accès existants. |
| `console.docs.share.conflict` | Les accès ont changé depuis votre dernière consultation. La liste est actualisée ; vérifiez-la avant de réessayer. |
| `console.docs.share.save-failed` | La modification de l’accès n’a pas pu être enregistrée. Réessayez dans un instant. |
| `console.docs.share.empty` | Aucun accès direct accordé à une sous-équipe. |
| `console.docs.share.editor` | Éditeur |
| `console.docs.share.viewer` | Lecteur |
| `console.docs.share.grant-level` | Accès de {mention} |
| `console.docs.share.revoke-label` | Révoquer {mention} |
| `console.docs.share.revoke` | Révoquer |
| `console.docs.share.subteam` | Sous-équipe |
| `console.docs.share.level` | Niveau d’accès |
| `console.docs.share.grant` | Accorder l’accès |
| `console.docs.collab.action-delete-page` | Supprimer la page |
| `console.docs.collab.template-blank` | Page vierge |
| `console.docs.collab.template-spec` | Spécification |
| `console.docs.collab.template-adr` | Décision d’architecture |
| `console.docs.collab.template-meeting-notes` | Compte-rendu de réunion |
| `console.docs.collab.template-runbook` | Procédure d’exploitation |
| `console.docs.collab.mode-markdown` | Source Markdown |
| `console.docs.collab.mode-blocks` | Éditeur collaboratif |
| `console.docs.collab.editor-aria-label` | Contenu du document collaboratif |
| `console.docs.collab.editor-loading` | Chargement de l’éditeur collaboratif… |
| `console.docs.collab.editor-placeholder` | Saisissez / pour insérer un bloc ou [[ pour lier une page… |
| `console.docs.collab.status-synced` | Synchronisé en direct |
| `console.docs.collab.status-connecting` | Connexion en cours… |
| `console.docs.collab.status-reconnecting` | Reconnexion en cours… |
| `console.docs.collab.status-offline` | Hors ligne · modifications conservées sur cet appareil |
| `console.docs.collab.status-local` | Édition locale |
| `console.docs.collab.status-readonly` | Lecture seule |
| `console.docs.collab.banner-readonly` | Vous consultez ce document en lecture seule. Demandez un accès d’édition pour le modifier. |
| `console.docs.collab.presence-label` | Collaborateurs actifs |
| `console.docs.collab.presence-count` | {count, plural, one {{count} personne présente} other {{count} personnes présentes}} |
| `console.docs.collab.slash-menu-label` | Insérer un bloc |
| `console.docs.collab.slash-empty` | Aucun bloc ne correspond. |
| `console.docs.collab.block-h1` | Titre 1 |
| `console.docs.collab.block-h2` | Titre 2 |
| `console.docs.collab.block-h3` | Titre 3 |
| `console.docs.collab.block-bullet` | Liste à puces |
| `console.docs.collab.block-ordered` | Liste numérotée |
| `console.docs.collab.block-task` | Liste de tâches |
| `console.docs.collab.block-callout` | Encadré |
| `console.docs.collab.block-quote` | Citation |
| `console.docs.collab.block-divider` | Séparateur |
| `console.docs.collab.block-code` | Bloc de code |
| `console.docs.collab.block-table` | Tableau |
| `console.docs.collab.block-diagram` | Diagramme |
| `console.docs.collab.table-add-row` | Ajouter une ligne |
| `console.docs.collab.table-add-column` | Ajouter une colonne |
| `console.docs.collab.diagram-label` | Aperçu du diagramme |
| `console.docs.collab.diagram-source-label` | Définition du diagramme |
| `console.docs.collab.diagram-toggle-source` | Modifier le diagramme |
| `console.docs.collab.diagram-hide-source` | Masquer la source |
| `console.docs.collab.wikilink-menu-label` | Lier une page de l’espace |
| `console.docs.collab.wikilink-empty` | Aucune page ne correspond. |
| `console.docs.collab.wikilink-open` | Ouvrir la page {title} |
| `console.docs.collab.backlinks-title` | Pages liées à ce document |
| `console.docs.collab.backlinks-empty` | Aucune autre page ne pointe vers ce document pour l’instant. |
| `console.docs.collab.error-max-depth` | La profondeur maximale de 16 niveaux est atteinte. Choisissez une page parente plus haute. |
| `console.docs.collab.error-cycle` | Une page ne peut pas être déplacée sous elle-même ni sous l’une de ses sous-pages. |
| `console.docs.collab.error-delete-has-children` | Cette page contient des sous-pages. Déplacez ou supprimez d’abord ses sous-pages. |
| `console.docs.collab.error-save` | Vos modifications n’ont pas pu être enregistrées sur le serveur. Réessayez dans un instant. |
| `console.docs.collab.empty-workspace` | Aucune page dans cet espace pour l’instant. Choisissez un modèle pour créer la première. |
| `console.docs.collab.error-version-conflict` | Un autre membre a enregistré cette page pendant votre saisie. Votre brouillon est intact ici : rechargez la dernière version pour la lire, ou enregistrez votre brouillon comme nouvelle page. |
| `console.docs.collab.error-version-required` | Votre modification est partie sans la version de la page : elle n’a pas été enregistrée et votre brouillon est intact ici. Rechargez la dernière version — le prochain enregistrement partira avec la version à jour. |
| `console.docs.collab.action-reload-latest` | Recharger la dernière version |
| `console.docs.collab.action-save-draft-as-page` | Enregistrer mon brouillon comme nouvelle page |
| `console.docs.collab.notice-draft-saved-as-page` | Votre brouillon est conservé dans une nouvelle page : {title}. |
| `console.docs.collection.error-version-conflict` | Un autre membre a modifié cette entrée pendant votre saisie. Rechargez la collection pour récupérer sa version actuelle, puis réappliquez votre changement. |
| `console.docs.collection.error-version-required` | Votre modification est partie sans la version de l’entrée : elle n’a pas été enregistrée. Rechargez la collection, puis réappliquez votre changement — il sera envoyé avec la version à jour. |
| `console.docs.collection.action-reload` | Recharger la collection |

## Workspace

| Key | Text |
| --- | --- |
| `console.workspace._.title` | Espace de travail |
| `console.workspace.sidebar.title` | Salons |
| `console.workspace.sidebar.empty-category` | Aucun salon pour l’instant. |
| `console.workspace.sidebar.action-switch-organisation` | {name}, changer d’organisation |
| `console.workspace.search.action-open` | Rechercher |
| `console.workspace.search.label-shortcut` | Ctrl K |
| `console.workspace.search.label-shortcut-mac` | ⌘ K |
| `console.workspace.search.title` | Aller à un salon |
| `console.workspace.search.label-query` | Nom du salon |
| `console.workspace.search.label-results` | Salons trouvés |
| `console.workspace.search.label-audio` | Salon audio |
| `console.workspace.search.label-empty` | Aucun salon ne porte ce nom. |
| `console.workspace.category.general` | Général |
| `console.workspace.category.team` | Équipe |
| `console.workspace.channel.welcome` | bienvenue |
| `console.workspace.channel.general` | général |
| `console.workspace.channel.lounge` | détente |
| `console.workspace.channel.proximity` | proximité |
| `console.workspace.channel.body-empty` | La messagerie n’est pas disponible pour votre organisation. |
| `console.workspace.channel.body-open` | Ouvrez vos messages pour lire et écrire dans vos salons. |
| `console.workspace.channel.body-opening` | Ouverture de vos messages… |
| `console.workspace.channel.label-archived` | Archivé |
| `console.workspace.channel.label-preparing` | En préparation |
| `console.workspace.channel.label-arriving` | Vos salons arrivent… |
| `console.workspace.channel.label-read-only` | Salon en lecture seule |
| `console.workspace.channel.label-join-refused` | Ce salon est sur invitation. Demandez à un administrateur de vous y ajouter. |
| `console.workspace.channel.title-not-found` | Ce salon n’est pas disponible |
| `console.workspace.setup.title-preparing` | Votre espace de travail est en préparation |
| `console.workspace.setup.banner-preparing` | Votre espace se prépare. Vous pourrez y écrire dès qu’il sera prêt. |
| `console.workspace.setup.body-preparing` | Cette page se met à jour d’elle-même. Vous pouvez la quitter et revenir plus tard. |
| `console.workspace.setup.title-confirming-owner` | Nous confirmons votre rôle de propriétaire |
| `console.workspace.setup.body-confirming-owner` | Nous allons vous contacter pour confirmer que vous êtes le propriétaire de l’organisation. Votre espace de travail sera prêt ensuite. |
| `console.workspace.setup.title-failed` | La préparation de votre espace de travail s’est arrêtée |
| `console.workspace.setup.body-failed` | Notre équipe est prévenue et s’en occupe ; vous n’avez rien à faire. |
| `console.workspace.setup.title-ready` | Votre espace de travail est prêt à être créé |
| `console.workspace.setup.body-ready` | Nous créerons les catégories et les salons de départ de votre organisation. |
| `console.workspace.setup.action-create` | Créer l’espace de travail |
| `console.workspace.setup.status-creating` | Création de l’espace de travail… |
| `console.shell.rail.title-workspace` | Messages |
| `console.workspace.setup.title-not-created` | Votre espace de travail n’a pas encore été créé |
| `console.workspace.setup.body-not-created` | Un propriétaire ou un administrateur de votre organisation peut le créer. |
| `console.workspace.setup.label-request-id` | Identifiant de la requête : {requestId} |

## Invitation entry recovery

| Key | Text |
| --- | --- |
| `console.entry.recovery.title` | La suite de votre demande est indisponible |
| `console.entry.recovery.body` | Nous ne pouvons pas poursuivre votre demande sur cette page. |
| `console.entry.recovery.restart` | Si vous avez reçu une invitation, rouvrez le lien d’origine. |
| `console.entry.recovery.support` | Si vous avez besoin d’aide, écrivez-nous à {email}. |

## First-owner claim

Source: `docs/specs/09-owner-claim.md`, behind `VITE_FIRST_OWNER_JOURNEY`.

| Key | Text |
| --- | --- |
| `console.claim.landing.eyebrow` | Invitation Kodera |
| `console.claim.landing.busy` | Un instant… |
| `console.claim.landing.sign-in` | Connectez-vous avec le compte invité pour devenir propriétaire de votre organisation |
| `console.claim.landing.action-sign-in` | Se connecter |
| `console.claim.landing.signing-in` | Une fenêtre de connexion est ouverte. Terminez la connexion dans cette fenêtre. |
| `console.claim.landing.action-cancel` | Annuler |
| `console.claim.landing.ready` | Confirmez que vous devenez propriétaire de votre organisation |
| `console.claim.landing.action-confirm` | Devenir propriétaire |
| `console.claim.landing.retry` | La confirmation n’a pas abouti. Réessayez dans un instant. |
| `console.claim.landing.missing` | Rouvrez le lien de votre invitation pour continuer |
| `console.claim.landing.not-ready` | Votre organisation est encore en préparation. Rouvrez le lien un peu plus tard. |
| `console.claim.landing.expired` | Cette invitation a expiré. Demandez-nous un nouveau lien. |
| `console.claim.landing.revoked` | Cette invitation a été annulée. Demandez-nous un nouveau lien. |
| `console.claim.landing.consumed` | Cette invitation a déjà été utilisée. Connectez-vous normalement. |
| `console.claim.landing.mismatch` | Connectez-vous avec le compte qui a reçu l’invitation |
| `console.claim.landing.mfa` | Activez la double authentification, puis rouvrez le lien de votre invitation |
| `console.claim.landing.contact` | Vérifiez votre adresse e-mail, puis rouvrez le lien de votre invitation |
| `console.claim.landing.failed` | Nous n’avons pas pu confirmer votre invitation. Rouvrez le lien ou écrivez-nous à {email}. |
| `console.claim.landing.confirmed` | Votre invitation est confirmée. Continuez pour choisir votre offre. |
| `console.claim.landing.action-continue` | Continuer |
| `console.claim.landing.unknown` | Ce lien d’invitation n’est pas valide. Vérifiez-le, ou écrivez-nous à {email}. |


## Invitation acceptance

| Key | Text |
| --- | --- |
| `console.invitation.accept.eyebrow` | Invitation Kodera |
| `console.invitation.accept.busy` | Un instant… |
| `console.invitation.accept.sign-in` | Vous êtes invité à rejoindre {name}. Connectez-vous avec le compte créé pour vous. |
| `console.invitation.accept.action-sign-in` | Se connecter |
| `console.invitation.accept.signing-in` | Une fenêtre de connexion est ouverte. Terminez la connexion dans cette fenêtre. |
| `console.invitation.accept.action-cancel` | Annuler |
| `console.invitation.accept.ready` | Rejoignez {name} pour accéder à son espace |
| `console.invitation.accept.action-accept` | Rejoindre {name} |
| `console.invitation.accept.retry` | L’acceptation n’a pas abouti. Réessayez dans un instant. |
| `console.invitation.accept.check-retry` | Nous n’avons pas pu vérifier ce lien d’invitation. Réessayez dans un instant. |
| `console.invitation.accept.action-retry` | Réessayer |
| `console.invitation.accept.member` | Vous êtes déjà membre de {name} |
| `console.invitation.accept.unusable` | Cette invitation ne peut pas être utilisée. Contactez la personne qui vous a invité(e). |
| `console.invitation.accept.action-open` | Ouvrir l’accueil |
| `console.invitation.accept.action-open-workspace` | Ouvrir les messages |
| `console.invitation.accept.missing` | Rouvrez le lien de votre invitation pour continuer |
| `console.invitation.accept.invalid` | Ce lien d’invitation n’est pas valide. Vérifiez-le, ou demandez une nouvelle invitation. |
| `console.invitation.accept.unknown` | Cette invitation n’existe pas ou a déjà été utilisée. Demandez une nouvelle invitation. |
| `console.invitation.accept.gone` | Cette invitation a expiré ou a été retirée. Demandez une nouvelle invitation. |
| `console.invitation.accept.failed` | Nous n’avons pas pu confirmer votre invitation. Rouvrez le lien ou écrivez-nous à {email}. |

## Espace live entry

Source: `src/features/workspace/OpenEspace.tsx`, the way from the workspace's layout into the live
workspace, offered where the deployment names a matrix domain.

| Key | Text |
| --- | --- |
| `console.workspace.live.action-open` | Ouvrir les messages |
| `console.workspace.live.document-title` | Espace — {app} |
| `console.workspace.live.document-title-unread` | ({count}) Espace — {app} |
| `console.workspace.live.problem-unreachable` | La messagerie est injoignable pour le moment. Vérifiez votre connexion, puis réessayez. |
| `console.workspace.live.problem-access-ended` | Vous n’avez plus accès à cet espace de travail. |
| `console.workspace.live.problem-try-later` | Réessayez dans un instant. |
| `console.workspace.live.problem-unavailable` | La messagerie ne peut pas s’ouvrir pour votre organisation pour le moment. Réessayez plus tard ; si cela persiste, écrivez-nous à {email}. |

## Espace audio rooms

Source: `src/features/espace/EspaceLiveView.tsx`, the call dock and the audio rooms of the sidebar.

| Key | Text |
| --- | --- |
| `console.workspace.audio.label-dock` | Appel en cours |
| `console.workspace.audio.status-connecting` | Connexion… |
| `console.workspace.audio.status-connected` | Connecté |
| `console.workspace.audio.status-reconnecting` | Reconnexion… |
| `console.workspace.audio.status-listen-only` | Connecté · écoute seule |
| `console.workspace.audio.label-listen-only` | écoute seule |
| `console.workspace.audio.label-arriving` | Vos salons arrivent… |
| `console.workspace.audio.label-join-refused` | sur invitation |
| `console.workspace.audio.action-mute` | Couper le micro |
| `console.workspace.audio.action-unmute` | Réactiver le micro |
| `console.workspace.audio.action-deafen` | Couper le son |
| `console.workspace.audio.action-undeafen` | Réactiver le son |
| `console.workspace.audio.action-leave` | Quitter |
| `console.workspace.audio.action-retry` | Réessayer |
| `console.workspace.audio.action-dismiss` | Fermer |
| `console.workspace.audio.action-start-audio` | Activer le son |
| `console.workspace.audio.label-playback-blocked` | Votre navigateur retient le son de l’appel. |
| `console.workspace.audio.problem-forbidden` | Vous n’avez plus accès à ce salon. |
| `console.workspace.audio.problem-unavailable` | L’audio est indisponible pour le moment. Réessayez dans un instant. |
| `console.workspace.audio.problem-network` | Le salon audio est injoignable. Vérifiez votre connexion, puis réessayez. |
| `console.workspace.audio.problem-unauthenticated` | Votre session de messagerie a expiré. Reconnectez-vous pour rejoindre le salon. |
| `console.workspace.audio.problem-removed` | L’appel s’est arrêté : vous n’avez plus accès à ce salon. |
| `console.workspace.audio.problem-room-closed` | L’appel s’est arrêté : ce salon audio a été fermé. |
| `console.workspace.audio.problem-elsewhere` | L’appel continue dans un autre onglet. |
| `console.workspace.audio.problem-connection-lost` | La connexion à l’appel a été perdue. Rejoignez le salon pour reprendre. |
| `console.workspace.audio.problem-microphone` | Votre micro est inaccessible. Autorisez-le dans votre navigateur, puis réactivez-le. |
| `console.workspace.audio.problem-microphone-denied` | Le micro est bloqué pour ce site ou par votre système. Autorisez-le, puis réactivez-le. |
| `console.workspace.audio.problem-microphone-missing` | Aucun micro n’est détecté. Branchez-en un, puis réactivez-le. |
| `console.workspace.audio.problem-microphone-in-use` | Votre micro est utilisé par une autre application. Fermez-la, puis réactivez-le. |
| `console.workspace.audio.action-settings` | Réglages audio |
| `console.workspace.audio.label-input` | Micro |
| `console.workspace.audio.label-output` | Sortie audio |
| `console.workspace.audio.option-default` | Par défaut du système |
| `console.workspace.audio.option-input-unnamed` | Micro {index} |
| `console.workspace.audio.option-output-unnamed` | Sortie {index} |
| `console.workspace.audio.label-output-unsupported` | Votre navigateur joue le son sur la sortie du système. |
| `console.workspace.audio.label-input-level` | Niveau du micro |
| `console.workspace.audio.label-input-missing` | Le micro choisi n’est pas branché : celui par défaut est utilisé. |
| `console.workspace.audio.action-test-sound` | Tester le son |
| `console.workspace.audio.problem-test-sound` | Le son de test n’a pas pu être joué sur cette sortie. Choisissez-en une autre, puis réessayez. |
| `console.workspace.audio.problem-microphone-stuck` | Votre micro n’a pas pu être coupé : l’appel a été arrêté pour que personne ne vous entende. |
| `console.workspace.audio.action-camera-on` | Activer la caméra |
| `console.workspace.audio.action-camera-off` | Couper la caméra |
| `console.workspace.audio.action-screen-on` | Partager l’écran |
| `console.workspace.audio.action-screen-off` | Arrêter le partage d’écran |
| `console.workspace.audio.label-stage` | Vidéo de l’appel |
| `console.workspace.audio.label-camera-of` | Caméra de {name} |
| `console.workspace.audio.label-screen-of` | Écran partagé par {name} |
| `console.workspace.audio.label-your-camera` | Votre caméra |
| `console.workspace.audio.label-your-screen` | Votre écran partagé |
| `console.workspace.audio.action-spotlight` | Mettre en avant |
| `console.workspace.audio.action-unspotlight` | Ne plus mettre en avant |
| `console.workspace.audio.action-picture-in-picture` | Ouvrir en image dans l’image |
| `console.workspace.audio.action-dock-stage` | Réduire la vidéo en vignette |
| `console.workspace.audio.action-expand-stage` | Agrandir la vidéo |
| `console.workspace.audio.problem-camera` | La caméra n’a pas pu démarrer. |
| `console.workspace.audio.problem-camera-denied` | Le navigateur refuse la caméra à Kodera. Autorisez-la dans les réglages du site, puis réessayez. |
| `console.workspace.audio.problem-camera-missing` | Aucune caméra n’est branchée. |
| `console.workspace.audio.problem-camera-in-use` | La caméra est utilisée par une autre application. |
| `console.workspace.audio.problem-screen` | L’écran n’a pas pu être partagé. |
| `console.workspace.audio.problem-video-forbidden` | Dans ce salon, vous pouvez écouter mais pas prendre la parole : ni caméra ni partage d’écran. |
| `console.workspace.audio.label-rejoin-waiting` | Connexion perdue. Nouvelle tentative bientôt (essai {attempt} sur {attempts}). |
| `console.workspace.audio.label-rejoin-trying` | Reconnexion (essai {attempt} sur {attempts})… |
| `console.workspace.audio.label-rejoin-offline` | Hors ligne : la reconnexion attend le retour du réseau. |
| `console.workspace.audio.label-rejoin-gave-up` | La connexion n’a pas pu être rétablie. |
| `console.workspace.audio.label-resuming` | Connexion instable : reprise en cours… |
| `console.workspace.audio.action-rejoin-now` | Réessayer maintenant |
| `console.workspace.audio.label-input-mode` | Prise de parole |
| `console.workspace.audio.option-voice` | Micro ouvert |
| `console.workspace.audio.option-push-to-talk` | Appuyer pour parler |
| `console.workspace.audio.hint-push-to-talk` | Maintenez la touche située sous la touche d’échappement (² sur un clavier français) pour parler. |
| `console.workspace.audio.label-noise-suppression` | Réduction du bruit |
| `console.workspace.audio.status-push-to-talk` | Appuyer pour parler |
| `console.workspace.audio.label-already-here` | Déjà dans le salon |
| `console.workspace.audio.confirm-leave-title` | Quitter l’appel ? |
| `console.workspace.audio.confirm-leave-body` | Quitter cette page mettra fin à votre appel. Les autres personnes restent dans le salon. |
| `console.workspace.audio.action-confirm-leave` | Quitter l’appel |
| `console.workspace.audio.action-stay` | Rester dans l’appel |
| `console.workspace.audio.action-detach` | Fenêtre flottante |
| `console.workspace.audio.action-redock` | Rattacher à la barre latérale |
| `console.workspace.audio.action-open-stage` | Ouvrir la scène d’appel |
| `console.workspace.audio.action-full-stage` | Plein panneau |
| `console.workspace.audio.action-split-stage` | Afficher avec la discussion |
| `console.workspace.audio.action-mirror-on` | Activer l’effet miroir |
| `console.workspace.audio.action-mirror-off` | Désactiver l’effet miroir |
| `console.workspace.audio.quality-excellent` | Connexion excellente |
| `console.workspace.audio.quality-good` | Bonne connexion |
| `console.workspace.audio.quality-poor` | Connexion faible |
| `console.workspace.audio.quality-lost` | Connexion interrompue |
| `console.workspace.audio.quality-unknown` | Qualité de connexion en mesure |

## Workspace message actions

| Key | Text |
|---|---|
| `console.workspace.message.actions-label` | Actions du message de {author} à {time} |
| `console.workspace.message.action-react` | Réagir 👍 |
| `console.workspace.message.action-add-reaction` | Ajouter une réaction |
| `console.workspace.message.reaction-palette-label` | Réactions rapides |
| `console.workspace.message.action-react-with` | Réagir avec {emoji} |
| `console.workspace.message.action-reply` | Répondre |
| `console.workspace.message.action-open-thread` | Ouvrir le fil |
| `console.workspace.message.action-edit` | Modifier |
| `console.workspace.message.action-delete` | Supprimer |
| `console.workspace.message.action-pin` | Épingler |
| `console.workspace.message.action-unpin` | Désépingler |

## Workspace pins, search and Kodera emoji

| Key | Text |
|---|---|
| `console.workspace.pins.action-open` | Messages épinglés ({count}) |
| `console.workspace.pins.title` | Messages épinglés |
| `console.workspace.pins.empty` | Aucun message épinglé dans ce salon. Épinglez-en un depuis son menu « ··· ». |
| `console.workspace.pins.not-loaded` | Message plus ancien que l’historique chargé. |
| `console.workspace.find.action-open` | Rechercher dans ce salon |
| `console.workspace.find.field-label` | Mots à chercher |
| `console.workspace.find.hint` | Dans les messages chargés, sans tenir compte des accents ni des majuscules. |
| `console.workspace.find.empty` | Aucun message chargé ne contient ces mots. |
| `console.workspace.find.count-results` | {count, plural, one {{count} message trouvé} many {{count} messages trouvés} other {{count} messages trouvés}} |
| `console.workspace.find.label-more` | Seuls les {count} plus récents sont listés. |
| `console.workspace.composer.label-kodera-emoji` | Émojis Kodera |

## Live workspace message controls

| Key | Text |
|---|---|
| `console.workspace.message.label-edited` | (modifié) |
| `console.workspace.message.label-deleted` | Message supprimé |
| `console.workspace.message.label-mentions-you` | Vous mentionne |
| `console.workspace.message.label-reply` | En réponse à |
| `console.workspace.message.reply-banner` | En réponse à <author/> |
| `console.workspace.message.status-sending` | Envoi en cours… |
| `console.workspace.message.status-failed` | Échec de l’envoi |
| `console.workspace.message.reaction-label` | {emoji} {count} |
| `console.workspace.message.reaction-mine` | {emoji} {count}, vous avez réagi |
| `console.workspace.message.session-expired` | Votre session de messagerie a expiré. |
| `console.workspace.message.action-reconnect` | Se reconnecter |
| `console.workspace.thread.count-replies` | {count, plural, one {{count} réponse} many {{count} réponses} other {{count} réponses}} |
| `console.workspace.thread.title` | Fil de discussion |
| `console.workspace.thread.label-replies` | Réponses |
| `console.workspace.thread.composer-label` | Répondre au fil |
| `console.workspace.thread.composer-placeholder` | Répondre au fil… |
| `console.workspace.thread.action-reply` | Répondre |
| `console.workspace.composer.reply-cancel` | Annuler la réponse |
| `console.workspace.composer.edit-label` | Modification du message |
| `console.workspace.composer.edit-cancel` | Annuler la modification |
| `console.workspace.composer.label-mention-list` | Membres à mentionner |
| `console.workspace.composer.label-message` | Message dans #{channel} |
| `console.workspace.composer.placeholder-message` | Écrire dans #{channel} |
| `console.workspace.composer.label-direct` | Message à {name} |
| `console.workspace.composer.placeholder-direct` | Écrire à {name} |
| `console.workspace.composer.action-save` | Enregistrer |
| `console.workspace.composer.action-send` | Envoyer |
| `console.workspace.composer.action-mention` | Mentionner |
| `console.workspace.composer.action-emoji` | Insérer un émoji |
| `console.workspace.composer.label-emoji-palette` | Émojis |
| `console.workspace.composer.action-insert-emoji` | Insérer {emoji} |
| `console.workspace.composer.label-emoji-list` | Émojis correspondants |
| `console.workspace.composer.format-bold` | Gras |
| `console.workspace.composer.format-italic` | Italique |
| `console.workspace.composer.format-strike` | Barré |
| `console.workspace.composer.format-code` | Code en ligne |
| `console.workspace.composer.format-code-block` | Bloc de code |
| `console.workspace.composer.format-bullet` | Liste à puces |
| `console.workspace.composer.format-quote` | Citation |
| `console.workspace.composer.format-link` | Insérer un lien |
| `console.workspace.composer.link-title` | Ajouter un lien |
| `console.workspace.composer.link-text` | Texte affiché |
| `console.workspace.composer.link-url` | Adresse |
| `console.workspace.composer.link-insert` | Insérer le lien |
| `console.workspace.composer.link-invalid` | Saisissez une adresse web commençant par https:// ou http://. |
| `console.workspace.composer.action-attach` | Joindre des fichiers |
| `console.workspace.composer.action-command` | Commandes |
| `console.workspace.composer.upload-failed` | Échec de l’envoi |
| `console.workspace.composer.upload-retry` | Réessayer l’envoi de {name} |
| `console.workspace.composer.upload-remove` | Retirer {name} |
| `console.workspace.passport.dm-label` | Message à {name} |
| `console.workspace.passport.dm-placeholder` | Écrire à {name} |
| `console.workspace.passport.dm-send` | Envoyer à {name} |
| `console.workspace.passport.dm-sent` | Message envoyé en conversation privée. |
| `console.workspace.passport.dm-error` | Le message n’a pas pu être envoyé. Réessayez. |
| `console.workspace.passport.onboarding-title` | Votre passeport Kodera |
| `console.workspace.passport.onboarding-description` | Choisissez comment les autres membres vous reconnaissent : votre nom, votre photo et quelques mots. |
| `console.workspace.passport.field-name` | Nom affiché |
| `console.workspace.passport.error-name` | Saisissez le nom sous lequel les autres membres vous verront. |
| `console.workspace.passport.field-avatar` | Photo de profil |
| `console.workspace.passport.avatar-drop` | Déposez une image PNG, JPEG ou WebP, ou choisissez-en une |
| `console.workspace.passport.error-avatar` | Cette image ne peut pas servir de photo. Choisissez un PNG, JPEG ou WebP de moins de 2 Mo. |
| `console.workspace.passport.field-accent` | Couleur de bannière |
| `console.workspace.passport.accent-option` | Couleur {number} |
| `console.workspace.passport.field-bio` | Statut ou courte bio |
| `console.workspace.passport.field-tags` | Étiquettes, séparées par des virgules |
| `console.workspace.passport.error-save` | Le passeport n’a pas pu être enregistré. Réessayez. |
| `console.workspace.passport.action-later` | Plus tard |
| `console.workspace.passport.action-save` | Enregistrer mon passeport |
| `console.workspace.passport.preview-label` | Aperçu de votre passeport |
| `console.workspace.passport.preview-name` | Votre nom |
| `console.workspace.channel-menu.label` | Actions pour #{channel} |
| `console.workspace.channel-menu.action-settings` | Paramètres du salon |
| `console.workspace.channel-menu.action-mute` | Mettre en sourdine |
| `console.workspace.channel-menu.action-unmute` | Réactiver les notifications |
| `console.workspace.channel-menu.action-invite` | Inviter |
| `console.workspace.channel-menu.action-copy-link` | Copier le lien |
| `console.workspace.channel-menu.action-permissions` | Permissions |
| `console.workspace.channel-menu.announce-copied` | Lien de #{channel} copié |
| `console.workspace.channel-menu.announce-copy-failed` | Le lien n’a pas pu être copié. |
| `console.workspace.channel-invite.advanced` | Liens Matrix avancés |
| `console.workspace.channel-invite.qr-alt` | Code QR du lien vers #{channel} |
| `console.workspace.channel-invite.qr-unavailable` | Le code QR n’a pas pu être généré. Copiez le lien. |
| `console.workspace.arrivals.label` | Arrivée de {name} |
| `console.workspace.arrivals.title` | {name} vient d’arriver |
| `console.workspace.arrivals.body` | Souhaitez-lui la bienvenue ! |
| `console.workspace.arrivals.action-wave` | Saluer {name} |
| `console.workspace.arrivals.action-waved` | Vous avez salué {name} |
| `console.workspace.directs.rail-title` | Messages privés |
| `console.workspace.directs.header-offline` | Hors ligne |
| `console.workspace.directs.welcome-title` | Conversation privée avec {name} |
| `console.workspace.directs.live-empty` | Ceci est le début de votre conversation privée avec @{name}. |
| `console.workspace.directs.history-start` | Début de votre conversation privée avec {name} |
| `console.workspace.notifications.label-mentioned-rooms` | Salons où vous êtes mentionné |
| `console.workspace.notifications.mention-room` | {channel} — mentions : {count} |
| `console.workspace.directs.rail-unread` | {count, plural, one {{count} message non lu} many {{count} messages non lus} other {{count} messages non lus}} |
| `console.workspace.shortcuts.announce-channel` | Salon #{channel} |
| `console.workspace.shortcuts.announce-no-unread` | Aucun autre salon non lu |
| `console.workspace.shortcuts.announce-marked-read` | #{channel} marqué comme lu |
| `console.workspace.shortcuts.announce-editing` | Modification de votre dernier message. Échap pour annuler. |
| `console.workspace.channel.log-label` | Messages de {channel} |
| `console.workspace.channel.live-empty` | Aucun message dans #{channel}. |
| `console.workspace.channel.action-load-older` | Afficher les messages précédents |
| `console.workspace.channel.status-loading-older` | Chargement des messages précédents… |
| `console.workspace.channel.error-load-older` | Les messages précédents n’ont pas pu être chargés. |
| `console.workspace.channel.label-history-start` | Début de #{channel} |
| `console.workspace.channel.label-day-today` | Aujourd’hui |
| `console.workspace.channel.label-day-yesterday` | Hier |
| `console.workspace.channel.label-new-messages` | Nouveaux messages |
| `console.workspace.channel.members-count` | {count, plural, one {{count} membre} many {{count} membres} other {{count} membres}} |
| `console.workspace.channel.typing-one` | {name} écrit… |
| `console.workspace.channel.typing-two` | {first} et {second} écrivent… |
| `console.workspace.channel.typing-many` | Plusieurs personnes écrivent… |
| `console.workspace.channel.label-unread` | non lu |
| `console.workspace.channel.count-mentions` | {count, plural, one {{count} mention} many {{count} mentions} other {{count} mentions}} |

## Live audio room-row controls

| Key | Text |
|---|---|
| `console.workspace.audio.action-join-room` | Rejoindre {room} |
| `console.workspace.audio.label-empty` | vide |
| `console.workspace.audio.count-people` | {count, plural, one {{count} personne} many {{count} personnes} other {{count} personnes}} |
| `console.workspace.audio.label-occupants` | Dans {room} |
| `console.workspace.audio.label-sharing-screen` | partage son écran |
| `console.workspace.audio.action-show-others` | {count, plural, one {Afficher {count} autre personne} many {Afficher {count} autres personnes} other {Afficher {count} autres personnes}} |

| `console.workspace.presence.online` | en ligne |
| `console.workspace.members.title` | Membres |

| `console.workspace.members.admins` | Administration |

| `console.workspace.channel.welcome-title` | Bienvenue dans #{channel} |
| `console.workspace.channel.create-in-category` | Créer un salon dans {category} |
| `console.workspace.layout.resize-channels` | Ajuster la largeur de la colonne des salons |
| `console.workspace.layout.resize-side-panel` | Ajuster la largeur du panneau latéral |
| `console.workspace.canvas.mode-label` | Affichage du salon |
| `console.workspace.canvas.mode-chat` | Discussion |
| `console.workspace.canvas.mode-docs` | Docs |
| `console.workspace.canvas.mode-files` | Fichiers |
| `console.workspace.canvas.mode-calls` | Appels |
| `console.workspace.calls.title` | Appels |
| `console.workspace.calls.subtitle` | Salons vocaux et vidéo actifs, aperçu des participants et vérification rapide de vos périphériques avant de rejoindre. |
| `console.workspace.calls.rooms-heading` | Salons vocaux et vidéo |
| `console.workspace.calls.active-heading` | Appel actif |
| `console.workspace.calls.action-return-stage` | Retourner à la scène |
| `console.workspace.calls.prejoin-heading` | Vérification audio et micro |
| `console.workspace.calls.prejoin-hint` | Votre micro reste coupé tant que vous ne lancez pas le test ou ne rejoignez pas un salon. |
| `console.workspace.calls.action-test-mic` | Tester le micro |
| `console.workspace.calls.action-stop-mic-test` | Arrêter le test micro |
| `console.workspace.calls.problem-mic-test` | Impossible d’accéder au micro pour le test. Vérifiez les autorisations du navigateur. |
| `console.workspace.files.title` | Fichiers de l’espace |
| `console.workspace.files.held` | {count, plural, one {{count} élément · {size} partagé} other {{count} éléments · {size} partagés}} |
| `console.workspace.files.field-search` | Rechercher un fichier |
| `console.workspace.files.action-clear-search` | Effacer la recherche |
| `console.workspace.files.label-filter` | Filtrer par type |
| `console.workspace.files.label-layout` | Affichage |
| `console.workspace.files.label-list` | Fichiers et documents de l’espace |
| `console.workspace.files.layout-grid` | Grille |
| `console.workspace.files.layout-list` | Liste |
| `console.workspace.files.filter-all` | Tous |
| `console.workspace.files.filter-images` | Images |
| `console.workspace.files.filter-documents` | Documents |
| `console.workspace.files.filter-pages` | Pages |
| `console.workspace.files.filter-media` | Audio/Vidéo |
| `console.workspace.files.filter-other` | Autres |
| `console.workspace.files.empty-title` | Aucun fichier pour l’instant |
| `console.workspace.files.empty-body` | Les pièces jointes et les pages de vos salons apparaîtront ici. |
| `console.workspace.files.empty-search-title` | Aucun résultat |
| `console.workspace.files.empty-search-body` | Aucun fichier ne correspond à cette recherche ni à ce filtre. |
| `console.workspace.files.hint-upload` | Les fichiers s’envoient depuis le champ de message d’un salon : 25 Mio au maximum, dix à la fois. |
| `console.workspace.members.online-count` | En ligne ({count}) |
| `console.workspace.members.state-online` | En ligne |
| `console.workspace.members.state-offline` | Hors ligne |
| `console.workspace.members.unnamed` | Membre |
| `console.workspace.profile.title-identity` | Identité |
| `console.workspace.profile.label-avatar` | Photo de profil |
| `console.workspace.profile.action-choose-avatar` | Choisir une image |
| `console.workspace.profile.action-change-avatar` | Changer l’image |
| `console.workspace.profile.action-remove-avatar` | Retirer la photo |
| `console.workspace.profile.hint-avatar` | PNG, JPEG ou WebP, 2 Mo au maximum. L’image est recadrée à 256 px et envoyée à votre serveur de messagerie. |
| `console.workspace.profile.action-save-name` | Enregistrer sur mon serveur |
| `console.workspace.profile.hint-published` | Ce nom est publié auprès de chaque serveur avec lequel vous partagez un salon. |
| `console.workspace.profile.state-saving` | Enregistrement en cours… |
| `console.workspace.profile.state-saved-server` | Enregistré sur votre serveur : votre nom et votre photo vous suivent dans tous les salons. |
| `console.workspace.profile.state-saved-local` | Enregistré sur ce navigateur uniquement. |
| `console.workspace.profile.problem-save` | Votre serveur n’a pas accepté la modification. Réessayez dans un instant. |
| `console.workspace.profile.problem-avatar-type` | Choisissez une image PNG, JPEG ou WebP. |
| `console.workspace.profile.problem-avatar-size` | L’image dépasse 2 Mo. Choisissez-en une plus légère. |
| `console.workspace.proximity.title` | Autour de moi |
| `console.workspace.proximity.state-disconnected` | Non connecté |
| `console.workspace.proximity.state-connected` | Connecté |
| `console.workspace.proximity.disconnected-body` | Le relais de proximité est en développement. |
| `console.workspace.proximity.message-label` | Zone ou message court (facultatif) |
| `console.workspace.proximity.message-placeholder` | Ex. Accueil, 2e étage |
| `console.workspace.proximity.actions-label` | Indiquer votre présence |
| `console.workspace.proximity.status-safe` | Sur place |
| `console.workspace.proximity.status-assistance` | Besoin d’un coup de main |
| `console.workspace.proximity.status-muster` | Point de rencontre |
| `console.workspace.proximity.status-note` | Note |
| `console.workspace.proximity.sent` | Présence partagée : {status} |
| `console.workspace.proximity.roster-count` | {count, plural, one {{count} personne à proximité} other {{count} personnes à proximité}} |
| `console.workspace.proximity.roster-show` | Afficher |
| `console.workspace.proximity.roster-hide` | Masquer |
| `console.workspace.proximity.roster-label` | Personnes à proximité |
| `console.workspace.proximity.local-name` | Vous (cet appareil) |
| `console.workspace.proximity.notice` | Ceci n’est pas un service d’urgence et ne remplace pas les numéros d’urgence. En cas de danger, appelez les secours. |
| `console.workspace.proximity.pseudonym-hint` | Le pointage est volontaire. Il s’affiche sous un pseudonyme, dédié ou généré, et non sous votre nom. |
| `console.workspace.proximity.radar-title` | Radar #proximité volontaire |
| `console.workspace.proximity.radar-pledge` | Engagement de confidentialité : participation volontaire uniquement, jeton éphémère rotatif radio et réseau local (15 min), zéro coordonnée géographique, expiration automatique. |
| `console.workspace.proximity.radar-state-active` | Visibilité éphémère active |
| `console.workspace.proximity.radar-state-idle` | Radio locale inactive |
| `console.workspace.proximity.radar-duration-label` | Durée de présence |
| `console.workspace.proximity.radar-duration-15m` | 15 min |
| `console.workspace.proximity.radar-duration-30m` | 30 min |
| `console.workspace.proximity.radar-duration-1h` | 1 h |
| `console.workspace.proximity.radar-duration-2h` | 2 h |
| `console.workspace.proximity.radar-note-label` | Note de présence (facultative) |
| `console.workspace.proximity.radar-note-placeholder` | Salle B · café |
| `console.workspace.proximity.radar-join` | Activer la proximité |
| `console.workspace.proximity.radar-leave` | Quitter la proximité |
| `console.workspace.proximity.radar-token-label` | Balise rotative courante |
| `console.workspace.proximity.radar-expires-in` | Expire dans {minutes} min |
| `console.workspace.proximity.radar-peers-heading` | Pairs détectés autour de vous |
| `console.workspace.proximity.radar-peers-empty` | Aucun pair actif dans cet espace pour le moment. |
| `console.workspace.proximity.radar-band-immediate` | Immédiat · radio courte portée |
| `console.workspace.proximity.radar-band-near` | Proche · radio courte portée |
| `console.workspace.proximity.radar-band-ambient` | Ambiant · radio courte portée |
| `console.workspace.proximity.radar-lan-badge` | Réseau local vérifié |
| `console.workspace.proximity.radar-open-thread` | Fil #proximité |
| `console.workspace.proximity.radar-start-call` | Appel éphémère |
| `console.workspace.proximity.radar-error-note` | La note dépasse 80 caractères ou contient un caractère non imprimable. |
| `console.workspace.proximity.radar-error-gps` | Coordonnées géographiques refusées par la paroi de confidentialité. |
| `console.workspace.proximity.radar-error-leave` | Visibilité locale coupée sur cet appareil, mais le retrait côté serveur n’a pas pu être confirmé ; la balise expirera automatiquement. |

## Product onboarding and deployment

| Key | Text |
| --- | --- |
| `console.onboarding.studio.identity` | Votre espace |
| `console.onboarding.studio.name` | Nom de l’espace |
| `console.onboarding.studio.hosting` | Hébergement |
| `console.onboarding.studio.cloud` | Cloud Européen Instantané |
| `console.onboarding.studio.selfhost` | Auto-hébergement |
| `console.onboarding.studio.template` | Votre organisation |
| `console.onboarding.studio.studio` | Société de production audiovisuelle |
| `console.onboarding.studio.tech` | Studio Tech & Produit |
| `console.onboarding.studio.consulting` | Cabinet Conseil & B2B |
| `console.onboarding.studio.public` | Secteur public |
| `console.onboarding.studio.proximity` | Équipe de terrain et événements |
| `console.onboarding.studio.finish` | Personnalisez votre espace |
| `console.onboarding.studio.next` | Continuer |
| `console.onboarding.studio.back` | Retour |
| `console.onboarding.studio.open` | Ouvrir l’espace |
| `console.onboarding.studio.close` | Fermer |
| `console.onboarding.studio.theme` | Apparence |
| `console.onboarding.studio.light` | Givre |
| `console.onboarding.studio.dark` | Ardoise |
| `console.onboarding.studio.black` | Noir OLED |
| `console.onboarding.studio.sound` | Pack sonore · 48 kHz |
| `console.onboarding.studio.invite` | Copier le lien d’invitation |
| `console.onboarding.studio.copied` | Copié |
| `console.onboarding.studio.invite-unavailable` | Le lien sera disponible après la création de votre espace. |
| `console.onboarding.studio.preview` | Aperçu des salons et rôles |
| `console.onboarding.studio.pad` | Feuille de service & Suivi de post-production |
| `console.onboarding.studio.roles` | @Producteur · @Réalisateur · @post-production · @Superviseur VFX/Son |
| `console.onboarding.studio.terminal` | Déploiement Terminal 1-Commande |
| `console.onboarding.studio.domain` | Domaine public |
| `console.onboarding.studio.issuer` | Émetteur OIDC HTTPS externe |
| `console.onboarding.studio.support` | Adresse de support |
| `console.onboarding.studio.copy-command` | Copier la commande |
| `console.onboarding.studio.trust` | Émetteur externe requis. Préparez public-trust.json avec ses clés publiques de confiance. Compatible VPS Linux : Scaleway, Hetzner, Hostinger, OVHcloud. |
| `console.onboarding.studio.invalid` | Renseignez un domaine public et une URL HTTPS valides. |
| `console.onboarding.studio.thread-poll` | Ce sondage sera publié dans le salon parent. |
| `console.onboarding.studio.frameio` | Avis, timecodes et validations Frame.io directement dans #post-production et #dailies-rushes. |
| `console.onboarding.studio.stage` | Plateau & Régie |
| `console.onboarding.studio.editing` | Salle de montage |
| `console.onboarding.studio.channel-proximity` | proximité |
| `console.onboarding.studio.integrations-studio` | Frame.io · /frameio-review |
| `console.onboarding.studio.integrations-tech` | GitHub · Qonto |
| `console.onboarding.studio.sound-givre` | Givre |
| `console.onboarding.studio.sound-atelier` | Atelier |
| `console.onboarding.extensions.count-reference` | {count, plural, one {{count} implémentation de référence} other {{count} implémentations de référence}} |
| `console.onboarding.extensions.list-label` | Implémentations de référence Kodera |
| `console.onboarding.extensions.reference-note` | Exemples de départ à adapter : aucun compte externe n’est connecté. |
| `console.onboarding.tour.step-badge` | Étape {step} sur {total} |
| `console.onboarding.tour.theme-title` | Apparence visuelle |
| `console.onboarding.tour.theme-subtitle` | Choisissez entre la clarté Givre et le confort nocturne Nuit avec aperçu immédiat. |
| `console.onboarding.tour.sonic-title` | Signature acoustique 48 kHz |
| `console.onboarding.tour.sonic-subtitle` | Écoutez et sélectionnez votre identité sonore WebAudio DSP synthétisée en temps réel. |
| `console.onboarding.tour.av-check-title` | Micro & Masque IA local |
| `console.onboarding.tour.av-check-subtitle` | 100 % sur l’appareil, zéro donnée biométrique envoyée au serveur. |
| `console.onboarding.tour.channels-title` | Vos salons essentiels |
| `console.onboarding.tour.channels-subtitle` | Visite guidée en un clic de vos salons de coordination, d’architecture et de proximité. |
| `console.onboarding.tour.general-label` | #général |
| `console.onboarding.tour.general-description` | Coordination quotidienne, annonces d’équipe et sondages rapides. |
| `console.onboarding.tour.general-badge` | Quotidien |
| `console.onboarding.tour.architecture-label` | #architecture |
| `console.onboarding.tour.architecture-description` | Conception système, Matrix E2EE, LiveKit SFU et décisions techniques. |
| `console.onboarding.tour.architecture-badge` | Ingénierie |
| `console.onboarding.tour.proximity-label` | #proximité |
| `console.onboarding.tour.proximity-description` | Pointage volontaire et pseudonyme auprès des personnes proches, par zones nommées. Ce n’est pas un service d’urgence. |
| `console.onboarding.tour.proximity-badge` | Présence |


## Vertical template message maps

Source: `src/features/onboarding/onboardingMessages.ts` and
`src/features/onboarding/TemplatePersonaCatalog.ts`. These message maps supply
the template cards and their starter-content previews.

| Key | Text |
|---|---|
| `onboardingMessages.hackathonTemplate` | Hackathon & Sprint d’innovation |
| `TEMPLATE_PERSONA_CATALOG.hackathon.summary` | Formez les équipes, mobilisez les mentors et passez du défi à la démo. |
| `TEMPLATE_PERSONA_CATALOG.hackathon.starterDocsSummary` | Règlement & Programme du hackathon · Guide de soumission |
| `TEMPLATE_PERSONA_CATALOG.hackathon.starterCollectionsSummary` | Projets soumis · Équipe, démo et préparation du jury (Table & Kanban) |
| `onboardingMessages.higherEducationTemplate` | Enseignement supérieur & Laboratoire de recherche |
| `TEMPLATE_PERSONA_CATALOG.higher-education.summary` | Réunissez cours, séminaires, équipes de recherche et permanences pédagogiques. |
| `TEMPLATE_PERSONA_CATALOG.higher-education.starterDocsSummary` | Guide du département · Notes de séminaire |
| `TEMPLATE_PERSONA_CATALOG.higher-education.starterCollectionsSummary` | Suivi des cours & Laboratoires · Responsable, séance et format (Table & Kanban) |
| `onboardingMessages.nonprofitFoundationTemplate` | Organisation à but non lucratif & Fondation |
| `TEMPLATE_PERSONA_CATALOG.nonprofit-foundation.summary` | Coordonnez gouvernance, programmes terrain, bénévoles et partenariats à impact. |
| `TEMPLATE_PERSONA_CATALOG.nonprofit-foundation.starterDocsSummary` | Charte & Gouvernance de la fondation · Guide de l’impact |
| `TEMPLATE_PERSONA_CATALOG.nonprofit-foundation.starterCollectionsSummary` | Suivi des subventions & Programmes · Responsable, budget et bilan (Table & Kanban) |

## Matrix channel invitations

| Key | Text |
|---|---|
| `console.workspace.channel-invite.action-open` | Inviter |
| `console.workspace.channel-invite.title` | Inviter au salon (Matrix) |
| `console.workspace.channel-invite.description` | Invitez une personne dans #{channel} ou copiez un lien vers ce salon. Les liens respectent les règles d’accès du salon. |
| `console.workspace.channel-invite.matrix-id` | Identifiant Matrix |
| `console.workspace.channel-invite.id-help` | Par exemple : @prenom.nom:example.org ou @architecte:example.com |
| `console.workspace.channel-invite.invalid` | Saisissez un identifiant Matrix complet au format @utilisateur:domaine.tld. |
| `console.workspace.channel-invite.action-send` | Envoyer l’invitation Matrix |
| `console.workspace.channel-invite.success` | Invitation Matrix envoyée à {userId} |
| `console.workspace.channel-invite.error` | L’invitation Matrix a échoué. Vérifiez vos droits d’invitation et les règles du serveur, puis réessayez. |
| `console.workspace.channel-invite.unavailable` | L’envoi direct est indisponible ici. Vous pouvez copier un lien vers le salon. |
| `console.workspace.channel-invite.clients` | Le lien universel s’ouvre dans n’importe quel client Matrix : Element, Tchap, Cinny, FluffyChat, Nheko ou Kodera. |
| `console.workspace.channel-invite.matrix-to` | Lien universel Matrix (matrix.to) |
| `console.workspace.channel-invite.alias` | Alias Matrix du salon |
| `console.workspace.channel-invite.alias-suggestion` | Alias suggéré (non publié) |
| `console.workspace.channel-invite.matrix-uri` | URI native Matrix |
| `console.workspace.channel-invite.web` | Lien Web Kodera |
| `console.workspace.channel-invite.copy` | Copier : {label} |
| `console.workspace.channel-invite.copied` | Copié |
| `console.workspace.channel-invite.copy-error` | La copie a échoué. Sélectionnez le lien pour le copier manuellement. |

## Messaging media and notifications

| Key | Text |
|---|---|
| `console.workspace.attachments.label-list` | Pièces jointes du message |
| `console.workspace.attachments.action-open` | Ouvrir {name} dans un nouvel onglet |
| `console.workspace.attachments.problem-open` | Ce fichier n’a pas pu être ouvert. Il a peut-être été retiré ; réessayez dans un instant. |
| `console.workspace.unfurl.label-link` | Aperçu du lien : {title} (nouvel onglet) |
| `console.workspace.notifications.title` | Notifications |
| `console.workspace.notifications.action-open` | Notifications |
| `console.workspace.notifications.action-open-unread` | Notifications, {count} non lues |
| `console.workspace.notifications.action-mark-read` | Tout marquer comme lu |
| `console.workspace.notifications.action-load-more` | Charger les notifications plus anciennes |
| `console.workspace.notifications.action-loading-more` | Chargement… |
| `console.workspace.notifications.problem-load-more` | Impossible de charger les notifications plus anciennes. Réessayez. |
| `console.workspace.notifications.empty` | Aucune notification pour l’instant. |
| `console.workspace.notifications.problem-unavailable` | Les notifications ne sont pas joignables pour l’instant. Elles seront mises à jour d’ici une minute. |
| `console.workspace.notifications.label-unread` | (non lue) |
| `console.workspace.notifications.kind-mention` | Quelqu’un vous a mentionné |
| `console.workspace.notifications.kind-invitation` | Vous avez reçu une invitation |
| `console.workspace.notifications.kind-moderation` | Une décision de modération vous concerne |
| `console.workspace.notifications.kind-document` | Un document vous a été partagé |
| `console.workspace.notifications.kind-reminder` | Un rappel est arrivé à échéance |
| `console.workspace.notifications.push-label` | Notifications sur cet appareil |
| `console.workspace.notifications.push-hint` | Le message ne passe jamais par le service de notification de votre navigateur : seule l’arrivée d’une nouveauté est signalée. |
| `console.workspace.notifications.push-unsupported` | Ce navigateur ne reçoit pas de notifications en arrière-plan. |
| `console.workspace.notifications.push-problem` | Les notifications n’ont pas pu être modifiées. Vérifiez les autorisations du navigateur, puis réessayez. |
| `console.workspace.notifications.push-title` | Kodera |
| `console.workspace.notifications.push-body` | Du nouveau dans votre espace. |
| `console.workspace.directs.title` | Messages directs |
| `console.workspace.directs.action-new` | Nouveau |
| `console.workspace.directs.title-new` | Nouvelle conversation directe |
| `console.workspace.directs.help-new` | Choisissez les personnes de votre espace, ou saisissez un identifiant Matrix pour une personne d’un autre serveur. |
| `console.workspace.directs.field-search` | Rechercher une personne |
| `console.workspace.directs.label-members` | Membres de l’espace |
| `console.workspace.directs.label-chosen` | Choisi |
| `console.workspace.directs.empty-search` | Aucun membre ne correspond à cette recherche. |
| `console.workspace.directs.empty-roster` | Les membres de l’espace apparaîtront ici dès qu’un salon sera ouvert. Vous pouvez déjà saisir un identifiant Matrix ci-dessous. |
| `console.workspace.directs.title-federated` | Personne d’un autre serveur |
| `console.workspace.directs.label-federated` | Autre serveur |
| `console.workspace.directs.problem-too-many` | Une conversation directe réunit huit personnes au maximum, en plus de vous. |
| `console.workspace.directs.field-people` | Avec qui ? |
| `console.workspace.directs.help-people` | Un à huit identifiants Matrix, séparés par des virgules : @prenom.nom:example.org |
| `console.workspace.directs.action-open` | Ouvrir la conversation |
| `console.workspace.directs.empty` | Aucune conversation directe. |
| `console.workspace.directs.label-unread` | {count} non lus |
| `console.workspace.directs.problem-id` | Saisissez des identifiants Matrix complets au format @utilisateur:domaine.tld. |
| `console.workspace.directs.problem-open` | La conversation n’a pas pu être ouverte. Vérifiez les identifiants, puis réessayez. |
| `console.workspace.invite-links.title` | Liens d’invitation |
| `console.workspace.invite-links.hint` | Un lien permet de rejoindre l’espace jusqu’à sa date d’expiration ou son nombre d’utilisations. Révoquez-le dès qu’il n’est plus utile. |
| `console.workspace.invite-links.field-days` | Valable (jours) |
| `console.workspace.invite-links.field-uses` | Utilisations au plus |
| `console.workspace.invite-links.field-role` | Rôle à l’arrivée |
| `console.workspace.invite-links.role-member` | Membre |
| `console.workspace.invite-links.role-moderator` | Modérateur |
| `console.workspace.invite-links.action-create` | Créer un lien |
| `console.workspace.invite-links.label-new` | Nouveau lien d’invitation |
| `console.workspace.invite-links.action-copy` | Copier le lien |
| `console.workspace.invite-links.label-copied` | Copié |
| `console.workspace.invite-links.hint-once` | Ce lien n’est affiché qu’une fois : copiez-le maintenant. |
| `console.workspace.invite-links.label-row` | {uses} sur {max} utilisations, jusqu’au {date} |
| `console.workspace.invite-links.action-revoke` | Révoquer |
| `console.workspace.invite-links.empty` | Aucun lien d’invitation actif. |
| `console.workspace.invite-links.problem-list` | Les liens d’invitation ne sont pas joignables pour l’instant. |
| `console.workspace.invite-links.problem-create` | Le lien n’a pas pu être créé. Vérifiez la durée (1 à 30 jours) et le nombre d’utilisations (1 à 10 000). |
| `console.workspace.invite-links.problem-revoke` | Le lien n’a pas pu être révoqué. Réessayez. |
| `console.workspace.invite-links.problem-copy` | La copie a échoué. Sélectionnez le lien pour le copier manuellement. |
| `console.workspace.reports.title` | Signalements |
| `console.workspace.reports.empty` | Aucun signalement en attente. |
| `console.workspace.reports.field-resolution` | Décision, en quelques mots |
| `console.workspace.reports.action-resolve` | Traiter |
| `console.workspace.reports.action-dismiss` | Classer sans suite |
| `console.workspace.reports.label-decided` | Décision enregistrée. |
| `console.workspace.reports.problem-resolution` | Écrivez la décision avant de traiter ou de classer le signalement. |
| `console.workspace.reports.problem-decided` | Un autre modérateur a déjà statué sur ce signalement. |
| `console.workspace.reports.problem-resolve` | La décision n’a pas pu être enregistrée. Réessayez. |
| `console.workspace.reports.problem-list` | Les signalements ne sont pas joignables pour l’instant. |
| `console.workspace.moderation.title` | Modérer un membre |
| `console.workspace.moderation.hint` | Chaque décision est enregistrée avec son motif dans le journal de l’espace. |
| `console.workspace.moderation.field-membership` | Identifiant d’adhésion |
| `console.workspace.moderation.problem-membership` | Saisissez l’identifiant d’adhésion du membre, tel que sa fiche l’affiche. |
| `console.workspace.moderation.field-action` | Mesure |
| `console.workspace.moderation.action-mute` | Rendre muet |
| `console.workspace.moderation.action-kick` | Exclure |
| `console.workspace.moderation.action-ban` | Bannir |
| `console.workspace.moderation.action-unban` | Lever le bannissement |
| `console.workspace.moderation.field-days` | Durée (jours) |
| `console.workspace.moderation.field-reason` | Motif |
| `console.workspace.moderation.action-apply` | Appliquer |
| `console.workspace.moderation.label-done` | Mesure appliquée. |
| `console.workspace.moderation.problem-apply` | La mesure n’a pas pu être appliquée. Vérifiez vos droits, puis réessayez. |

## Workspace invite links

| Key | Text |
|---|---|
| `console.invitation.join.title` | Rejoindre un espace |
| `console.invitation.join.checking` | Vérification du lien… |
| `console.invitation.join.ready` | Ce lien vous invite à rejoindre {name}. Il est valable jusqu’au {date}. |
| `console.invitation.join.role-member` | Vous y entrerez comme membre. |
| `console.invitation.join.role-moderator` | Vous y entrerez comme modérateur. |
| `console.invitation.join.action-join` | Rejoindre {name} |
| `console.invitation.join.joined` | Vous avez rejoint {name}. |
| `console.invitation.join.action-home` | Aller à l’accueil |
| `console.invitation.join.missing` | Ce lien est incomplet. Rouvrez le lien d’invitation tel qu’il vous a été envoyé. |
| `console.invitation.join.sign-in` | Connectez-vous à Kodera, puis rouvrez le lien d’invitation. |
| `console.invitation.join.gone` | Ce lien d’invitation a expiré, a été révoqué ou a déjà servi autant de fois que prévu. Demandez-en un nouveau. |
| `console.invitation.join.failed` | Le lien n’a pas pu être vérifié. Réessayez dans un instant. |

## Kodera Passport

| Key | Text |
|---|---|
| `console.login.passport.title` | Connexion multi-espaces Kodera |
| `console.login.passport.subtitle` | Recevez un lien à usage unique pour retrouver l’ensemble de vos espaces. |
| `console.login.passport.field-email` | Adresse e-mail professionnelle |
| `console.login.passport.action-send` | Recevoir le lien de connexion |
| `console.login.passport.action-sending` | Envoi en cours… |
| `console.login.passport.sent` | Si un compte correspond à cette adresse, un lien valable 10 minutes vient d’être envoyé. |
| `console.login.passport.verifying` | Vérification du lien de connexion… |
| `console.login.passport.problem-email` | Saisissez une adresse e-mail valide. |
| `console.login.passport.problem-rate-limited` | Trop de tentatives récentes. Patientez quelques instants avant de réessayer. |
| `console.login.passport.problem-expired` | Ce lien de connexion a expiré ou a déjà été utilisé. Demandez un nouveau lien. |
| `console.login.passport.problem-network` | Le service Kodera est temporairement injoignable. Réessayez dans un instant. |
| `console.shell.passport.title` | Vos espaces Kodera |
| `console.shell.passport.empty` | Aucun espace actif n’est rattaché à votre compte. |
| `console.shell.passport.badge-active` | Actif |
| `console.shell.passport.action-switch` | Ouvrir cet espace |
| `console.shell.passport.action-switching` | Changement d’espace… |
| `console.shell.passport.role-owner` | Propriétaire |
| `console.shell.passport.role-admin` | Administrateur |
| `console.shell.passport.role-billing` | Facturation |
| `console.shell.passport.role-member` | Membre |
| `console.shell.passport.problem-forbidden` | Vous n’êtes plus membre actif de cet espace. |
| `console.shell.passport.problem-switch` | Le changement d’espace n’a pas abouti. Réessayez. |

## Local security settings

| Key | Text |
| --- | --- |
| `console.security.settings.title` | Sécurité et connexion |
| `console.security.settings.status` | État : les sauvegardes de clés chiffrées peuvent être stockées sur le serveur sous forme d’archives opaques signées par l’appareil admis de ce navigateur, et les appareils publient leurs lots de signature croisée. La comparaison des codes de sécurité reste une étape humaine par un canal de confiance. |
| `console.security.settings.error` | L’opération a été refusée. Vérifiez les informations de l’autre appareil, le mode de récupération et le fichier, puis ouvrez une nouvelle session locale si nécessaire. |
| `console.security.settings.restored` | Archive restaurée localement. Une autorisation serveur actuelle et la validation de l’appareil restent nécessaires avant utilisation. |
| `console.security.settings.start` | Ouvrir une session de sécurité locale |
| `console.security.settings.verification` | Comparer les appareils |
| `console.security.settings.verification-help` | Cette session possède une clé de vérification temporaire, distincte d’une identité de messagerie admise. Échangez les descriptions publiques et le même identifiant de comparaison par un canal indépendant de confiance. Comparez les huit groupes de quatre chiffres. Le raccourci de sept mots offre une comparaison plus courte et moins robuste. |
| `console.security.settings.local-identity` | Description publique de cette session |
| `console.security.settings.peer` | Description publique de l’autre appareil (JSON) |
| `console.security.settings.nonce` | Identifiant de comparaison partagé (base64) |
| `console.security.settings.compare` | Calculer les codes de sécurité |
| `console.security.settings.codes` | Huit groupes du code de sécurité |
| `console.security.settings.peer-codes` | Saisissez les huit groupes de l’autre appareil, séparés par des espaces |
| `console.security.settings.endorse` | Les codes correspondent — signer l’attestation locale |
| `console.security.settings.endorsement` | Attestation publique à partager (JSON) |
| `console.security.settings.peer-endorsement` | Attestation de cette session par l’autre appareil (JSON) |
| `console.security.settings.verify` | Vérifier l’attestation reçue |
| `console.security.settings.verified` | Signature reçue vérifiée pour cette session. Cela ne publie aucune confiance au niveau du compte. |
| `console.security.settings.backup` | Archive locale chiffrée des clés |
| `console.security.settings.backup-help` | Exportez un coffre d’appareil local existant dans un fichier .kvkb que vous conservez. Gardez le fichier et le secret de récupération séparément. Aucune clé n’est téléversée. Restaurez uniquement dans un emplacement local vide pour le même compte et le même espace ; cette archive ne prouve pas l’actualité des données auprès du serveur. La version 1 de l’archive utilise l’époque de sauvegarde 1. |
| `console.security.settings.vault-present` | Un coffre d’appareil local existant peut être exporté. L’importation est désactivée pour le protéger. |
| `console.security.settings.vault-absent` | Aucun coffre d’appareil local n’est disponible pour l’exportation. Vous pouvez importer une archive ; aucun appareil de remplacement n’est créé. |
| `console.security.settings.mode` | Mode de récupération |
| `console.security.settings.recovery-mode` | Clé de récupération aléatoire de 256 bits |
| `console.security.settings.passphrase-mode` | Phrase secrète personnelle de récupération |
| `console.security.settings.passphrase` | Phrase secrète de récupération |
| `console.security.settings.passphrase-help` | Utilisez au moins 12 caractères et une phrase longue et unique. La dérivation utilise 600 000 itérations ; une phrase oubliée ne peut pas être réinitialisée. |
| `console.security.settings.seal` | Créer l’archive chiffrée |
| `console.security.settings.recovery-key` | Clé de récupération affichée une seule fois |
| `console.security.settings.recovery-help` | Conservez les 17 groupes, y compris le dernier groupe de contrôle. Cette clé apparaît uniquement dans ce parcours et disparaît à sa fermeture ou à la fin de la session. |
| `console.security.settings.copy` | Copier la clé de récupération |
| `console.security.settings.saved` | J’ai conservé la clé de récupération séparément |
| `console.security.settings.dismiss` | Masquer la clé de récupération |
| `console.security.settings.download` | Télécharger l’archive .kvkb chiffrée |
| `console.security.settings.import` | Choisir une archive .kvkb chiffrée |
| `console.security.settings.restore-key` | Clé de récupération de l’archive, groupe de contrôle inclus |
| `console.security.settings.restore` | Restaurer l’archive localement |
| `console.security.settings.server-backup-active` | Sauvegarde serveur opaque enregistrée (époque {epoch}, {mode}). Seul votre secret de récupération peut l’ouvrir. |
| `console.security.settings.server-backup-discard` | Supprimer la sauvegarde serveur |
| `console.security.settings.server-backup-discarded` | Sauvegarde serveur supprimée. Les prochaines publications passeront à l’époque {epoch}. |
| `console.security.settings.server-backup-publish` | Publier la sauvegarde chiffrée sur le serveur |
| `console.security.settings.server-backup-published` | Archive de sauvegarde chiffrée publiée sur le serveur à l’époque {epoch}. |
| `console.security.settings.server-backup-restore` | Restaurer depuis la sauvegarde serveur |
| `console.security.settings.device` | Appareil confidentiel de ce navigateur |
| `console.security.settings.device-help` | La signature reste dans le processus dédié à l’appareil de ce navigateur : la clé de l’appareil, sa graine d’enveloppe et les graines de signature croisée n’atteignent jamais cette page. Déverrouillez l’appareil admis pour signer une sauvegarde serveur ou publier son lot de signature croisée. |
| `console.security.settings.device-unlock` | Déverrouiller l’appareil confidentiel de ce navigateur |
| `console.security.settings.device-locked` | Verrouillé. Déverrouillez-le pour signer les sauvegardes serveur et les lots de signature croisée. |
| `console.security.settings.device-busy` | Opération en cours avec l’appareil confidentiel… |
| `console.security.settings.device-ready` | Déverrouillé : l’appareil admis de ce navigateur peut signer. |
| `console.security.settings.device-not-admitted` | L’appareil de ce navigateur n’est pas encore admis par le serveur ; il ne peut pas signer. |
| `console.security.settings.device-restore-required` | La session de l’appareil a été fermée. Déverrouillez-le de nouveau avant de signer. |
| `console.security.settings.device-unavailable` | Aucun appareil confidentiel n’est disponible dans cette session. |
| `console.security.settings.device-required` | Déverrouillez l’appareil confidentiel de ce navigateur pour publier la sauvegarde sur le serveur. |
| `console.security.settings.bundle-publish` | Publier le lot de signature croisée |
| `console.security.settings.bundle-published` | Lot de signature croisée publié (révision {revision}). |
| `console.security.settings.own-code` | Code de sécurité de cet appareil |
| `console.security.settings.own-code-help` | Lisez ces huit groupes à l’autre personne par un canal de confiance. Sa vérification du salon doit afficher les mêmes groupes pour cet appareil. Des codes identiques prouvent que les deux écrans voient la même clé publiée, pas qui détient l’appareil. |
| `console.security.settings.room` | Vérifier un salon confidentiel |
| `console.security.settings.room-help` | Liste les appareils que le serveur indique pour l’époque actuelle du salon et vérifie dans ce navigateur chaque lot de signature croisée publié. Publiez d’abord le lot de cet appareil : la vérification s’effectue en tant que cet appareil. |
| `console.security.settings.room-id` | Identifiant du salon ou du canal confidentiel |
| `console.security.settings.room-check` | Vérifier les appareils du salon |
| `console.security.settings.room-epoch` | Époque {epoch}, validation acceptée n° {sequence}. |
| `console.security.settings.room-rekey` | Un participant est parti : le salon doit renouveler ses clés avant le prochain message. |
| `console.security.settings.room-device` | Appareil {device} |
| `console.security.settings.room-this-device` | Cet appareil |
| `console.security.settings.room-signed` | Signatures du lot valides (révision {revision}) |
| `console.security.settings.room-missing` | Aucun lot de signature croisée publié |
| `console.security.settings.room-invalid` | Signatures du lot invalides : ne faites pas confiance à cet appareil |
| `console.security.settings.loading` | Chargement des réglages de sécurité… |

| `console.workspace.directs.action-accept` | Accepter et rejoindre |
| `console.workspace.directs.action-decline` | Refuser |
| `console.workspace.directs.invite-failed` | Impossible de mettre à jour cette invitation. Réessayez. |
| `console.workspace.directs.invites` | Invitations en attente ({count}) |
| `console.shell.session.matrix-rate-limited` | Trop de tentatives de connexion à l’espace. Les relances automatiques sont arrêtées. Patientez avant de rouvrir votre espace. |

| `console.docs.collection.error-storage-limit` | Limite de la base atteinte : 500 lignes ou 262 144 octets. Réduisez son contenu avant de réessayer. |

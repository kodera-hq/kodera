export const channelCreationMessages = {
  fr: {
    title: 'Créer un salon',
    name: 'Nom du salon',
    kind: 'Type de salon',
    text: 'Texte',
    audio: 'Vocal',
    topic: 'Description ou sujet (facultatif)',
    access: 'Accès au salon',
    members: 'Ouvert aux membres',
    invite: 'Sur invitation / Partenaire Matrix',
    invitePreview:
      'Dans cet aperçu local, ce choix prépare le salon ; aucune invitation Matrix n’est envoyée.',
    confidential: 'Salon confidentiel chiffré de bout en bout (🔒)',
    confidentialHint:
      'Seules les personnes du salon peuvent lire les messages, même Kodera ne peut pas les lire. Les messages programmés et la recherche dans les messages ne sont pas disponibles.',
    create: 'Créer le salon',
    cancel: 'Annuler',
    invalid: 'Choisissez un nom unique de 1 à 80 caractères visibles.',
    error: 'Impossible de créer le salon. Veuillez réessayer.',
    local: 'Ce salon reste dans cet espace de démonstration.',
  },
  en: {
    title: 'Create a channel',
    name: 'Channel name',
    kind: 'Channel type',
    text: 'Text',
    audio: 'Voice',
    topic: 'Description or topic (optional)',
    access: 'Channel access',
    members: 'Open to members',
    invite: 'Invitation only / Matrix partner',
    invitePreview:
      'In this local preview, this choice prepares the channel; no Matrix invitation is sent.',
    confidential: 'End-to-end encrypted confidential channel (🔒)',
    confidentialHint:
      'Only people in the channel can read the messages; even Kodera cannot read them. Scheduled messages and message search are not available.',
    create: 'Create channel',
    cancel: 'Cancel',
    invalid: 'Choose a unique name with 1 to 80 visible characters.',
    error: 'Could not create the channel. Please try again.',
    local: 'This channel stays in this demo workspace.',
  },
} as const

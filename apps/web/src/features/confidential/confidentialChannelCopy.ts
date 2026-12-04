/** Confidential channel panel copy (lazy chunk). Never implies more than the boundary proves. */
export const confidentialChannelCopy = {
  en: {
    region: 'Confidential messages',
    epoch: (epoch: number) => `Key epoch ${epoch}`,
    unlock: 'Unlock this device',
    unlockHint:
      'This browser holds an encryption device for this workspace. Unlock it to read and send confidential messages.',
    noDevice:
      'This browser has no admitted encryption device. Set one up in Security settings, then return here.',
    noRoom:
      'This channel has no encrypted relay on this browser yet. An owner or admin creates it; members join with its room ID.',
    create: 'Create encrypted room',
    joinLabel: 'Encrypted room ID',
    join: 'Open room',
    roomId: 'Room ID',
    deviceId: 'This device',
    awaitingWelcome:
      'Waiting to be added. Share this device ID with an owner or admin so they can add it to the room.',
    opening: 'Opening the encrypted session…',
    empty: 'No confidential messages since this device joined.',
    you: 'You',
    device: (id: string) => `Device ${id.slice(0, 8)}`,
    sending: 'Sending…',
    delivered: 'Delivered',
    failed: 'Not sent',
    undecryptable: 'This message cannot be decrypted on this device.',
    download: (name: string) => `Download ${name}`,
    composerLabel: (channel: string) => `Confidential message to #${channel}`,
    attach: 'Attach files',
    remove: (name: string) => `Remove ${name}`,
    send: 'Send encrypted',
    tooLarge: 'A file is too large for a confidential message.',
    retry: 'Retry',
    addLabel: 'Device ID to add',
    add: 'Add device',
    verify: 'Check verification',
    unverifiedHint:
      'Messages are end-to-end encrypted, but not every device in the room has a valid cross-signing proof. Compare security codes in Security settings.',
    rekey:
      'A removed device is still in the key epoch. Sending is paused until an owner rotates the room.',
    failures: {
      network: 'The relay could not be reached. Nothing was sent in plaintext.',
      conflict: 'The room changed at the same time. Retry to continue from the latest state.',
      'not-ready': 'The encrypted session is not ready yet.',
      'rekey-required': 'Sending is paused until the room is rotated.',
      'restore-required': 'The encrypted session was closed. Unlock the device again.',
      ineligible:
        'This device cannot act for this room right now (a device operation is still pending).',
      unauthorised: 'This device is not allowed to perform that room change.',
      generic: 'The encrypted session refused the operation. Nothing was sent in plaintext.',
      'channel-mismatch':
        'That encrypted room belongs to another channel. It was not opened here and nothing was sent.',
    },
  },
  fr: {
    region: 'Messages confidentiels',
    epoch: (epoch: number) => `Époque de clés ${epoch}`,
    unlock: 'Déverrouiller cet appareil',
    unlockHint:
      'Ce navigateur détient un appareil de chiffrement pour cet espace. Déverrouillez-le pour lire et envoyer des messages confidentiels.',
    noDevice:
      'Ce navigateur n’a pas d’appareil de chiffrement admis. Configurez-en un dans les paramètres de sécurité, puis revenez ici.',
    noRoom:
      'Ce salon n’a pas encore de relais chiffré dans ce navigateur. Un propriétaire ou un administrateur le crée ; les membres le rejoignent avec son identifiant.',
    create: 'Créer le salon chiffré',
    joinLabel: 'Identifiant du salon chiffré',
    join: 'Ouvrir le salon',
    roomId: 'Identifiant du salon',
    deviceId: 'Cet appareil',
    awaitingWelcome:
      'En attente d’ajout. Partagez l’identifiant de cet appareil avec un propriétaire ou un administrateur pour qu’il l’ajoute au salon.',
    opening: 'Ouverture de la session chiffrée…',
    empty: 'Aucun message confidentiel depuis l’arrivée de cet appareil.',
    you: 'Vous',
    device: (id: string) => `Appareil ${id.slice(0, 8)}`,
    sending: 'Envoi…',
    delivered: 'Distribué',
    failed: 'Non envoyé',
    undecryptable: 'Ce message ne peut pas être déchiffré sur cet appareil.',
    download: (name: string) => `Télécharger ${name}`,
    composerLabel: (channel: string) => `Message confidentiel pour #${channel}`,
    attach: 'Joindre des fichiers',
    remove: (name: string) => `Retirer ${name}`,
    send: 'Envoyer chiffré',
    tooLarge: 'Un fichier est trop volumineux pour un message confidentiel.',
    retry: 'Réessayer',
    addLabel: 'Identifiant de l’appareil à ajouter',
    add: 'Ajouter l’appareil',
    verify: 'Vérifier les appareils',
    unverifiedHint:
      'Les messages sont chiffrés de bout en bout, mais tous les appareils du salon n’ont pas de preuve de signature croisée valide. Comparez les codes de sécurité dans les paramètres de sécurité.',
    rekey:
      'Un appareil retiré figure encore dans l’époque de clés. L’envoi est suspendu jusqu’à la rotation du salon.',
    failures: {
      network: 'Le relais est injoignable. Rien n’a été envoyé en clair.',
      conflict:
        'Le salon a changé au même moment. Réessayez pour repartir de l’état le plus récent.',
      'not-ready': 'La session chiffrée n’est pas encore prête.',
      'rekey-required': 'L’envoi est suspendu jusqu’à la rotation du salon.',
      'restore-required': 'La session chiffrée a été fermée. Déverrouillez à nouveau l’appareil.',
      ineligible:
        'Cet appareil ne peut pas agir pour ce salon pour l’instant (une opération d’appareil est en attente).',
      unauthorised: 'Cet appareil n’est pas autorisé à effectuer ce changement.',
      generic: 'La session chiffrée a refusé l’opération. Rien n’a été envoyé en clair.',
      'channel-mismatch':
        'Ce salon chiffré appartient à un autre salon. Il n’a pas été ouvert ici et rien n’a été envoyé.',
    },
  },
} as const

export type ConfidentialChannelCopy =
  (typeof confidentialChannelCopy)[keyof typeof confidentialChannelCopy]

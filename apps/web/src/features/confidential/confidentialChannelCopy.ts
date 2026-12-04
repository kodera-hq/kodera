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
    resolving: 'Looking for this channel’s encrypted room…',
    noRoom:
      'This device is not in an encrypted room for this channel. If the channel already has one, share this device ID with an owner or admin so they add it. Otherwise an owner or admin creates it.',
    roomExists:
      'This channel already has an encrypted room. Share this device ID with an owner or admin so they add it.',
    create: 'Create encrypted room',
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
    unsaved: 'Delivered · not kept on this device after a reload',
    failed: 'Not sent',
    undecryptable: 'This message cannot be decrypted on this device.',
    attachmentUnavailable: (name: string) =>
      `File “${name}” — encrypted files cannot be opened in the browser yet.`,
    composerLabel: (channel: string) => `Confidential message to #${channel}`,
    send: 'Send encrypted',
    retry: 'Retry',
    rejoin: 'Rejoin the room',
    addLabel: 'Device ID to add',
    add: 'Add device',
    devices: 'Devices in this room',
    verify: 'Check verification',
    codeHint:
      'Compare each code with the device’s owner over a channel you trust (in person or on a call). Mark it only when every digit matches.',
    codesMatch: 'Codes match',
    trusted: 'Verified by you',
    thisDevice: 'This device',
    noCode: 'No valid cross-signing proof',
    unverifiedHint:
      'Messages are end-to-end encrypted, but not every device in the room is verified by you. Compare security codes under “Devices in this room”.',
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
        'Core named an encrypted room of another channel. It was not opened here and nothing was sent.',
      'catch-up-required':
        'The relay did not say which devices an older membership change of this room had, so this device cannot check it and stopped. Nothing was read or sent.',
      're-admission-required':
        'This device was added to the room again. Its older copy of the room is paused and nothing is read or sent with it. Rejoin to continue from the new invitation; messages this browser already kept stay here.',
      storage:
        'This browser could not keep the data this step needs, so nothing was sent. Free some storage or leave private browsing, then retry.',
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
    resolving: 'Recherche du salon chiffré de ce canal…',
    noRoom:
      'Cet appareil ne fait partie d’aucun salon chiffré pour ce canal. Si le canal en a déjà un, partagez l’identifiant de cet appareil avec un propriétaire ou un administrateur pour qu’il l’ajoute. Sinon, un propriétaire ou un administrateur le crée.',
    roomExists:
      'Ce canal a déjà un salon chiffré. Partagez l’identifiant de cet appareil avec un propriétaire ou un administrateur pour qu’il l’ajoute.',
    create: 'Créer le salon chiffré',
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
    unsaved: 'Distribué · non conservé sur cet appareil après un rechargement',
    failed: 'Non envoyé',
    undecryptable: 'Ce message ne peut pas être déchiffré sur cet appareil.',
    attachmentUnavailable: (name: string) =>
      `Fichier « ${name} » — les fichiers chiffrés ne s’ouvrent pas encore dans le navigateur.`,
    composerLabel: (channel: string) => `Message confidentiel pour #${channel}`,
    send: 'Envoyer chiffré',
    retry: 'Réessayer',
    rejoin: 'Rejoindre le salon',
    addLabel: 'Identifiant de l’appareil à ajouter',
    add: 'Ajouter l’appareil',
    devices: 'Appareils du salon',
    verify: 'Vérifier les appareils',
    codeHint:
      'Comparez chaque code avec le propriétaire de l’appareil par un moyen de confiance (en personne ou par appel). Validez seulement si tous les chiffres correspondent.',
    codesMatch: 'Les codes correspondent',
    trusted: 'Vérifié par vous',
    thisDevice: 'Cet appareil',
    noCode: 'Pas de preuve de signature croisée valide',
    unverifiedHint:
      'Les messages sont chiffrés de bout en bout, mais vous n’avez pas vérifié tous les appareils du salon. Comparez les codes de sécurité dans « Appareils du salon ».',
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
        'Core a désigné le salon chiffré d’un autre canal. Il n’a pas été ouvert ici et rien n’a été envoyé.',
      'catch-up-required':
        'Le relais n’a pas indiqué les appareils d’un ancien changement de membres de ce salon : cet appareil ne peut pas le vérifier et s’est arrêté. Rien n’a été lu ni envoyé.',
      're-admission-required':
        'Cet appareil a été ajouté de nouveau au salon. Son ancienne copie du salon est en pause et rien n’est lu ni envoyé avec elle. Rejoignez le salon pour continuer depuis la nouvelle invitation ; les messages déjà conservés dans ce navigateur restent ici.',
      storage:
        'Ce navigateur n’a pas pu conserver les données nécessaires à cette étape : rien n’a été envoyé. Libérez de l’espace ou quittez la navigation privée, puis réessayez.',
    },
  },
} as const

export type ConfidentialChannelCopy =
  (typeof confidentialChannelCopy)[keyof typeof confidentialChannelCopy]

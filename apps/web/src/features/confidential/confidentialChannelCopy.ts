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
    relayUnavailable:
      'Confidential messaging is unavailable on this server right now. This channel stays end-to-end encrypted: nothing is shown or sent in plaintext. It opens here as soon as the relay is available.',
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
      'operation-cap':
        'The relay was reached but kept nothing: this device has too many refused room changes waiting at this key epoch. Your change is kept here, not lost and not sent in plaintext. Retry in a moment; it is decided once the room moves on.',
      forbidden:
        'You cannot post or change members in this channel right now (you may be muted, or a permission was removed). Nothing was sent in plaintext. A membership change counts only once the relay accepts it; one still waiting here is confirmed or withdrawn when you retry. Retry once you are allowed to post again.',
      'device-unavailable':
        'This device cannot be added right now: it is no longer active, or it has no encryption key ready yet. Nothing changed in the room. Ask its owner to open the app on it (or set up encryption again on a new device), then add it again.',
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
        'The relay no longer has the device list of an older membership change of this room, so this browser cannot check it and stopped for good. Nothing was read or sent. To continue, set up encryption in another browser or browser profile, then ask an owner or admin to add that new device.',
      're-admission-required':
        'This device was added to the room again, but this browser still holds its older copy of the room, which cannot follow. It stopped for good: nothing more is read or sent with it. To continue, set up encryption in another browser or browser profile, then ask an owner or admin to add that new device.',
      storage:
        'This browser could not keep the data this step needs. Nothing was sent in plaintext, but a room change may already have reached the relay and still has to be confirmed here. Free some storage or leave private browsing, then retry. If this keeps happening, this browser’s copy of the room is damaged: set up encryption in another browser or browser profile and ask an owner or admin to add that new device.',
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
    relayUnavailable:
      'La messagerie confidentielle est indisponible sur ce serveur pour l’instant. Ce canal reste chiffré de bout en bout : rien n’est affiché ni envoyé en clair. Il s’ouvrira ici dès que le relais sera disponible.',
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
      'operation-cap':
        'Le relais a répondu sans rien conserver : cet appareil a trop de changements du salon refusés en attente à cette époque de clés. Votre changement est gardé ici, ni perdu ni envoyé en clair. Réessayez dans un instant ; il sera tranché dès que le salon avancera.',
      forbidden:
        'Vous ne pouvez pas publier ni modifier les membres de ce canal pour l’instant (vous êtes peut-être en sourdine, ou une permission a été retirée). Rien n’a été envoyé en clair. Un changement de membres ne compte qu’une fois accepté par le relais ; s’il attend encore ici, il est confirmé ou retiré quand vous réessayez. Réessayez lorsque vous pourrez de nouveau publier.',
      'device-unavailable':
        'Cet appareil ne peut pas être ajouté pour l’instant : il n’est plus actif, ou sa clé de chiffrement n’est pas encore prête. Rien n’a changé dans le salon. Demandez à son propriétaire d’ouvrir l’application sur cet appareil (ou de configurer le chiffrement sur un nouvel appareil), puis ajoutez-le de nouveau.',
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
        'Le relais n’a plus la liste des appareils d’un ancien changement de membres de ce salon : ce navigateur ne peut pas le vérifier et s’est arrêté définitivement. Rien n’a été lu ni envoyé. Pour continuer, configurez le chiffrement dans un autre navigateur ou profil de navigateur, puis demandez à un propriétaire ou à un administrateur d’ajouter ce nouvel appareil.',
      're-admission-required':
        'Cet appareil a été ajouté de nouveau au salon, mais ce navigateur détient encore son ancienne copie du salon, qui ne peut pas suivre. Elle est arrêtée définitivement : plus rien n’est lu ni envoyé avec elle. Pour continuer, configurez le chiffrement dans un autre navigateur ou profil de navigateur, puis demandez à un propriétaire ou à un administrateur d’ajouter ce nouvel appareil.',
      storage:
        'Ce navigateur n’a pas pu conserver les données nécessaires à cette étape. Rien n’a été envoyé en clair, mais un changement du salon a peut-être déjà atteint le relais et doit encore être confirmé ici. Libérez de l’espace ou quittez la navigation privée, puis réessayez. Si cela se reproduit, la copie du salon de ce navigateur est endommagée : configurez le chiffrement dans un autre navigateur ou profil de navigateur et demandez à un propriétaire ou à un administrateur d’ajouter ce nouvel appareil.',
    },
  },
} as const

export type ConfidentialChannelCopy =
  (typeof confidentialChannelCopy)[keyof typeof confidentialChannelCopy]

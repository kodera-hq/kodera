/**
 * Copy for the experimental public IPFS identifiers of the Drive (issue #228). Kept apart from
 * `docsDriveMessages.ts`, which the editor chunk shares, so that only the Drive Explorer's own
 * lazy chunk carries it.
 */
export interface IpfsDriveCopy {
  readonly ipfsExperimentalBadge: string
  readonly ipfsEnable: string
  readonly ipfsDisable: string
  readonly ipfsDisclosure: string
  readonly ipfsRefused: string
  readonly ipfsComputeShort: string
  readonly ipfsComputeFor: (title: string) => string
  readonly ipfsInspectorTitle: (title: string) => string
  readonly ipfsCidLabel: string
  readonly ipfsUriLabel: string
  readonly ipfsSourceNote: string
  readonly ipfsCopyCid: string
  readonly ipfsCopyUri: string
  readonly ipfsCopied: string
  readonly ipfsComputeFailed: string
}

const MESSAGES: Readonly<Record<'fr' | 'en', IpfsDriveCopy>> = {
  fr: {
    ipfsExperimentalBadge: 'Expérimental · IPFS',
    ipfsEnable: 'Activer les identifiants IPFS publics',
    ipfsDisable: 'Désactiver les identifiants IPFS',
    ipfsDisclosure:
      'Fonction expérimentale : calcule sur cet appareil l’identifiant de contenu (CIDv1, raw / sha2-256) de l’export Markdown d’une page publique, pour l’épingler ou le vérifier sur IPFS. Kodera n’envoie rien vers IPFS ; un contenu publié sur IPFS est public et ne peut plus être retiré.',
    ipfsRefused:
      'IPFS expérimental indisponible : réservé aux dossiers publics non confidentiels tant que le partage privé chiffré de bout en bout n’est pas pris en charge.',
    ipfsComputeShort: 'CID IPFS',
    ipfsComputeFor: (title) => `Calculer le CID IPFS de ${title}`,
    ipfsInspectorTitle: (title) => `Identifiant IPFS · ${title}`,
    ipfsCidLabel: 'CIDv1 (raw / sha2-256)',
    ipfsUriLabel: 'URI IPFS',
    ipfsSourceNote: 'Calculé sur l’export Markdown (.md) de la page, octet pour octet.',
    ipfsCopyCid: 'Copier le CID',
    ipfsCopyUri: 'Copier l’URI ipfs://',
    ipfsCopied: 'Copié dans le presse-papiers.',
    ipfsComputeFailed: 'Le CID n’a pas pu être calculé.',
  },
  en: {
    ipfsExperimentalBadge: 'Experimental · IPFS',
    ipfsEnable: 'Enable public IPFS identifiers',
    ipfsDisable: 'Disable IPFS identifiers',
    ipfsDisclosure:
      'Experimental: computes on this device the content identifier (CIDv1, raw / sha2-256) of a public page’s Markdown export, so you can pin or verify it on IPFS. Kodera sends nothing to IPFS; content published on IPFS is public and cannot be taken back.',
    ipfsRefused:
      'Experimental IPFS unavailable: restricted to public, non-confidential folders until end-to-end encrypted private sharing is supported.',
    ipfsComputeShort: 'IPFS CID',
    ipfsComputeFor: (title) => `Compute the IPFS CID of ${title}`,
    ipfsInspectorTitle: (title) => `IPFS identifier · ${title}`,
    ipfsCidLabel: 'CIDv1 (raw / sha2-256)',
    ipfsUriLabel: 'IPFS URI',
    ipfsSourceNote: 'Computed over the page’s Markdown export (.md), byte for byte.',
    ipfsCopyCid: 'Copy CID',
    ipfsCopyUri: 'Copy ipfs:// URI',
    ipfsCopied: 'Copied to the clipboard.',
    ipfsComputeFailed: 'The CID could not be computed.',
  },
}

export function getIpfsDriveCopy(language?: string): IpfsDriveCopy {
  return MESSAGES[language?.startsWith('en') ? 'en' : 'fr']
}

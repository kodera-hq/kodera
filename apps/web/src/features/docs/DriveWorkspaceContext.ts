import { createContext } from 'react'
import type { ChannelSearchEntry } from '../workspace/ChannelSearch'
import type { EspaceStoreLike } from '../espace/liveViewModel'
import type { EspaceSnapshot } from '../espace/matrix/store'
import type { RoomBoundary } from '../confidential/room-boundary'
import type { ChannelDoc } from './ChannelDocsEditor'

export interface DriveDocumentRequest {
  readonly id: string
  readonly channelId: string
  readonly roomId: string
  readonly sequence: number
}

export interface DriveWorkspaceContextValue {
  readonly orgSlug?: string | undefined
  readonly compactPane?: boolean | undefined
  readonly navigationRequestKey?: number | undefined
  readonly onDocumentRequestHandled?: ((sequence: number) => void) | undefined
  readonly onUpdateChannelDocument?:
    ((channelId: string, id: string, patch: { title: string; content: string }) => void) | undefined
  readonly canvasMode?: 'docs' | 'files' | undefined
  readonly workspaceId: string
  readonly store: EspaceStoreLike
  readonly snapshot: EspaceSnapshot
  readonly channels: readonly (ChannelSearchEntry & {
    readonly is_confidential?: boolean | undefined
    readonly isConfidential?: boolean | undefined
    /**
     * Core `ChannelAccess.visibility`, when known: `restricted` keeps public-only features off.
     * Core's member-facing channel list does not always send it: absence proves nothing.
     */
    readonly visibility?: 'organisation' | 'restricted' | undefined
    /**
     * The agent contract's channel audience, when known: `listed` is a restricted channel.
     * Public-only features (experimental IPFS) need an explicit `all`; absence is a refusal.
     */
    readonly audience?: 'all' | 'listed' | undefined
    /** With `audience: 'all'`, the members the channel still excludes: any one is a refusal. */
    readonly denied?: readonly string[] | undefined
    /** Explicit attestation that the channel is open to every member, when no audience is sent. */
    readonly publicUnrestricted?: boolean | undefined
    /** Core's confidential algorithm (`io.kodera.mls.v1`) for an MLS channel. */
    readonly confidential?: string | boolean | null | undefined
  })[]
  readonly documents: readonly ChannelDoc[]
  readonly activeChannelId: string | undefined
  readonly roomBoundary: RoomBoundary | undefined
  readonly isConfidential: boolean
  readonly requestedDocument: DriveDocumentRequest | undefined
  readonly onOpenChannel: (channelId: string) => void
  readonly onOpenDirect: (roomId: string) => void
}

export const DriveWorkspaceContext = createContext<DriveWorkspaceContextValue | null>(null)

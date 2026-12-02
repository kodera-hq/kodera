import type { DocumentComment } from './documentComments'
import type { DocumentAccessRole, WorkspaceCoreTemplateKey } from './pageTree'

export type ChannelDocTemplateChoice = 'blank' | 'meeting' | 'decision' | WorkspaceCoreTemplateKey

export interface ChannelDoc {
  readonly id: string
  readonly channelId: string
  readonly title: string
  readonly content: string
  readonly parentId?: string | null | undefined
  readonly order?: number | undefined
  readonly role?: DocumentAccessRole | undefined
  readonly comments?: readonly DocumentComment[] | undefined
}

export interface ChannelDocsWorkspace {
  readonly docs: readonly ChannelDoc[]
  readonly selectedByChannel: Readonly<Record<string, string>>
}

export const createChannelDocsWorkspace = (): ChannelDocsWorkspace => ({
  docs: [],
  selectedByChannel: {},
})

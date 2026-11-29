import { createContext } from 'react'

/** The mounted switcher requests discovery; route ownership checks do no menu work. */
export const WorkspaceDiscoveryContext = createContext<(() => void) | undefined>(undefined)

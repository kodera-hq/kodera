import type { AuthLifetime } from '../../auth/AuthProvider'
import { bindTelemetryScope, type TelemetryScope } from './consent'

/** The owner and its authority must both survive the deferred consent binding. */
export function deferTelemetryScopeBinding(
  scope: TelemetryScope,
  lifetime: AuthLifetime,
  loadConsent?: () => Promise<{ bindTelemetryScope: typeof bindTelemetryScope }>
): () => void {
  const stamp = lifetime.getRetirementStamp()
  let live = true
  let clear: (() => void) | undefined
  void (loadConsent ? loadConsent() : Promise.resolve({ bindTelemetryScope }))
    .then(({ bindTelemetryScope }) => {
      if (live && lifetime.hasUsableCredential() && lifetime.getRetirementStamp() === stamp)
        clear = bindTelemetryScope(scope, lifetime)
    })
    .catch(() => undefined)
  return () => {
    live = false
    clear?.()
  }
}

// Browser fallback for an Android App Link that did not return to the app.
// This root route must never redeem a grant or run the web callback's sign-in flow.
import { createRoute } from '@tanstack/react-router'
import { useEffect } from 'react'
import { useTranslation } from 'react-i18next'
import { KoderaStageEmblem } from '../ui/StageFrame/KoderaStageEmblem'
import { rootRoute } from './root-route'

function AndroidCallback() {
  const { t } = useTranslation()
  useEffect(() => {
    // Discard the one-use grant without storing it or forwarding it to another URL.
    window.history.replaceState(null, '', '/espace/callback/android')
  }, [])
  return (
    <main className="kodera-stage kodera-stage-screen">
      <KoderaStageEmblem />
      <p role="status" aria-live="polite" className="stage-status stage-status-err">
        {t('console.login.handoff.android-return-failed')}
      </p>
    </main>
  )
}

export const espaceAndroidCallbackRoute = createRoute({
  getParentRoute: () => rootRoute,
  path: '/espace/callback/android',
  component: AndroidCallback,
})

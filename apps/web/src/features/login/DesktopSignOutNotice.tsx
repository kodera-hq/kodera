import { useEffect, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { desktopSignOutPending } from '../../auth/desktopMatrixExchange'
import { Button } from '../../ui/Button/Button'
import { InlineAlert } from '../../ui/InlineAlert/InlineAlert'

export function DesktopSignOutNotice({ issuer }: { issuer?: string | undefined }) {
  const { t } = useTranslation()
  const [pending, setPending] = useState(false)
  const [retrying, setRetrying] = useState(false)

  useEffect(() => {
    let current = true
    const update = () => {
      void desktopSignOutPending(issuer)
        .then((pending) => {
          if (current) setPending(pending)
        })
        .catch(() => undefined)
    }
    const timer = window.setInterval(update, 5000)
    window.addEventListener('focus', update)
    const reconnect = () => {
      void desktopSignOutPending(issuer, true)
        .then((pending) => {
          if (current) setPending(pending)
        })
        .catch(() => undefined)
    }
    window.addEventListener('online', reconnect)
    update()
    return () => {
      current = false
      window.clearInterval(timer)
      window.removeEventListener('focus', update)
      window.removeEventListener('online', reconnect)
    }
  }, [issuer])

  if (!pending) return null
  return (
    <div className="flex items-center gap-2">
      <InlineAlert kind="warning">{t('console.login._.sign-out-finishing')}</InlineAlert>
      <Button
        size="sm"
        variant="secondary"
        loading={retrying}
        onClick={() => {
          setRetrying(true)
          void desktopSignOutPending(issuer, true)
            .then(setPending)
            .catch(() => undefined)
            .finally(() => setRetrying(false))
        }}
      >
        {t('console.common.action-retry')}
      </Button>
    </div>
  )
}

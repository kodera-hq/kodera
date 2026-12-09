import { render, screen } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import i18n from '../i18n'
import { espaceAndroidCallbackRoute } from './espace-android-callback-route'

const AndroidCallback = espaceAndroidCallbackRoute.options.component!

afterEach(() => {
  vi.unstubAllGlobals()
  window.history.replaceState(null, '', '/')
})

describe('the browser fallback for Android sign-in', () => {
  it.each(['fr', 'en'])(
    'discards the grant and explains how to retry in %s without exchanging it',
    async (locale) => {
      await i18n.changeLanguage(locale)
      window.sessionStorage.clear()
      window.localStorage.clear()
      window.history.replaceState(
        null,
        '',
        '/espace/callback/android?state=android&loginToken=single-use#fragment'
      )
      const fetch = vi.fn()
      vi.stubGlobal('fetch', fetch)
      render(<AndroidCallback />)
      expect(screen.getByRole('status')).toHaveTextContent(
        i18n.t('console.login.handoff.android-return-failed')
      )
      expect(window.location.pathname).toBe('/espace/callback/android')
      expect(window.location.search).toBe('')
      expect(window.location.hash).toBe('')
      expect(fetch).not.toHaveBeenCalled()
      expect(window.sessionStorage.length).toBe(0)
      expect(window.localStorage.length).toBe(0)
      expect(screen.queryByRole('link')).toBeNull()
    }
  )
})

package io.kodera.android.entry

import io.kodera.android.R
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FallbackLanguageTests {
    @Test
    @Config(qualifiers = "de")
    fun unsupportedGermanLocaleFallsBackToEnglish() {
        assertEquals("Search", RuntimeEnvironment.getApplication().getString(R.string.discovery_action))
    }

    @Test
    @Config(qualifiers = "fr")
    fun frenchLocaleUsesFrench() {
        assertEquals("Rechercher", RuntimeEnvironment.getApplication().getString(R.string.discovery_action))
    }

    @Test
    @Config(qualifiers = "en")
    fun englishLocaleUsesEnglish() {
        assertEquals("Search", RuntimeEnvironment.getApplication().getString(R.string.discovery_action))
    }
}

package io.kodera.android.proximity

import io.kodera.android.R
import io.kodera.tokens.KoderaTokens
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class ProximityVoluntaryPresentationTests {
    @Test
    fun openThreadLabelsUsePlainNamesInEnglishAndFrench() {
        val labels = mapOf("values" to "Open Around Me", "values-fr" to "Ouvrir À proximité")
        for ((directory, expectedLabel) in labels) {
            val file = File("src/main/res/$directory/strings.xml")
            val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
                .getElementsByTagName("string")
            val strings = (0 until nodes.length).map { nodes.item(it) as Element }
                .associate { it.getAttribute("name") to it.textContent }
            assertEquals("$directory open-thread label", expectedLabel, strings["proximity_voluntary_open_thread"])
            for ((name, value) in strings) {
                for (slug in listOf("#proximity", "#urgence")) {
                    assertFalse("$directory/$name exposes $slug", value.contains(slug, ignoreCase = true))
                }
            }
        }
    }

    private fun peer(rssiDbm: Int?, band: ProximityDistanceBand = ProximityDistanceBand.NEAR, viaLan: Boolean = false) =
        DiscoveredProximityPeer(
            id = "peer-1", handle = "ada", statusNote = "", distanceBand = band,
            viaMdnsLan = viaLan, rssiDbm = rssiDbm, observedAtUnixSeconds = 1_800_000_000L,
        )

    @Test
    fun distanceBadgeClaimsADistanceOnlyFromAMeasuredBleSignal() {
        assertEquals(R.string.proximity_voluntary_band_immediate,
            ProximityVoluntaryPresentation.distanceBadgeLabelRes(peer(rssiDbm = -48, band = ProximityDistanceBand.IMMEDIATE)))
        assertEquals(R.string.proximity_voluntary_band_near,
            ProximityVoluntaryPresentation.distanceBadgeLabelRes(peer(rssiDbm = -65, band = ProximityDistanceBand.NEAR)))
        assertEquals(R.string.proximity_voluntary_band_ambient,
            ProximityVoluntaryPresentation.distanceBadgeLabelRes(peer(rssiDbm = -85, band = ProximityDistanceBand.AMBIENT)))
        // Without RSSI (workspace check-in or local network only) the band is a default, not a measurement.
        for (band in ProximityDistanceBand.entries) {
            assertEquals(R.string.proximity_voluntary_checked_in_badge,
                ProximityVoluntaryPresentation.distanceBadgeLabelRes(peer(rssiDbm = null, band = band)))
        }
        assertEquals(R.string.proximity_voluntary_checked_in_badge,
            ProximityVoluntaryPresentation.distanceBadgeLabelRes(peer(rssiDbm = null, viaLan = true)))
    }

    @Test
    fun liveBadgeOnlyAppearsDuringActivePresence() {
        assertEquals(R.string.proximity_voluntary_live_active, ProximityVoluntaryPresentation.liveBadgeLabelRes(true))
        assertNull(ProximityVoluntaryPresentation.liveBadgeLabelRes(false))
        assertEquals(R.string.proximity_voluntary_inactive_badge,
            ProximityVoluntaryPresentation.statusBadgeLabelRes(isSessionActive = false, hasRadioWarning = false))
        assertEquals(R.string.proximity_voluntary_active_badge,
            ProximityVoluntaryPresentation.statusBadgeLabelRes(isSessionActive = true, hasRadioWarning = false))
        assertEquals(R.string.proximity_voluntary_network_only_badge,
            ProximityVoluntaryPresentation.statusBadgeLabelRes(isSessionActive = true, hasRadioWarning = true))
        assertTrue(ProximityVoluntaryPresentation.showsLiveBadge(isSessionActive = true))
        assertFalse(ProximityVoluntaryPresentation.showsLiveBadge(isSessionActive = false))
    }

    @Test
    fun workspacePendingNoticeShowsOnlyWhileNothingCanStart() {
        assertTrue(ProximityVoluntaryPresentation.showsWorkspacePending(isSessionActive = false, preparing = false, canPrepare = false))
        assertFalse(ProximityVoluntaryPresentation.showsWorkspacePending(isSessionActive = false, preparing = true, canPrepare = false))
        assertFalse(ProximityVoluntaryPresentation.showsWorkspacePending(isSessionActive = false, preparing = false, canPrepare = true))
        assertFalse(ProximityVoluntaryPresentation.showsWorkspacePending(isSessionActive = true, preparing = false, canPrepare = false))
    }

    @Test
    fun radarRipplesOnlyWhileActiveAndNeverUnderReducedMotion() {
        assertEquals(KoderaTokens.Motion.gentle.settlingMillis * 4,
            ProximityVoluntaryPresentation.pulsePeriodMillis(isSessionActive = true, animatorDurationScale = 1f))
        assertNull("Animations removed in system settings: still rings",
            ProximityVoluntaryPresentation.pulsePeriodMillis(isSessionActive = true, animatorDurationScale = 0f))
        assertNull("No session: still rings",
            ProximityVoluntaryPresentation.pulsePeriodMillis(isSessionActive = false, animatorDurationScale = 1f))
        assertEquals(3, ProximityVoluntaryPresentation.RADAR_RING_COUNT)
    }
}

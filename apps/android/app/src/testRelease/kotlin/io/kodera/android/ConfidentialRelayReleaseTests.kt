package io.kodera.android

import io.kodera.android.client.confidential.ConfidentialRelayFeatureGate
import io.kodera.android.client.confidential.ConfidentialRoomStop
import io.kodera.android.confidential.vault.AtomicConfidentialVaultStore
import io.kodera.android.confidential.vault.ConfidentialAuthorityToken
import io.kodera.android.confidential.vault.ConfidentialEngineTransactionProvider
import io.kodera.android.confidential.vault.ConfidentialRelayAppFeatureGate
import io.kodera.android.confidential.vault.ConfidentialRelayVaultBridge
import io.kodera.android.confidential.vault.ConfidentialRoomRecord
import io.kodera.android.confidential.vault.FileConfidentialClaimKeyStore
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Runs against the release source set only (`testReleaseUnitTest`): a release build forces the
 * confidential relay feature gate closed unconditionally regardless of any flag value.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], manifest = Config.NONE)
class ConfidentialRelayReleaseTests {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun testAReleaseBuildForcesConfidentialRelayFeatureGateClosed() {
        assertFalse(BuildConfig.DEBUG)
        assertFalse(ConfidentialRelayAppFeatureGate.create(null).isEnabled)
        assertFalse(ConfidentialRelayAppFeatureGate.create("").isEnabled)
        assertFalse(ConfidentialRelayAppFeatureGate.create("false").isEnabled)
        assertFalse(ConfidentialRelayAppFeatureGate.create("true").isEnabled)

        val authority = ConfidentialAuthorityToken()
        val store = AtomicConfidentialVaultStore(temporary.root.canonicalFile, "release-vault", {})
        val claimStore = FileConfidentialClaimKeyStore(store.vaultDir, authority, checkNotMainThread = {})
        val provider = object : ConfidentialEngineTransactionProvider {
            override fun nextRoomTransaction(roomId: String, current: ConfidentialRoomRecord, epoch: ULong, effectiveCursor: ULong) = null
            override fun terminalStopTransaction(roomId: String, current: ConfidentialRoomRecord, stop: ConfidentialRoomStop) = null
        }
        val bridge = ConfidentialRelayVaultBridge(store, claimStore, authority, provider, flagValue = "true")
        assertFalse(bridge.featureGate.isEnabled)

        // Even invoking the internal constructor with a debug-enabled gate MUST remain disabled in Release!
        val forcedInternal = ConfidentialRelayVaultBridge(
            store,
            claimStore,
            authority,
            provider,
            ConfidentialRelayFeatureGate(isDebugBuild = true, flagValue = "true"),
        )
        assertFalse(forcedInternal.featureGate.isEnabled)
    }
}

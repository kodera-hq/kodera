package io.kodera.android

import io.kodera.android.confidential.vault.ConfidentialRelayAppFeatureGate
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Runs against the release source set only (`testReleaseUnitTest`): a release build forces the
 * confidential relay feature gate closed unconditionally regardless of any flag value.
 */
class ConfidentialRelayReleaseTests {
    @Test fun testAReleaseBuildForcesConfidentialRelayFeatureGateClosed() {
        assertFalse(BuildConfig.DEBUG)
        assertFalse(ConfidentialRelayAppFeatureGate.create(null).isEnabled)
        assertFalse(ConfidentialRelayAppFeatureGate.create("").isEnabled)
        assertFalse(ConfidentialRelayAppFeatureGate.create("false").isEnabled)
        assertFalse(ConfidentialRelayAppFeatureGate.create("true").isEnabled)
    }
}

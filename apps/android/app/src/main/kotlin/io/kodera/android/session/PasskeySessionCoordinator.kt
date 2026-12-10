package io.kodera.android.session

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.kodera.android.domain.PasskeyAssertion
import io.kodera.android.domain.PasskeyBackupPolicy
import io.kodera.android.domain.PasskeyChallenge
import io.kodera.android.domain.PasskeyDeviceBinding
import io.kodera.android.domain.PasskeyResidencyPosture
import io.kodera.android.domain.TrustPolicy
import io.kodera.android.domain.VerifiedPasskeyRegistration

/**
 * Session-scoped coordinator tracking universal ES256 Passkey device-key binding
 * (`PasskeyBackupPolicy.UNIVERSAL` default, zero AAGUID lock-in).
 */
class PasskeySessionCoordinator {
    private var activeBinding: PasskeyDeviceBinding? = null

    var organisationId by mutableStateOf<String?>(null)
        private set

    var isBound by mutableStateOf(false)
        private set

    var rpId by mutableStateOf<String?>(null)
        private set

    var backupPolicy by mutableStateOf(PasskeyBackupPolicy.UNIVERSAL)
        private set

    var residencyPosture by mutableStateOf<PasskeyResidencyPosture?>(null)
        private set

    var verifiedAssertionCount by mutableIntStateOf(0)
        private set

    @Synchronized
    fun configureOrganisation(incomingOrganisationId: String?) {
        if (incomingOrganisationId != null && !TrustPolicy.canonicalNonNilUUID(incomingOrganisationId)) {
            return
        }
        if (organisationId == incomingOrganisationId) return
        clear()
        organisationId = incomingOrganisationId
    }

    @Synchronized
    fun bindDeviceKey(binding: PasskeyDeviceBinding) {
        organisationId = binding.organisationId
        activeBinding = binding
        isBound = true
        rpId = binding.rpId
        backupPolicy = binding.backupPolicy
        residencyPosture = binding.lastResidencyPosture
        verifiedAssertionCount = binding.verifiedAssertionCount
    }

    @Synchronized
    fun bindVerifiedRegistration(registration: VerifiedPasskeyRegistration) {
        bindDeviceKey(registration.binding)
        residencyPosture = registration.residencyPosture
    }

    @Synchronized
    fun issueChallenge(nowUnixSeconds: Long, lifetimeSeconds: Long = 60L): PasskeyChallenge? {
        val currentOrg = organisationId ?: return null
        val binding = activeBinding ?: return null
        return binding.issueChallenge(currentOrg, nowUnixSeconds, lifetimeSeconds)
    }

    @Synchronized
    fun verifyAssertion(
        challenge: PasskeyChallenge,
        assertion: PasskeyAssertion,
        nowUnixSeconds: Long,
    ): PasskeyResidencyPosture? {
        val currentOrg = organisationId ?: return null
        val binding = activeBinding ?: return null
        val posture = binding.verifyAssertion(currentOrg, challenge, assertion, nowUnixSeconds)
        residencyPosture = posture
        verifiedAssertionCount = binding.verifiedAssertionCount
        return posture
    }

    @Synchronized
    fun clear() {
        activeBinding = null
        isBound = false
        rpId = null
        backupPolicy = PasskeyBackupPolicy.UNIVERSAL
        residencyPosture = null
        verifiedAssertionCount = 0
    }
}

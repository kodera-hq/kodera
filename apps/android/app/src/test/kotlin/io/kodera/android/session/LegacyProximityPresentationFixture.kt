package io.kodera.android.session

import io.kodera.android.R
import io.kodera.android.domain.ProximityBeaconV2Error

/** Test-only labels retained for the legacy radio controller witnesses. */
internal fun proximityPostureLabelRes(posture: LocalBleRadioPosture): Int = when (posture) {
    LocalBleRadioPosture.Unprovisioned -> R.string.proximity_v2_posture_unprovisioned
    LocalBleRadioPosture.AwaitingForegroundConsent -> R.string.proximity_v2_posture_consent_required
    LocalBleRadioPosture.SuspendedInBackground -> R.string.proximity_v2_posture_suspended
    LocalBleRadioPosture.ReadyForLocalRadio -> R.string.proximity_v2_posture_ready
    is LocalBleRadioPosture.ScanningWindowActive -> R.string.proximity_v2_posture_scanning
    is LocalBleRadioPosture.Throttled -> when (posture.reason) {
        ProximityBeaconV2Error.BATTERY_BUDGET_EXCEEDED -> R.string.proximity_v2_posture_battery_guard
        else -> R.string.proximity_v2_posture_duty_throttled
    }
}

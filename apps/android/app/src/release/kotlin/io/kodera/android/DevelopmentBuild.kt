package io.kodera.android

import io.kodera.android.domain.LoopbackPolicy
import io.kodera.android.client.MatrixRoomClient

/** Release builds: no plain-HTTP origin and no development realm, whatever local.properties says. */
internal object DevelopmentBuild {
    val matrixSsoCallbackUri: String = MatrixRoomClient.DEFAULT_SSO_CALLBACK_URI
    val loopback: LoopbackPolicy = LoopbackPolicy.REFUSE
    val developmentIssuer: String get() = ""
}

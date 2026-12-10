package io.kodera.android.snapshots

import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.Rule
import org.junit.experimental.categories.Category

/** Tests requiring the host activity contributed by debugImplementation. */
interface DebugManifestTest

/** Extend from any package: JUnit inherits the release-excluded category and rule. */
@Category(DebugManifestTest::class)
abstract class DebugComposeTest {
    @get:Rule val compose = createComposeRule()
}

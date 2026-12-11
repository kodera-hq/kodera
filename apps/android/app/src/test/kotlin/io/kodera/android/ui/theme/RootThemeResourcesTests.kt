package io.kodera.android.ui.theme

import androidx.compose.ui.graphics.toArgb
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/** The launch window is dark before Compose draws, in day and night configurations (p0-theme R3, R4). */
class RootThemeResourcesTests {
    private val res = File("src/main/res")
    private val styleFiles = listOf("values", "values-night").map { File(res, "$it/styles.xml") }

    @Test
    fun windowBackgroundIsTheDarkTokenPage() {
        val colors = elements(File(res, "values/colors.xml"), "color").associate { it.getAttribute("name") to it.textContent.trim() }
        assertEquals("#08090A", colors["window_background"]?.uppercase())
        val page = RootTheme.palette.page.toArgb()
        assertEquals(String.format("#%06X", page and 0xFFFFFF), colors["window_background"]?.uppercase())
        assertEquals(0xFF, page ushr 24)
    }

    @Test
    fun koderaWindowThemeIsDarkInEveryConfiguration() {
        assertTrue(styleFiles.first().isFile)
        for (file in styleFiles.filter(File::isFile)) {
            val theme = elements(file, "style").single { it.getAttribute("name") == "Theme.Kodera" }
            val parent = theme.getAttribute("parent")
            assertTrue("$file: Theme.Kodera has no parent", parent.isNotEmpty())
            assertFalse("$file: Theme.Kodera parent $parent is light", parent.contains("Light"))
            val items = theme.getElementsByTagName("item").let { list ->
                (0 until list.length).map { list.item(it) as Element }.associate { it.getAttribute("name") to it.textContent.trim() }
            }
            for (name in listOf("android:windowBackground", "android:statusBarColor", "android:navigationBarColor")) {
                assertEquals("$file: $name", "@color/window_background", items[name])
            }
            assertFalse("$file: light status bar icons", items["android:windowLightStatusBar"] == "true")
            assertFalse("$file: light navigation bar icons", items["android:windowLightNavigationBar"] == "true")
        }
    }

    private fun elements(file: File, tag: String): List<Element> {
        val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).getElementsByTagName(tag)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }
}

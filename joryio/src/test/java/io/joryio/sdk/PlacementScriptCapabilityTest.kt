package io.joryio.sdk

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * `placements.script` (BACKLOG D590): sent with `content.html` only when
 * allowCustomScriptsInAppMessages is on too, and only if a host-declared
 * renderer says it runs custom code. Pinned in the source (the instance needs
 * a full init); the backend parity suite pins the same line.
 */
class PlacementScriptCapabilityTest {
    private val src = listOf(File("src/main/java/io/joryio/sdk/Joryio.kt"), File("joryio/src/main/java/io/joryio/sdk/Joryio.kt")).first { it.exists() }.readText()

    @Test
    fun `the capability rule`() {
        assertTrue(src.contains("""if (allowCustomScriptsInAppMessages && placementsRunScripts()) caps += "placements.script""""))
        assertTrue(src.contains("""placementHostCapabilities?.contains("placements.script") ?: true"""))
        assertTrue(src.contains("val placementViewsRunCustomCode: Boolean get() = allowHtmlJsInAppMessages && allowCustomScriptsInAppMessages"))
    }
}

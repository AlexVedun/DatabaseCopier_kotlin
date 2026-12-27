package com.example.databasecopier.ui

import atlantafx.base.theme.PrimerDark
import atlantafx.base.theme.PrimerLight
import com.example.databasecopier.hasNativeMacAdaptiveIcon
import com.example.databasecopier.resolveAppIconResourcePath
import javafx.application.Application
import javafx.application.ColorScheme
import javafx.application.Platform
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import javax.imageio.ImageIO

class ThemeManagerTest {

    private lateinit var originalThemeFile: File
    private lateinit var originalMode: AppThemeMode
    private lateinit var tempThemeFile: File

    @BeforeEach
    fun setUp() {
        originalThemeFile = ThemeManager.themeFile
        originalMode = ThemeManager.currentMode
        tempThemeFile = Files.createTempFile("theme-manager-test-", ".txt").toFile()
        ThemeManager.themeFile = tempThemeFile
    }

    @AfterEach
    fun tearDown() {
        ThemeManager.themeFile = originalThemeFile
        ThemeManager.currentMode = originalMode
        runCatching { tempThemeFile.delete() }
    }

    private fun ensureJavaFxToolkit(): Boolean {
        val latch = CountDownLatch(1)
        return try {
            Platform.startup { latch.countDown() }
            latch.await()
            true
        } catch (_: IllegalStateException) {
            Platform.runLater { latch.countDown() }
            latch.await()
            true
        } catch (_: UnsupportedOperationException) {
            false
        }
    }

    @Test
    fun `parses GNOME and XDG Desktop Portal color-scheme outputs`() {
        assertEquals(true, ThemeManager.parseLinuxDarkPreference(null, "'prefer-dark'"))
        assertEquals(false, ThemeManager.parseLinuxDarkPreference(null, "'prefer-light'"))
        assertNull(ThemeManager.parseLinuxDarkPreference(null, "'default'"))

        assertEquals(true, ThemeManager.parseLinuxDarkPreference("(<<uint32 1>>,)", "'default'"))
        assertEquals(false, ThemeManager.parseLinuxDarkPreference("(<<uint32 2>>,)", "'default'"))
        assertNull(ThemeManager.parseLinuxDarkPreference("(<<uint32 0>>,)", "'default'"))
    }

    @Test
    fun `detectSystemDark falls back to JavaFX ColorScheme when portal has no preference`() {
        assertTrue(
            ThemeManager.detectSystemDark(
                osName = "linux",
                fxColorScheme = ColorScheme.DARK,
                linuxPortalScheme = "(<<uint32 0>>,)",
                gnomeColorScheme = "'default'",
            )
        )
        assertFalse(
            ThemeManager.detectSystemDark(
                osName = "linux",
                fxColorScheme = ColorScheme.LIGHT,
                linuxPortalScheme = "(<<uint32 0>>,)",
                gnomeColorScheme = "'default'",
            )
        )
        assertTrue(
            ThemeManager.detectSystemDark(
                osName = "linux",
                fxColorScheme = ColorScheme.LIGHT,
                linuxPortalScheme = "(<<uint32 1>>,)",
                gnomeColorScheme = "'prefer-dark'",
            )
        )
    }

    @Test
    fun `runCommandCapture times out and terminates hung command without blocking`() {
        val result = ThemeManager.runCommandCapture("sh", "-c", "sleep 5", timeoutMs = 100L)
        assertNull(result)
    }

    @Test
    fun `resolveAppIconResourcePath selects themed icons on macOS and default icon elsewhere`() {
        assertEquals("/database-copier-macos-light.png", resolveAppIconResourcePath(isDark = false, osName = "Mac OS X"))
        assertEquals("/database-copier-macos-dark.png", resolveAppIconResourcePath(isDark = true, osName = "Mac OS X"))
        assertEquals("/database-copier.png", resolveAppIconResourcePath(isDark = false, osName = "Linux"))
        assertEquals("/database-copier.png", resolveAppIconResourcePath(isDark = true, osName = "Linux"))
        assertEquals("/database-copier.png", resolveAppIconResourcePath(isDark = true, osName = "Windows 11"))
    }

    @Test
    fun `macOS light and dark icon resources follow HIG padding and differ in brightness`() {
        val lightStream = ThemeManagerTest::class.java.getResourceAsStream("/database-copier-macos-light.png")
        val darkStream = ThemeManagerTest::class.java.getResourceAsStream("/database-copier-macos-dark.png")
        assertNotNull(lightStream, "Light macOS icon resource must exist")
        assertNotNull(darkStream, "Dark macOS icon resource must exist")

        val lightImg = lightStream!!.use(ImageIO::read)
        val darkImg = darkStream!!.use(ImageIO::read)

        for ((label, img) in listOf("light" to lightImg, "dark" to darkImg)) {
            assertEquals(512, img.width, "$label icon width must be 512")
            assertEquals(512, img.height, "$label icon height must be 512")

            // Outer HIG margin must be transparent
            for ((x, y) in listOf(0 to 0, 511 to 0, 0 to 511, 511 to 511, 256 to 10, 10 to 256)) {
                val alpha = (img.getRGB(x, y) ushr 24) and 0xFF
                assertEquals(0, alpha, "$label icon pixel ($x, $y) must be transparent for HIG padding")
            }

            // Inside squircle must be opaque
            val centerAlpha = (img.getRGB(256, 120) ushr 24) and 0xFF
            assertEquals(255, centerAlpha, "$label icon background pixel inside squircle must be opaque")
        }

        // Background of light icon (blue) must be visibly brighter than dark icon (charcoal)
        fun luminance(argb: Int): Double {
            val r = (argb ushr 16) and 0xFF
            val g = (argb ushr 8) and 0xFF
            val b = argb and 0xFF
            return 0.2126 * r + 0.7152 * g + 0.0722 * b
        }

        val lightBgLum = luminance(lightImg.getRGB(256, 120))
        val darkBgLum = luminance(darkImg.getRGB(256, 120))
        assertTrue(
            lightBgLum > darkBgLum + 30.0,
            "Light macOS icon background ($lightBgLum) must be brighter than dark ($darkBgLum)",
        )
    }

    @Test
    fun `macOS icns file is valid and includes 1024x1024 ic10 chunk`() {
        val icnsFile = File("packaging/macos/database-copier.icns")
        assertTrue(icnsFile.isFile, "packaging/macos/database-copier.icns must exist")
        val bytes = icnsFile.readBytes()
        assertTrue(bytes.size > 16)
        assertEquals("icns", String(bytes, 0, 4, Charsets.US_ASCII))

        val chunks = mutableListOf<String>()
        var pos = 8
        while (pos + 8 <= bytes.size) {
            val tag = String(bytes, pos, 4, Charsets.US_ASCII)
            val size = ByteBuffer.wrap(bytes, pos + 4, 4).int
            assertTrue(size >= 8 && pos + size <= bytes.size, "Invalid ICNS chunk $tag size $size")
            chunks.add(tag)
            pos += size
        }
        assertTrue(chunks.contains("ic10"), "ICNS must include ic10 (1024x1024) chunk, found: $chunks")
    }

    @Test
    fun `Icon Composer bundle has valid manifest and regular 1024x1024 transparent assets`() {
        val iconBundleDir = File("packaging/macos/AppIcon.icon")
        val iconJsonFile = iconBundleDir.resolve("icon.json")
        val assetsDir = iconBundleDir.resolve("Assets")
        assertTrue(iconJsonFile.isFile, "packaging/macos/AppIcon.icon/icon.json must exist")
        assertTrue(assetsDir.isDirectory, "packaging/macos/AppIcon.icon/Assets must exist")

        val root = Json.parseToJsonElement(iconJsonFile.readText()).jsonObject
        assertNotNull(root["supported-platforms"], "icon.json must declare supported-platforms")

        val fillSpecs = root["fill-specializations"]?.jsonArray
        assertNotNull(fillSpecs, "icon.json must declare fill-specializations")
        assertTrue(
            fillSpecs!!.any { it.jsonObject["appearance"] == null },
            "fill-specializations must include a default/light entry",
        )
        assertTrue(
            fillSpecs.any { it.jsonObject["appearance"]?.jsonPrimitive?.content == "dark" },
            "fill-specializations must include a dark appearance entry",
        )

        val groups = root["groups"]?.jsonArray
        assertNotNull(groups)
        val layerImageNames = groups!!.flatMap { group ->
            group.jsonObject["layers"]?.jsonArray.orEmpty().map { layer ->
                layer.jsonObject["image-name"]!!.jsonPrimitive.content
            }
        }
        assertTrue(layerImageNames.isNotEmpty(), "icon.json must reference at least one layer image")

        for (imageName in layerImageNames) {
            val assetFile = assetsDir.resolve(imageName)
            assertTrue(assetFile.isFile, "Asset $imageName must exist")
            assertFalse(
                Files.isSymbolicLink(assetFile.toPath()),
                "Asset $imageName must be a regular file (actool rejects symlinks in CI)",
            )
            val img = ImageIO.read(assetFile)
            assertEquals(1024, img.width, "$imageName width must be 1024")
            assertEquals(1024, img.height, "$imageName height must be 1024")
            assertEquals(0, (img.getRGB(0, 0) ushr 24) and 0xFF, "$imageName corner must be transparent")
            assertEquals(255, (img.getRGB(512, 512) ushr 24) and 0xFF, "$imageName center arrow must be opaque")
        }
    }

    @Test
    fun `hasNativeMacAdaptiveIcon returns true only on macOS 26+ with embedded Assets_car`() {
        val tempDir = Files.createTempDirectory("mac-adaptive-icon-test-").toFile()
        try {
            val bundleDir = tempDir.resolve("database-copier.app")
            val launcherPath = bundleDir.resolve("Contents/MacOS/database-copier").absolutePath
            val assetsCar = bundleDir.resolve("Contents/Resources/Assets.car")
            assetsCar.parentFile.mkdirs()

            // Assets.car missing -> false
            assertFalse(
                hasNativeMacAdaptiveIcon(
                    osName = "Mac OS X",
                    osVersion = "26.0",
                    jpackageAppPath = launcherPath,
                )
            )

            assetsCar.writeBytes(byteArrayOf(1, 2, 3))

            assertTrue(
                hasNativeMacAdaptiveIcon(
                    osName = "Mac OS X",
                    osVersion = "26.0",
                    jpackageAppPath = launcherPath,
                )
            )
            assertFalse(
                hasNativeMacAdaptiveIcon(
                    osName = "Mac OS X",
                    osVersion = "15.4",
                    jpackageAppPath = launcherPath,
                )
            )
            assertFalse(
                hasNativeMacAdaptiveIcon(
                    osName = "Linux",
                    osVersion = "26.0",
                    jpackageAppPath = launcherPath,
                )
            )
            assertFalse(
                hasNativeMacAdaptiveIcon(
                    osName = "Mac OS X",
                    osVersion = "26.0",
                    jpackageAppPath = null,
                )
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `switches userAgentStylesheet between PrimerLight and PrimerDark using isolated theme file`() {
        assumeTrue(ensureJavaFxToolkit(), "JavaFX DISPLAY is not available in this environment")
        val latch = CountDownLatch(1)
        val observedDarkStates = mutableListOf<Boolean>()
        val listener: (Boolean) -> Unit = { observedDarkStates.add(it) }
        Platform.runLater {
            try {
                ThemeManager.addDarkModeListener(listener)

                ThemeManager.setMode(AppThemeMode.DARK)
                assertEquals(PrimerDark().userAgentStylesheet, Application.getUserAgentStylesheet())
                assertEquals("DARK", tempThemeFile.readText())
                assertTrue(observedDarkStates.lastOrNull() == true)

                ThemeManager.setMode(AppThemeMode.LIGHT)
                assertEquals(PrimerLight().userAgentStylesheet, Application.getUserAgentStylesheet())
                assertEquals("LIGHT", tempThemeFile.readText())
                assertTrue(observedDarkStates.lastOrNull() == false)
            } finally {
                ThemeManager.removeDarkModeListener(listener)
                latch.countDown()
            }
        }
        latch.await()
    }
}

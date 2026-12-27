package com.example.databasecopier.update

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.UUID

class AppUpdaterTest {

    private fun runRealCommand(command: List<String>): AppUpdater.CommandResult {
        val process = ProcessBuilder(command)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText().trim() }
        val exitCode = process.waitFor()
        return AppUpdater.CommandResult(exitCode = exitCode, output = output)
    }

    private fun createFakeOpenScript(dir: File, body: String): File {
        val script = File(dir, "fake-open.sh")
        script.writeText("#!/bin/sh\nset -u\n$body\n")
        assertTrue(script.setExecutable(true), "fake-open.sh must be executable")
        return script
    }

    @Test
    fun `compares semantic versions accurately`() {
        assertTrue(AppUpdater.compareVersions("1.2.8", "1.2.7") > 0)
        assertTrue(AppUpdater.compareVersions("v1.10.0", "1.2.9") > 0)
        assertTrue(AppUpdater.compareVersions("2.0.0", "1.99.99") > 0)
        assertEquals(0, AppUpdater.compareVersions("v1.2.7", "1.2.7"))
        assertTrue(AppUpdater.compareVersions("1.2.6", "1.2.7") < 0)
    }

    @Test
    fun `update refuses to replace application while a copy session is running`() {
        assertThrows(IOException::class.java) {
            AppUpdater.ensureNoRunningCopies { true }
        }
        AppUpdater.ensureNoRunningCopies { false }
    }

    @Test
    fun `parses GitHub release JSON and selects platform asset`() {
        val sampleJson = """
            {
              "tag_name": "v1.3.0",
              "html_url": "https://github.com/AlexVedun/DatabaseCopier_kotlin/releases/tag/v1.3.0",
              "body": "Bug fixes and improvements",
              "assets": [
                {
                  "name": "database-copier-1.3.0-x86_64.AppImage",
                  "browser_download_url": "https://example.com/database-copier-1.3.0-x86_64.AppImage",
                  "size": 75000000
                },
                {
                  "name": "database-copier-1.3.0.dmg",
                  "browser_download_url": "https://example.com/database-copier-1.3.0.dmg",
                  "size": 68000000
                },
                {
                  "name": "database-copier-1.3.0.exe",
                  "browser_download_url": "https://example.com/database-copier-1.3.0.exe",
                  "size": 64000000
                }
              ]
            }
        """.trimIndent()

        val macRelease = AppUpdater.parseReleaseJson(sampleJson, UpdatePlatform.MACOS)
        assertEquals("1.3.0", macRelease.version)
        assertEquals("v1.3.0", macRelease.tagName)
        assertEquals("Bug fixes and improvements", macRelease.releaseNotes)
        assertNotNull(macRelease.asset)
        assertEquals("database-copier-1.3.0.dmg", macRelease.asset?.name)

        val linuxRelease = AppUpdater.parseReleaseJson(sampleJson, UpdatePlatform.LINUX)
        assertEquals("database-copier-1.3.0-x86_64.AppImage", linuxRelease.asset?.name)

        val windowsRelease = AppUpdater.parseReleaseJson(sampleJson, UpdatePlatform.WINDOWS)
        assertEquals("database-copier-1.3.0.exe", windowsRelease.asset?.name)
    }

    @Test
    fun `resolves enclosing macOS app bundle path`() {
        val resolved = AppUpdater.resolveMacAppBundlePath(
            jpackageAppPath = "/Applications/database-copier.app/Contents/MacOS/database-copier",
            processCommandPath = null,
            codeSourcePath = null,
        )
        assertEquals(File("/Applications/database-copier.app"), resolved)

        val fallback = AppUpdater.resolveMacAppBundlePath(
            jpackageAppPath = "/usr/local/bin/java",
            processCommandPath = "/usr/local/bin/java",
            codeSourcePath = "/tmp/build/libs/app.jar",
            defaultApplicationsDir = File("/Applications"),
        )
        assertEquals(File("/Applications/database-copier.app"), fallback)
    }

    @Test
    fun `macOS DMG update stages, clears xattr, detaches DMG, then swaps via external shell before shutdown`() {
        val tempDir = Files.createTempDirectory("mac-update-test-").toFile()
        try {
            val dmgFile = File(tempDir, "database-copier-1.3.0.dmg").apply { writeText("fake-dmg") }
            val targetApp = File(tempDir, "Applications/database-copier.app").apply { mkdirs() }

            val commands = mutableListOf<List<String>>()
            var shutdownCalled = false

            AppUpdater.installMacDmgAndRestart(
                dmgFile = dmgFile,
                targetAppBundle = targetApp,
                commandRunner = { cmd ->
                    commands.add(cmd)
                    if (cmd.take(2) == listOf("hdiutil", "attach")) {
                        val mountPointPath = cmd[cmd.indexOf("-mountpoint") + 1]
                        File(mountPointPath, "database-copier.app").mkdirs()
                    }
                    AppUpdater.CommandResult(exitCode = 0, output = "")
                },
                onShutdown = {
                    assertFalse(dmgFile.exists(), "DMG must be deleted BEFORE shutdown is triggered")
                    shutdownCalled = true
                },
            )

            assertEquals(5, commands.size)
            assertEquals(listOf("hdiutil", "attach", "-nobrowse", "-readonly", "-mountpoint"), commands[0].take(5))
            assertEquals(dmgFile.absolutePath, commands[0].last())

            assertEquals("ditto", commands[1][0])
            assertTrue(commands[1][1].endsWith("/database-copier.app"))
            val stagedPath = commands[1][2]
            assertTrue(stagedPath.contains(".database-copier.app.staging-"))
            assertEquals(targetApp.parentFile.absolutePath, File(stagedPath).parentFile.absolutePath)

            assertEquals(listOf("xattr", "-cr", stagedPath), commands[2])

            assertEquals(listOf("hdiutil", "detach"), commands[3].take(2))
            assertEquals("-quiet", commands[3].last())

            assertEquals("/bin/sh", commands[4][0])
            assertEquals("-c", commands[4][1])
            assertEquals(targetApp.absolutePath, commands[4][4])
            assertEquals(stagedPath, commands[4][5])
            assertEquals(File(targetApp.parentFile, "database-copier.app.old").absolutePath, commands[4][6])

            // JVM никогда не вызывает mv/rm/open после начала замены targetAppBundle
            assertFalse(commands.any { it.firstOrNull() in setOf("mv", "rm", "open") })
            assertTrue(shutdownCalled)
            assertFalse(dmgFile.exists(), "Temporary DMG file should be deleted after update")
        } finally {
            AppUpdater.deleteTreeNoFollowLinks(tempDir.toPath())
        }
    }

    @Test
    fun `macOS DMG update leaves target untouched and cleans staging when ditto fails`() {
        val tempDir = Files.createTempDirectory("mac-update-ditto-fail-test-").toFile()
        try {
            val dmgFile = File(tempDir, "database-copier-1.3.0.dmg").apply { writeText("fake-dmg") }
            val targetApp = File(tempDir, "Applications/database-copier.app").apply { mkdirs() }
            val targetMarker = File(targetApp, "Contents/marker.txt").apply {
                parentFile.mkdirs()
                writeText("original-version")
            }

            val commands = mutableListOf<List<String>>()
            var stagedDir: File? = null
            var shutdownCalled = false

            assertThrows(IOException::class.java) {
                AppUpdater.installMacDmgAndRestart(
                    dmgFile = dmgFile,
                    targetAppBundle = targetApp,
                    commandRunner = { cmd ->
                        commands.add(cmd)
                        when {
                            cmd.take(2) == listOf("hdiutil", "attach") -> {
                                val mountPointPath = cmd[cmd.indexOf("-mountpoint") + 1]
                                File(mountPointPath, "database-copier.app").mkdirs()
                                AppUpdater.CommandResult(0, "")
                            }
                            cmd.firstOrNull() == "ditto" -> {
                                stagedDir = File(cmd[2]).apply {
                                    mkdirs()
                                    File(this, "partial.txt").writeText("partial")
                                }
                                AppUpdater.CommandResult(1, "Disk full")
                            }
                            cmd.take(3) == listOf("rm", "-rf", "--") -> {
                                AppUpdater.deleteTreeNoFollowLinks(File(cmd[3]).toPath())
                                AppUpdater.CommandResult(0, "")
                            }
                            else -> AppUpdater.CommandResult(0, "")
                        }
                    },
                    onShutdown = { shutdownCalled = true },
                )
            }

            assertEquals("original-version", targetMarker.readText())
            assertNotNull(stagedDir)
            assertFalse(stagedDir!!.exists(), "Staging directory must be cleaned up on ditto failure")
            assertTrue(commands.any { it.take(2) == listOf("hdiutil", "detach") })
            assertFalse(commands.any { it.firstOrNull() == "/bin/sh" })
            assertFalse(commands.any { it.firstOrNull() == "mv" })
            assertFalse(shutdownCalled)
        } finally {
            AppUpdater.deleteTreeNoFollowLinks(tempDir.toPath())
        }
    }

    @Test
    fun `macOS DMG update never deletes through mounted Applications symlink when ditto and detach both fail`() {
        val tempDir = Files.createTempDirectory("mac-update-symlink-safety-").toFile()
        try {
            val fakeApplications = File(tempDir, "fake-Applications").apply { mkdirs() }
            val currentApp = File(fakeApplications, "database-copier.app")
            val currentMarker = File(currentApp, "Contents/marker.txt").apply {
                parentFile.mkdirs()
                writeText("database-copier-1.3.0")
            }
            val otherAppPlist = File(fakeApplications, "OtherApp.app/Contents/Info.plist").apply {
                parentFile.mkdirs()
                writeText("other-app-data")
            }
            val safariMarker = File(fakeApplications, "Safari.app/marker.txt").apply {
                parentFile.mkdirs()
                writeText("safari-data")
            }
            val dmgFile = File(tempDir, "database-copier-1.3.1.dmg").apply { writeText("fake-dmg") }
            var mountPointDir: File? = null

            assertThrows(IOException::class.java) {
                AppUpdater.installMacDmgAndRestart(
                    dmgFile = dmgFile,
                    targetAppBundle = currentApp,
                    commandRunner = { cmd ->
                        when {
                            cmd.take(2) == listOf("hdiutil", "attach") -> {
                                val mountPoint = File(cmd[cmd.indexOf("-mountpoint") + 1])
                                mountPointDir = mountPoint
                                File(mountPoint, "database-copier.app").mkdirs()
                                Files.createSymbolicLink(
                                    File(mountPoint, "Applications").toPath(),
                                    fakeApplications.toPath(),
                                )
                                AppUpdater.CommandResult(0, "")
                            }
                            cmd.firstOrNull() == "ditto" -> {
                                AppUpdater.CommandResult(1, "ditto failed")
                            }
                            cmd.take(2) == listOf("hdiutil", "detach") -> {
                                AppUpdater.CommandResult(16, "Resource busy")
                            }
                            else -> AppUpdater.CommandResult(0, "")
                        }
                    },
                    onShutdown = {},
                )
            }

            assertTrue(otherAppPlist.exists(), "OtherApp.app must remain untouched")
            assertEquals("other-app-data", otherAppPlist.readText())
            assertTrue(safariMarker.exists(), "Safari.app must remain untouched")
            assertEquals("safari-data", safariMarker.readText())
            assertTrue(currentMarker.exists(), "database-copier.app must remain untouched")
            assertEquals("database-copier-1.3.0", currentMarker.readText())
            assertNotNull(mountPointDir)
            assertTrue(mountPointDir!!.exists(), "Mount point must not be recursively deleted while detach failed")
        } finally {
            AppUpdater.deleteTreeNoFollowLinks(tempDir.toPath())
        }
    }

    @Test
    fun `macOS swap script replaces target, cleans stale backup, awaits token, and removes backup on success`() {
        val tempDir = Files.createTempDirectory("mac-swap-success-").toFile()
        try {
            val fakeApps = File(tempDir, "Applications").apply { mkdirs() }
            val targetApp = File(fakeApps, "database-copier.app")
            val stagingApp = File(fakeApps, ".database-copier.app.staging-123")
            val backupApp = File(fakeApps, "database-copier.app.old")
            val otherAppMarker = File(fakeApps, "OtherApp.app/Contents/Info.plist").apply {
                parentFile.mkdirs()
                writeText("keep-me")
            }

            File(targetApp, "Contents/version.txt").apply {
                parentFile.mkdirs()
                writeText("old-version")
            }
            File(stagingApp, "Contents/version.txt").apply {
                parentFile.mkdirs()
                writeText("new-version")
            }
            File(backupApp, "Contents/stale.txt").apply {
                parentFile.mkdirs()
                writeText("stale-backup")
            }

            val token = UUID.randomUUID()
            val markerFile = File(tempDir, "update-startup-$token.marker")
            val fakeOpen = createFakeOpenScript(
                tempDir,
                """
                    target="${'$'}2"
                    token_arg="${'$'}4"
                    backup="${'$'}{target}.old"
                    [ "${'$'}(cat "${'$'}target/Contents/version.txt")" = "new-version" ] || exit 10
                    [ "${'$'}(cat "${'$'}backup/Contents/version.txt")" = "old-version" ] || exit 11
                    token="${'$'}{token_arg#--database-copier-update-token=}"
                    printf '%s' "${'$'}token" > "${markerFile.absolutePath}"
                    exit 0
                """.trimIndent(),
            )

            val command = AppUpdater.buildMacSwapAndRelaunchCommand(
                targetAppBundle = targetApp,
                stagingAppBundle = stagingApp,
                backupAppBundle = backupApp,
                token = token,
                markerFile = markerFile,
                timeoutMs = 2_000L,
                openBinary = fakeOpen.absolutePath,
            )
            val result = runRealCommand(command)

            assertEquals(0, result.exitCode, "Swap script failed: ${result.output}")
            assertEquals("new-version", File(targetApp, "Contents/version.txt").readText())
            assertFalse(backupApp.exists(), "Backup .old must be deleted after marker confirmation")
            assertFalse(stagingApp.exists(), "Staging bundle must be moved into target")
            assertFalse(markerFile.exists(), "Startup marker must be deleted after confirmation")
            assertEquals("keep-me", otherAppMarker.readText())
        } finally {
            AppUpdater.deleteTreeNoFollowLinks(tempDir.toPath())
        }
    }

    @Test
    fun `macOS swap script rolls back target when launch command fails`() {
        val tempDir = Files.createTempDirectory("mac-swap-rollback-").toFile()
        try {
            val fakeApps = File(tempDir, "Applications").apply { mkdirs() }
            val targetApp = File(fakeApps, "database-copier.app")
            val stagingApp = File(fakeApps, ".database-copier.app.staging-456")
            val backupApp = File(fakeApps, "database-copier.app.old")
            val otherAppMarker = File(fakeApps, "OtherApp.app/Contents/Info.plist").apply {
                parentFile.mkdirs()
                writeText("keep-me")
            }

            File(targetApp, "Contents/version.txt").apply {
                parentFile.mkdirs()
                writeText("old-version")
            }
            File(stagingApp, "Contents/version.txt").apply {
                parentFile.mkdirs()
                writeText("new-version")
            }

            val token = UUID.randomUUID()
            val markerFile = File(tempDir, "update-startup-$token.marker")
            val fakeOpen = createFakeOpenScript(
                tempDir,
                """
                    echo "open failed" >&2
                    exit 1
                """.trimIndent(),
            )

            val command = AppUpdater.buildMacSwapAndRelaunchCommand(
                targetAppBundle = targetApp,
                stagingAppBundle = stagingApp,
                backupAppBundle = backupApp,
                token = token,
                markerFile = markerFile,
                timeoutMs = 2_000L,
                openBinary = fakeOpen.absolutePath,
            )
            val result = runRealCommand(command)

            assertTrue(result.exitCode != 0 && result.exitCode != AppUpdater.MAC_STARTUP_UNCONFIRMED_EXIT_CODE)
            assertEquals("old-version", File(targetApp, "Contents/version.txt").readText())
            assertFalse(backupApp.exists(), "Backup must be moved back to target on launch failure")
            assertFalse(stagingApp.exists(), "Staging bundle must not remain after rollback")
            assertEquals("keep-me", otherAppMarker.readText())
        } finally {
            AppUpdater.deleteTreeNoFollowLinks(tempDir.toPath())
        }
    }

    @Test
    fun `macOS swap script exits 42 and retains backup when startup confirmation times out`() {
        val tempDir = Files.createTempDirectory("mac-swap-timeout-").toFile()
        try {
            val fakeApps = File(tempDir, "Applications").apply { mkdirs() }
            val targetApp = File(fakeApps, "database-copier.app")
            val stagingApp = File(fakeApps, ".database-copier.app.staging-789")
            val backupApp = File(fakeApps, "database-copier.app.old")
            val otherAppMarker = File(fakeApps, "OtherApp.app/Contents/Info.plist").apply {
                parentFile.mkdirs()
                writeText("keep-me")
            }

            File(targetApp, "Contents/version.txt").apply {
                parentFile.mkdirs()
                writeText("old-version")
            }
            File(stagingApp, "Contents/version.txt").apply {
                parentFile.mkdirs()
                writeText("new-version")
            }

            val token = UUID.randomUUID()
            val markerFile = File(tempDir, "update-startup-$token.marker")
            val fakeOpen = createFakeOpenScript(tempDir, "exit 0")

            val command = AppUpdater.buildMacSwapAndRelaunchCommand(
                targetAppBundle = targetApp,
                stagingAppBundle = stagingApp,
                backupAppBundle = backupApp,
                token = token,
                markerFile = markerFile,
                timeoutMs = 200L,
                openBinary = fakeOpen.absolutePath,
            )
            val result = runRealCommand(command)

            assertEquals(AppUpdater.MAC_STARTUP_UNCONFIRMED_EXIT_CODE, result.exitCode, result.output)
            assertEquals("new-version", File(targetApp, "Contents/version.txt").readText())
            assertEquals("old-version", File(backupApp, "Contents/version.txt").readText())
            assertEquals("keep-me", otherAppMarker.readText())
        } finally {
            AppUpdater.deleteTreeNoFollowLinks(tempDir.toPath())
        }
    }

    @Test
    fun `macOS DMG update throws MacStartupUnconfirmedException and skips shutdown when swap script exits 42`() {
        val tempDir = Files.createTempDirectory("mac-update-unconfirmed-test-").toFile()
        try {
            val dmgFile = File(tempDir, "update.dmg").apply { writeText("fake-dmg") }
            val targetApp = File(tempDir, "Applications/database-copier.app").apply { mkdirs() }
            var shutdownCalled = false

            val ex = assertThrows(AppUpdater.MacStartupUnconfirmedException::class.java) {
                AppUpdater.installMacDmgAndRestart(
                    dmgFile = dmgFile,
                    targetAppBundle = targetApp,
                    commandRunner = { command ->
                        when {
                            command.take(2) == listOf("hdiutil", "attach") -> {
                                File(command[command.indexOf("-mountpoint") + 1], "database-copier.app").mkdirs()
                                AppUpdater.CommandResult(0, "")
                            }
                            command.firstOrNull() == "/bin/sh" -> {
                                AppUpdater.CommandResult(
                                    AppUpdater.MAC_STARTUP_UNCONFIRMED_EXIT_CODE,
                                    "backup retained at ${targetApp.absolutePath}.old",
                                )
                            }
                            else -> AppUpdater.CommandResult(0, "")
                        }
                    },
                    onShutdown = { shutdownCalled = true },
                )
            }

            assertTrue(ex.message!!.contains("${targetApp.absolutePath}.old"))
            assertFalse(shutdownCalled)
            assertTrue(dmgFile.exists(), "DMG should not be deleted when startup is unconfirmed")
        } finally {
            AppUpdater.deleteTreeNoFollowLinks(tempDir.toPath())
        }
    }

    @Test
    fun `validateMacAppBundlePath rejects unsafe paths and symlinks`() {
        assertThrows(IOException::class.java) { AppUpdater.validateMacAppBundlePath(File("/")) }
        assertThrows(IOException::class.java) { AppUpdater.validateMacAppBundlePath(File("/Applications")) }
        assertThrows(IOException::class.java) { AppUpdater.validateMacAppBundlePath(File("/Applications/not-a-bundle")) }
        assertThrows(IOException::class.java) { AppUpdater.validateMacAppBundlePath(File("/Applications/.app")) }

        val tempDir = Files.createTempDirectory("mac-validate-symlink-").toFile()
        try {
            val realDir = File(tempDir, "real.app").apply { mkdirs() }
            val symlinkBundle = File(tempDir, "link.app")
            Files.createSymbolicLink(symlinkBundle.toPath(), realDir.toPath())

            assertThrows(IOException::class.java) {
                AppUpdater.validateMacAppBundlePath(symlinkBundle)
            }
            AppUpdater.validateMacAppBundlePath(realDir)
        } finally {
            AppUpdater.deleteTreeNoFollowLinks(tempDir.toPath())
        }
    }

    @Test
    fun `findAppBundleInDirectory ignores symlinked app bundles`() {
        val tempDir = Files.createTempDirectory("mac-find-bundle-").toFile()
        try {
            val externalBundle = File(tempDir, "external.app").apply { mkdirs() }
            val mountDir = File(tempDir, "mount").apply { mkdirs() }
            Files.createSymbolicLink(File(mountDir, "symlink.app").toPath(), externalBundle.toPath())

            assertNull(AppUpdater.findAppBundleInDirectory(mountDir))

            val realBundle = File(mountDir, "database-copier.app").apply { mkdirs() }
            assertEquals(realBundle, AppUpdater.findAppBundleInDirectory(mountDir))
        } finally {
            AppUpdater.deleteTreeNoFollowLinks(tempDir.toPath())
        }
    }

    @Test
    fun `deleteTreeNoFollowLinks removes symlink without deleting target directory contents`() {
        val tempDir = Files.createTempDirectory("delete-nofollow-test-").toFile()
        try {
            val externalDir = File(tempDir, "external").apply { mkdirs() }
            val externalFile = File(externalDir, "important.txt").apply { writeText("must-survive") }
            val treeDir = File(tempDir, "tree").apply { mkdirs() }
            val linkToExternal = File(treeDir, "Applications").toPath()
            Files.createSymbolicLink(linkToExternal, externalDir.toPath())
            File(treeDir, "regular.txt").writeText("delete-me")

            AppUpdater.deleteTreeNoFollowLinks(treeDir.toPath())

            assertFalse(Files.exists(treeDir.toPath(), LinkOption.NOFOLLOW_LINKS))
            assertTrue(externalFile.exists(), "External directory contents must never be deleted via symlink")
            assertEquals("must-survive", externalFile.readText())
        } finally {
            AppUpdater.deleteTreeNoFollowLinks(tempDir.toPath())
        }
    }

    @Test
    fun `Linux AppImage update replaces existing file, keeps backup until relaunch, and rolls back if relaunch fails`() {
        val tempDir = Files.createTempDirectory("linux-update-test-").toFile()
        try {
            val targetAppImage = File(tempDir, "database-copier.AppImage").apply { writeText("old-binary") }
            val downloadedAppImage = File(tempDir, "downloaded.AppImage").apply { writeText("new-binary") }
            val backupAppImage = File(tempDir, "database-copier.AppImage.old")

            // Сначала проверяем откат при сбое перезапуска
            var shutdownCalled = false
            assertThrows(IOException::class.java) {
                AppUpdater.installLinuxAppImageAndRestart(
                    downloadedFile = downloadedAppImage,
                    targetFile = targetAppImage,
                    relauncher = {
                        assertTrue(backupAppImage.exists(), "Backup .old must still exist during relaunch")
                        throw IOException("Failed to start new AppImage")
                    },
                    onShutdown = { shutdownCalled = true },
                )
            }
            assertFalse(shutdownCalled, "Old process must not shut down when relaunch fails")
            assertEquals("old-binary", targetAppImage.readText(), "Old binary must be restored on relaunch failure")
            assertFalse(backupAppImage.exists())

            // Теперь успешное обновление
            var relaunchedFile: File? = null
            AppUpdater.installLinuxAppImageAndRestart(
                downloadedFile = downloadedAppImage,
                targetFile = targetAppImage,
                relauncher = {
                    assertTrue(backupAppImage.exists(), "Backup .old must still exist until relaunch completes")
                    relaunchedFile = it
                },
                onShutdown = {
                    assertFalse(backupAppImage.exists(), "Backup .old must be removed BEFORE shutdown is triggered")
                    assertFalse(downloadedAppImage.exists(), "Downloaded file must be removed BEFORE shutdown is triggered")
                    shutdownCalled = true
                },
            )

            assertTrue(shutdownCalled)
            assertEquals("new-binary", targetAppImage.readText())
            assertTrue(targetAppImage.canExecute())
            assertFalse(backupAppImage.exists(), "Backup .old file should be removed after successful relaunch")
            assertFalse(downloadedAppImage.exists(), "Downloaded staging file should be removed")
            assertEquals(targetAppImage, relaunchedFile)
        } finally {
            AppUpdater.deleteTreeNoFollowLinks(tempDir.toPath())
        }
    }

    @Test
    fun `resolveLinuxAppImageFile accepts renamed AppImage with ELF AI header and rejects plain binaries`() {
        assertThrows(IOException::class.java) {
            AppUpdater.resolveLinuxAppImageFile(appImageEnv = null)
        }

        val tempDir = Files.createTempDirectory("linux-appimage-resolve-test-").toFile()
        try {
            // Обычный ELF-лаунчер (без сигнатуры 'AI' на смещении 8) должен отклоняться
            val plainElfBinary = File(tempDir, "database-copier").apply {
                writeBytes(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 2, 1, 1, 0, 0, 0, 0))
            }
            assertThrows(IOException::class.java) {
                AppUpdater.resolveLinuxAppImageFile(appImageEnv = plainElfBinary.absolutePath)
            }

            // Переименованный пользователем AppImage без расширения .AppImage, но с сигнатурой ELF + 'AI\x02'
            val renamedAppImage = File(tempDir, "my-db-copier").apply {
                writeBytes(
                    byteArrayOf(
                        0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(),
                        2, 1, 1, 0,
                        'A'.code.toByte(), 'I'.code.toByte(), 2,
                    )
                )
            }
            assertEquals(renamedAppImage, AppUpdater.resolveLinuxAppImageFile(appImageEnv = renamedAppImage.absolutePath))

            // Файл внутри смонтированного APPDIR должен отклоняться
            assertThrows(IOException::class.java) {
                AppUpdater.resolveLinuxAppImageFile(
                    appImageEnv = renamedAppImage.absolutePath,
                    appDirEnv = tempDir.absolutePath,
                )
            }
        } finally {
            AppUpdater.deleteTreeNoFollowLinks(tempDir.toPath())
        }
    }

    @Test
    fun `downloadStreamToFile rejects truncated stream and deletes incomplete file`() = runBlocking {
        val tempDir = Files.createTempDirectory("download-verify-test-").toFile()
        try {
            val destFile = File(tempDir, "package.dmg")
            val partialBytes = ByteArray(100) { 1 }

            assertThrows(IOException::class.java) {
                runBlocking {
                    AppUpdater.downloadStreamToFile(
                        input = ByteArrayInputStream(partialBytes),
                        destination = destFile,
                        expectedBytes = 250L,
                        onProgress = { _, _ -> },
                    )
                }
            }
            assertFalse(destFile.exists(), "Truncated download file must be deleted on size mismatch")

            AppUpdater.downloadStreamToFile(
                input = ByteArrayInputStream(partialBytes),
                destination = destFile,
                expectedBytes = 100L,
                onProgress = { _, _ -> },
            )
            assertTrue(destFile.exists())
            assertEquals(100L, destFile.length())
        } finally {
            AppUpdater.deleteTreeNoFollowLinks(tempDir.toPath())
        }
    }

    @Test
    fun `startup confirmation accepts only the token passed to the new instance`() {
        val originalMarkerDir = AppUpdater.startupMarkerDir
        val tempDir = Files.createTempDirectory("startup-marker-test-").toFile()
        try {
            AppUpdater.startupMarkerDir = tempDir
            val expectedToken = UUID.randomUUID()
            val unrelatedToken = UUID.randomUUID()
            val marker = AppUpdater.startupMarkerFile(expectedToken)

            val swapCmd = AppUpdater.buildMacSwapAndRelaunchCommand(
                targetAppBundle = File("/Applications/database-copier.app"),
                stagingAppBundle = File("/Applications/.database-copier.app.staging-1"),
                backupAppBundle = File("/Applications/database-copier.app.old"),
                token = expectedToken,
                markerFile = marker,
            )
            assertEquals("/bin/sh", swapCmd[0])
            assertEquals(expectedToken.toString(), swapCmd[7])
            assertEquals(marker.absolutePath, swapCmd[8])

            AppUpdater.notifyStartupSucceeded(emptyList())
            AppUpdater.notifyStartupSucceeded(listOf("--database-copier-update-token=$unrelatedToken"))
            assertFalse(marker.exists())

            marker.writeText(unrelatedToken.toString())
            assertThrows(IOException::class.java) {
                AppUpdater.awaitStartupMarker(expectedToken, timeoutMs = 120L, spawnedProcess = null)
            }

            AppUpdater.notifyStartupSucceeded(listOf("--database-copier-update-token=$expectedToken"))
            assertTrue(marker.isFile)
            assertEquals(expectedToken.toString(), marker.readText())
            AppUpdater.awaitStartupMarker(expectedToken, timeoutMs = 500L, spawnedProcess = null)
            assertFalse(marker.exists(), "Marker file should be cleaned up after confirmation")
            assertTrue(AppUpdater.startupMarkerFile(unrelatedToken).exists())
        } finally {
            AppUpdater.startupMarkerDir = originalMarkerDir
            AppUpdater.deleteTreeNoFollowLinks(tempDir.toPath())
        }
    }
}

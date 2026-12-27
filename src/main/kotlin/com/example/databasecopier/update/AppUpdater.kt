package com.example.databasecopier.update

import com.example.databasecopier.AppInfo
import com.example.databasecopier.getAppDataDir
import com.example.databasecopier.i18n.Messages
import com.example.databasecopier.session.CopySessionRepository
import javafx.application.Platform
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

enum class UpdatePlatform {
    MACOS,
    LINUX,
    WINDOWS,
    OTHER,
    ;

    companion object {
        fun current(osName: String = System.getProperty("os.name").lowercase()): UpdatePlatform = when {
            osName.contains("mac") -> MACOS
            osName.contains("linux") -> LINUX
            osName.contains("windows") -> WINDOWS
            else -> OTHER
        }
    }
}

data class ReleaseAsset(
    val name: String,
    val downloadUrl: String,
    val size: Long,
)

data class ReleaseInfo(
    val version: String,
    val tagName: String,
    val releaseNotes: String,
    val htmlUrl: String,
    val asset: ReleaseAsset?,
)

object AppUpdater {

    private val logger = LoggerFactory.getLogger(AppUpdater::class.java)
    private val json = Json { ignoreUnknownKeys = true }

    const val GITHUB_REPO = "AlexVedun/DatabaseCopier_kotlin"
    const val LATEST_RELEASE_API_URL = "https://api.github.com/repos/$GITHUB_REPO/releases/latest"
    const val DEFAULT_MAC_BUNDLE_NAME = "database-copier.app"
    private const val STARTUP_CONFIRM_TIMEOUT_MS = 30_000L
    private const val UPDATE_TOKEN_ARG = "--database-copier-update-token="
    internal const val MAC_STARTUP_UNCONFIRMED_EXIT_CODE = 42
    internal const val MAC_ROLLBACK_FAILED_EXIT_CODE = 43

    // Выполняется внешним процессом /bin/sh ПОСЛЕ подготовки staging-бандла и размонтирования DMG,
    // чтобы переименование запущенного .app не ломало <java.home>/lib/jspawnhelper текущей JVM.
    private val MAC_SWAP_AND_RELAUNCH_SCRIPT = """
        set -u
        target="${'$'}1"
        staging="${'$'}2"
        backup="${'$'}3"
        token="${'$'}4"
        marker="${'$'}5"
        timeout_ticks="${'$'}6"
        open_bin="${'$'}7"

        validate_path() {
            p="${'$'}1"
            label="${'$'}2"
            case "${'$'}p" in
                ""|"/"|"/Applications"|"/Applications/")
                    echo "Небезопасный путь ${'$'}label: '${'$'}p'" >&2
                    exit 1
                    ;;
            esac
        }

        validate_path "${'$'}target" "target"
        validate_path "${'$'}staging" "staging"
        validate_path "${'$'}backup" "backup"

        if [ "${'$'}target" = "${'$'}staging" ] || [ "${'$'}target" = "${'$'}backup" ] || [ "${'$'}staging" = "${'$'}backup" ]; then
            echo "Пути target, staging и backup должны различаться" >&2
            exit 1
        fi

        if [ ! -d "${'$'}staging" ] || [ -L "${'$'}staging" ]; then
            echo "Подготовленный бандл не найден или является символической ссылкой: ${'$'}staging" >&2
            exit 1
        fi

        if [ -L "${'$'}target" ]; then
            echo "Целевой бандл является символической ссылкой: ${'$'}target" >&2
            exit 1
        fi

        backup_created=0
        target_replaced=0

        rollback() {
            cause_msg="${'$'}1"
            if [ "${'$'}backup_created" -eq 1 ]; then
                if [ -e "${'$'}target" ] || [ -L "${'$'}target" ]; then
                    if ! rm -rf -- "${'$'}target"; then
                        echo "${'$'}cause_msg; кроме того, не удалось удалить ${'$'}target при откате. Резервная копия сохранена в ${'$'}backup" >&2
                        exit $MAC_ROLLBACK_FAILED_EXIT_CODE
                    fi
                fi
                if ! mv -- "${'$'}backup" "${'$'}target"; then
                    echo "${'$'}cause_msg; кроме того, не удалось восстановить резервную копию из ${'$'}backup в ${'$'}target" >&2
                    exit $MAC_ROLLBACK_FAILED_EXIT_CODE
                fi
                if [ -e "${'$'}staging" ] || [ -L "${'$'}staging" ]; then
                    rm -rf -- "${'$'}staging" 2>/dev/null || true
                fi
                echo "${'$'}cause_msg (предыдущая версия восстановлена)" >&2
                exit 1
            else
                if [ "${'$'}target_replaced" -eq 1 ] && { [ -e "${'$'}target" ] || [ -L "${'$'}target" ]; }; then
                    rm -rf -- "${'$'}target" 2>/dev/null || true
                fi
                if [ -e "${'$'}staging" ] || [ -L "${'$'}staging" ]; then
                    rm -rf -- "${'$'}staging" 2>/dev/null || true
                fi
                echo "${'$'}cause_msg" >&2
                exit 1
            fi
        }

        if [ -e "${'$'}backup" ] || [ -L "${'$'}backup" ]; then
            if ! rm -rf -- "${'$'}backup"; then
                rm -rf -- "${'$'}staging" 2>/dev/null || true
                echo "Не удалось удалить старую резервную копию ${'$'}backup" >&2
                exit 1
            fi
        fi

        if [ -e "${'$'}target" ]; then
            if ! mv -- "${'$'}target" "${'$'}backup"; then
                rm -rf -- "${'$'}staging" 2>/dev/null || true
                echo "Не удалось переименовать ${'$'}target в ${'$'}backup" >&2
                exit 1
            fi
            backup_created=1
        fi

        if ! mv -- "${'$'}staging" "${'$'}target"; then
            rollback "Не удалось переместить обновлённый бандл в ${'$'}target"
        fi
        target_replaced=1

        rm -f -- "${'$'}marker" 2>/dev/null || true

        if ! launch_output=${'$'}("${'$'}open_bin" -n "${'$'}target" --args "$UPDATE_TOKEN_ARG${'$'}token" 2>&1); then
            rollback "Не удалось запустить обновлённое приложение ${'$'}target: ${'$'}launch_output"
        fi

        confirm_marker() {
            if [ -f "${'$'}marker" ]; then
                recorded=${'$'}(cat -- "${'$'}marker" 2>/dev/null | tr -d '\r\n[:space:]')
                if [ "${'$'}recorded" = "${'$'}token" ]; then
                    rm -f -- "${'$'}marker" 2>/dev/null || true
                    if [ "${'$'}backup_created" -eq 1 ]; then
                        rm -rf -- "${'$'}backup" 2>/dev/null || true
                    fi
                    exit 0
                fi
            fi
        }

        confirm_marker
        tick=0
        while [ "${'$'}tick" -lt "${'$'}timeout_ticks" ]; do
            LC_ALL=C sleep 0.2 2>/dev/null || sleep 1
            tick=${'$'}((tick + 1))
            confirm_marker
        done

        echo "Не удалось подтвердить запуск обновлённого приложения ${'$'}target. Новый экземпляр может ещё работать; резервная копия сохранена в ${'$'}backup." >&2
        exit $MAC_STARTUP_UNCONFIRMED_EXIT_CODE
    """.trimIndent()

    internal var startupMarkerDir: File = getAppDataDir()

    internal fun startupMarkerFile(token: UUID): File =
        startupMarkerDir.resolve("update-startup-$token.marker")

    /**
     * Вызывается из `DatabaseCopierApp.start()` после успешной инициализации БД и показа главного окна.
     * Записывает маркер успешного старта, по которому процесс-обновщик убеждается, что новая версия
     * действительно запустилась и прошла инициализацию.
     */
    fun notifyStartupSucceeded(arguments: List<String>) {
        val token = arguments.firstNotNullOfOrNull { argument ->
            argument.takeIf { it.startsWith(UPDATE_TOKEN_ARG) }
                ?.removePrefix(UPDATE_TOKEN_ARG)
                ?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        } ?: return
        runCatching {
            startupMarkerDir.mkdirs()
            startupMarkerFile(token).writeText(token.toString())
        }.onFailure { logger.warn("Could not confirm startup for update {}", token, it) }
    }

    fun ensureNoRunningCopies(hasRunningSessions: () -> Boolean = CopySessionRepository::hasRunningSessions) {
        if (hasRunningSessions()) {
            throw IOException(Messages.get("update.copyInProgress"))
        }
    }

    /**
     * Проверяет последний релиз на GitHub. Возвращает [ReleaseInfo], если на GitHub опубликована
     * более новая версия, чем [currentVersion], иначе `null`.
     */
    fun checkForUpdate(
        currentVersion: String = AppInfo.version,
        platform: UpdatePlatform = UpdatePlatform.current(),
        apiUrl: String = LATEST_RELEASE_API_URL,
    ): ReleaseInfo? {
        val responseBody = fetchText(apiUrl)
        val release = parseReleaseJson(responseBody, platform)
        return if (compareVersions(release.version, currentVersion) > 0) release else null
    }

    internal fun parseReleaseJson(
        rawJson: String,
        platform: UpdatePlatform = UpdatePlatform.current(),
    ): ReleaseInfo {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val tagName = root["tag_name"]?.jsonPrimitive?.content
            ?: throw IOException("Поле tag_name отсутствует в ответе GitHub Releases API")
        val version = tagName.removePrefix("v").removePrefix("V")
        val htmlUrl = root["html_url"]?.jsonPrimitive?.content
            ?: "https://github.com/$GITHUB_REPO/releases/tag/$tagName"
        val body = root["body"]?.jsonPrimitive?.content ?: ""

        val assets = root["assets"]?.jsonArray?.mapNotNull { element ->
            val obj = element.jsonObject
            val name = obj["name"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val url = obj["browser_download_url"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val size = obj["size"]?.jsonPrimitive?.longOrNull ?: -1L
            ReleaseAsset(name = name, downloadUrl = url, size = size)
        }.orEmpty()

        return ReleaseInfo(
            version = version,
            tagName = tagName,
            releaseNotes = body,
            htmlUrl = htmlUrl,
            asset = selectAssetForPlatform(assets, platform),
        )
    }

    internal fun selectAssetForPlatform(
        assets: List<ReleaseAsset>,
        platform: UpdatePlatform,
    ): ReleaseAsset? = when (platform) {
        UpdatePlatform.MACOS -> assets.firstOrNull { it.name.endsWith(".dmg", ignoreCase = true) }
        UpdatePlatform.LINUX -> assets.firstOrNull { it.name.endsWith(".AppImage", ignoreCase = true) }
        UpdatePlatform.WINDOWS -> assets.firstOrNull { it.name.endsWith(".exe", ignoreCase = true) }
        UpdatePlatform.OTHER -> null
    }

    /**
     * Сравнивает две семантические версии вида `1.2.7` / `v1.2.8`.
     * Возвращает положительное число, если [v1] новее [v2], отрицательное — если старее, 0 — если равны.
     */
    internal fun compareVersions(v1: String, v2: String): Int {
        val parts1 = parseVersionParts(v1)
        val parts2 = parseVersionParts(v2)
        val maxLen = maxOf(parts1.size, parts2.size)
        for (i in 0 until maxLen) {
            val p1 = parts1.getOrElse(i) { 0 }
            val p2 = parts2.getOrElse(i) { 0 }
            if (p1 != p2) return p1.compareTo(p2)
        }
        return 0
    }

    private fun parseVersionParts(version: String): List<Int> =
        version.trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore('-')
            .split('.')
            .map { it.toIntOrNull() ?: 0 }

    suspend fun downloadAsset(
        asset: ReleaseAsset,
        destination: File,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ) {
        val conn = openConnectionFollowingRedirects(asset.downloadUrl)
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IOException("HTTP $code при скачивании ${asset.downloadUrl}")
            }
            val contentLength = conn.contentLengthLong
            if (contentLength > 0 && asset.size > 0 && contentLength != asset.size) {
                throw IOException(
                    "Несовпадение размера пакета ${asset.name}: HTTP Content-Length=$contentLength, в релизе=${asset.size}"
                )
            }
            val expectedBytes = contentLength.takeIf { it > 0 } ?: asset.size

            conn.inputStream.buffered().use { input ->
                downloadStreamToFile(input, destination, expectedBytes, onProgress)
            }
        } finally {
            conn.disconnect()
        }
    }

    internal suspend fun downloadStreamToFile(
        input: InputStream,
        destination: File,
        expectedBytes: Long,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ) {
        destination.parentFile?.mkdirs()
        try {
            destination.outputStream().buffered().use { output ->
                val buffer = ByteArray(64 * 1024)
                var downloaded = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    downloaded += read
                    onProgress(downloaded, expectedBytes)
                }
                output.flush()
                if (expectedBytes > 0 && downloaded != expectedBytes) {
                    throw IOException(
                        "Скачивание прервано преждевременно: получено $downloaded из $expectedBytes байт"
                    )
                }
            }
        } catch (e: Throwable) {
            runCatching { destination.delete() }
            throw e
        }
    }

    /**
     * Устанавливает скачанный пакет обновления и перезапускает приложение:
     * - **macOS (Вариант 1а — автозамена `.app`)**: тихо монтирует `.dmg` через
     *   `hdiutil attach -nobrowse -readonly -mountpoint ...`, копирует `.app`-бандл поверх
     *   текущего `.app` (например, `/Applications/database-copier.app`), размонтирует образ и
     *   перезапускает приложение через `open -n ...`.
     * - **Linux (`.AppImage`)**: заменяет текущий файл `.AppImage` (путь из `$APPIMAGE`),
     *   выставляет права `0755` и запускает новый `.AppImage`.
     * - **Windows (`.exe`)**: запускает скачанный установщик `.exe` и завершает текущий процесс.
     */
    fun installAndRestart(
        downloadedFile: File,
        platform: UpdatePlatform = UpdatePlatform.current(),
    ) {
        ensureNoRunningCopies()
        when (platform) {
            UpdatePlatform.MACOS -> installMacDmgAndRestart(downloadedFile)
            UpdatePlatform.LINUX -> installLinuxAppImageAndRestart(downloadedFile)
            UpdatePlatform.WINDOWS -> installWindowsExeAndRestart(downloadedFile)
            UpdatePlatform.OTHER -> throw UnsupportedOperationException("Автообновление не поддерживается для текущей ОС")
        }
    }

    internal fun installMacDmgAndRestart(
        dmgFile: File,
        targetAppBundle: File = resolveMacAppBundlePath(),
        commandRunner: (List<String>) -> CommandResult = ::runCommand,
        onShutdown: () -> Unit = ::shutdownApplication,
        startupTimeoutMs: Long = STARTUP_CONFIRM_TIMEOUT_MS,
        openBinary: String = "open",
    ) {
        validateMacAppBundlePath(targetAppBundle)
        val normalizedTarget = targetAppBundle.toPath().toAbsolutePath().normalize().toFile()
        val parentDir = normalizedTarget.parentFile
        val stagingAppBundle = File(parentDir, ".${normalizedTarget.name}.staging-${UUID.randomUUID()}")
        val backupAppBundle = File(parentDir, "${normalizedTarget.name}.old")

        // Фаза 1: монтируем DMG, копируем новый .app во временный staging-каталог рядом с целевым
        // и полностью размонтируем DMG. Сам targetAppBundle на этом этапе НЕ трогается, чтобы
        // <java.home>/lib/jspawnhelper текущей JVM оставался на месте и все дочерние команды работали.
        val mountPoint = Files.createTempDirectory("database-copier-dmg-").toFile()
        var mounted = false
        var detached = false
        var stagingStarted = false

        try {
            val attachCmd = buildMacAttachCommand(dmgFile, mountPoint)
            val attachResult = commandRunner(attachCmd)
            if (attachResult.exitCode != 0) {
                throw IOException("Не удалось смонтировать DMG (код ${attachResult.exitCode}): ${attachResult.output}")
            }
            mounted = true

            val mountedApp = findAppBundleInDirectory(mountPoint)
                ?: throw IOException("Внутри смонтированного образа ${dmgFile.name} не найден .app-бандл")

            if (!parentDir.exists() && !parentDir.mkdirs()) {
                throw IOException("Не удалось создать директорию ${parentDir.absolutePath}")
            }

            stagingStarted = true
            val copyResult = commandRunner(
                listOf("ditto", mountedApp.absolutePath, stagingAppBundle.absolutePath)
            )
            if (copyResult.exitCode != 0) {
                throw IOException(
                    "Не удалось скопировать ${mountedApp.name} в ${stagingAppBundle.absolutePath}: ${copyResult.output}"
                )
            }

            // Снимаем карантинный атрибут со свежескопированного бандла, чтобы macOS не блокировала
            // повторный запуск без цифровой подписи Apple Developer ID.
            runCatching {
                val xattrResult = commandRunner(listOf("xattr", "-cr", stagingAppBundle.absolutePath))
                if (xattrResult.exitCode != 0) {
                    logger.warn("xattr -cr returned exit code {} for {}: {}", xattrResult.exitCode, stagingAppBundle, xattrResult.output)
                }
            }.onFailure {
                logger.warn("Could not clear quarantine attributes on {}", stagingAppBundle, it)
            }
        } catch (e: Throwable) {
            if (stagingStarted) {
                cleanupStagingDirectory(stagingAppBundle, commandRunner)
            }
            throw e
        } finally {
            if (mounted) {
                detached = runCatching {
                    val detachResult = commandRunner(buildMacDetachCommand(mountPoint, force = false))
                    if (detachResult.exitCode == 0) {
                        true
                    } else {
                        commandRunner(buildMacDetachCommand(mountPoint, force = true)).exitCode == 0
                    }
                }.getOrDefault(false)
                if (!detached) {
                    logger.warn("Could not detach DMG mount point {}; leaving directory in place to avoid touching mounted contents", mountPoint)
                }
            }
            // НИКОГДА не вызываем deleteRecursively() для mountPoint: jpackage DMG содержит
            // симлинк Applications -> /Applications, и при неудачном detach рекурсивное удаление
            // переходит по нему и удаляет пользовательские приложения из /Applications.
            if (!mounted || detached) {
                runCatching { Files.deleteIfExists(mountPoint.toPath()) }
            }
        }

        // Фаза 2: единственным внешним вызовом /bin/sh выполняем переименование .app -> .app.old,
        // перемещение staging -> .app, запуск новой версии, ожидание маркера и очистку/откат.
        // После переименования .app текущая JVM больше не запускает новые дочерние процессы.
        val token = UUID.randomUUID()
        val markerFile = startupMarkerFile(token)
        val swapCommand = buildMacSwapAndRelaunchCommand(
            targetAppBundle = normalizedTarget,
            stagingAppBundle = stagingAppBundle,
            backupAppBundle = backupAppBundle,
            token = token,
            markerFile = markerFile,
            timeoutMs = startupTimeoutMs,
            openBinary = openBinary,
        )

        val swapResult = try {
            commandRunner(swapCommand)
        } catch (e: Throwable) {
            if (Files.exists(stagingAppBundle.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                !Files.exists(backupAppBundle.toPath(), LinkOption.NOFOLLOW_LINKS)
            ) {
                cleanupStagingDirectory(stagingAppBundle, commandRunner)
                throw e
            }
            throw MacStartupUnconfirmedException(
                "Не удалось определить результат переключения и запуска обновлённого приложения. " +
                    "Проверьте ${normalizedTarget.absolutePath} и резервную копию ${backupAppBundle.absolutePath}. ${e.message}",
                e,
            )
        }

        when (swapResult.exitCode) {
            0 -> {
                runCatching { Files.deleteIfExists(dmgFile.toPath()) }
                onShutdown()
            }
            MAC_STARTUP_UNCONFIRMED_EXIT_CODE -> {
                val message = swapResult.output.ifBlank {
                    "Не удалось подтвердить запуск обновлённого приложения. Новый экземпляр может ещё работать; " +
                        "резервная копия сохранена в ${backupAppBundle.absolutePath}."
                }
                val ex = MacStartupUnconfirmedException(message, IOException(message))
                logger.warn("macOS update startup is unconfirmed; backup retained at {}", backupAppBundle, ex)
                throw ex
            }
            else -> {
                throw IOException(
                    swapResult.output.ifBlank {
                        "Не удалось заменить и перезапустить ${normalizedTarget.absolutePath} (код ${swapResult.exitCode})"
                    }
                )
            }
        }
    }

    internal fun validateMacAppBundlePath(targetAppBundle: File) {
        val normalized = targetAppBundle.toPath().toAbsolutePath().normalize()
        val normalizedString = normalized.toString()
        val fileName = normalized.fileName?.toString()
        if (fileName.isNullOrBlank() ||
            !fileName.endsWith(".app", ignoreCase = true) ||
            fileName.length <= ".app".length ||
            normalized.parent == null ||
            normalizedString == "/" ||
            normalizedString == "/Applications"
        ) {
            throw IOException("Небезопасный или некорректный путь к .app-бандлу: ${targetAppBundle.absolutePath}")
        }
        if (Files.isSymbolicLink(normalized)) {
            throw IOException("Целевой .app-бандл не должен быть символической ссылкой: ${normalized}")
        }
    }

    internal fun deleteTreeNoFollowLinks(root: Path) {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return
        Files.walkFileTree(
            root,
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.deleteIfExists(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    if (exc != null) throw exc
                    Files.deleteIfExists(dir)
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }

    private fun cleanupStagingDirectory(
        stagingAppBundle: File,
        commandRunner: (List<String>) -> CommandResult,
    ) {
        val path = stagingAppBundle.toPath()
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        val fileName = path.fileName?.toString().orEmpty()
        if (!fileName.contains(".staging-")) {
            logger.warn("Refusing to clean up unexpected staging path {}", path)
            return
        }
        runCatching { commandRunner(listOf("rm", "-rf", "--", path.toString())) }
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            runCatching { deleteTreeNoFollowLinks(path) }
                .onFailure { logger.warn("Could not remove staging directory {}", path, it) }
        }
    }

    internal fun buildMacSwapAndRelaunchCommand(
        targetAppBundle: File,
        stagingAppBundle: File,
        backupAppBundle: File,
        token: UUID,
        markerFile: File,
        timeoutMs: Long = STARTUP_CONFIRM_TIMEOUT_MS,
        openBinary: String = "open",
    ): List<String> {
        val timeoutTicks = ((timeoutMs + 199L) / 200L).coerceAtLeast(1L)
        return listOf(
            "/bin/sh",
            "-c",
            MAC_SWAP_AND_RELAUNCH_SCRIPT,
            "database-copier-updater",
            targetAppBundle.absolutePath,
            stagingAppBundle.absolutePath,
            backupAppBundle.absolutePath,
            token.toString(),
            markerFile.absolutePath,
            timeoutTicks.toString(),
            openBinary,
        )
    }

    internal fun buildMacAttachCommand(dmgFile: File, mountPoint: File): List<String> = listOf(
        "hdiutil",
        "attach",
        "-nobrowse",
        "-readonly",
        "-mountpoint",
        mountPoint.absolutePath,
        dmgFile.absolutePath,
    )

    internal fun buildMacDetachCommand(mountPoint: File, force: Boolean = false): List<String> =
        if (force) {
            listOf("hdiutil", "detach", mountPoint.absolutePath, "-force", "-quiet")
        } else {
            listOf("hdiutil", "detach", mountPoint.absolutePath, "-quiet")
        }

    internal fun findAppBundleInDirectory(mountPoint: File): File? =
        mountPoint.listFiles()?.firstOrNull {
            !Files.isSymbolicLink(it.toPath()) &&
                it.isDirectory &&
                it.name.endsWith(".app", ignoreCase = true) &&
                it.name.length > ".app".length
        }

    /**
     * Определяет путь к текущему `.app`-бандлу на macOS (например, `/Applications/database-copier.app`),
     * поднимаясь вверх по дереву директорий от исполняемого файла jpackage или расположения jar-файла.
     * Если приложение запущено вне `.app`-бандла, возвращает `/Applications/database-copier.app`.
     */
    internal fun resolveMacAppBundlePath(
        jpackageAppPath: String? = System.getProperty("jpackage.app-path"),
        processCommandPath: String? = ProcessHandle.current().info().command().orElse(null),
        codeSourcePath: String? = runCatching {
            File(AppUpdater::class.java.protectionDomain.codeSource.location.toURI()).absolutePath
        }.getOrNull(),
        defaultApplicationsDir: File = File("/Applications"),
    ): File {
        for (candidate in listOfNotNull(jpackageAppPath, processCommandPath, codeSourcePath)) {
            findEnclosingAppBundle(File(candidate))?.let { return it }
        }
        return File(defaultApplicationsDir, DEFAULT_MAC_BUNDLE_NAME)
    }

    internal fun findEnclosingAppBundle(path: File): File? {
        var current: File? = path.absoluteFile
        while (current != null) {
            if (current.name.endsWith(".app", ignoreCase = true)) {
                return current
            }
            current = current.parentFile
        }
        return null
    }

    internal class MacStartupUnconfirmedException(message: String, cause: Throwable) : IOException(message, cause)

    internal fun installLinuxAppImageAndRestart(
        downloadedFile: File,
        targetFile: File = resolveLinuxAppImageFile(),
        relauncher: (File) -> Unit = ::relaunchLinuxAppImageAndAwaitReady,
        onShutdown: () -> Unit = ::shutdownApplication,
    ) {
        val stagingFile = File(targetFile.parentFile, "${targetFile.name}.new")
        val backupFile = File(targetFile.parentFile, "${targetFile.name}.old")

        Files.copy(downloadedFile.toPath(), stagingFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        check(stagingFile.setReadable(true, false) && stagingFile.setExecutable(true, false)) {
            "Не удалось выставить права выполнения для ${stagingFile.absolutePath}"
        }

        val hadExistingTarget = targetFile.exists()
        if (hadExistingTarget) {
            Files.move(
                targetFile.toPath(),
                backupFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }

        try {
            Files.move(
                stagingFile.toPath(),
                targetFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
            relauncher(targetFile)
        } catch (e: Throwable) {
            if (hadExistingTarget && backupFile.exists()) {
                try {
                    Files.move(
                        backupFile.toPath(),
                        targetFile.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                } catch (rollbackError: Throwable) {
                    e.addSuppressed(rollbackError)
                    throw IOException(
                        "${e.message ?: e.javaClass.simpleName}; кроме того, не удалось автоматически восстановить " +
                            "резервную копию из ${backupFile.absolutePath}: ${rollbackError.message}",
                        e,
                    )
                }
            }
            throw e
        }

        // Резервная копия .old и временный файл удаляются синхронно до завершения старого процесса,
        // только после того, как новая версия подтвердила успешную инициализацию.
        if (hadExistingTarget) {
            runCatching { Files.deleteIfExists(backupFile.toPath()) }
        }
        runCatching { downloadedFile.delete() }
        onShutdown()
    }

    internal fun resolveLinuxAppImageFile(
        appImageEnv: String? = System.getenv("APPIMAGE"),
        appDirEnv: String? = System.getenv("APPDIR"),
    ): File {
        val currentAppImagePath = appImageEnv?.takeIf { it.isNotBlank() }
            ?: throw IOException(
                "Переменная окружения APPIMAGE не задана — автозамена на Linux поддерживается только при запуске из .AppImage"
            )
        val file = File(currentAppImagePath)
        if (!file.isFile) {
            throw IOException(
                "Некорректный путь APPIMAGE (${file.absolutePath}): файл не существует"
            )
        }
        if (!appDirEnv.isNullOrBlank()) {
            val appDirCanonical = runCatching { File(appDirEnv).canonicalPath }.getOrNull()
            val fileCanonical = runCatching { file.canonicalPath }.getOrNull()
            if (appDirCanonical != null && fileCanonical != null &&
                (fileCanonical == appDirCanonical || fileCanonical.startsWith("$appDirCanonical${File.separator}"))
            ) {
                throw IOException(
                    "Некорректный путь APPIMAGE (${file.absolutePath}): указывает внутрь смонтированного APPDIR ($appDirCanonical)"
                )
            }
        }
        if (!isLikelyAppImageFile(file)) {
            throw IOException(
                "Некорректный путь APPIMAGE (${file.absolutePath}): файл не является образом AppImage"
            )
        }
        return file
    }

    /**
     * Проверяет, что файл является образом AppImage — либо по стандартной сигнатуре AppImage
     * в ELF-заголовке (`\x7FELF` на смещении 0 и `'A', 'I'` на смещении 8, что работает даже если
     * пользователь переименовал файл без расширения `.AppImage`), либо по расширению `.AppImage`.
     */
    internal fun isLikelyAppImageFile(file: File): Boolean {
        if (file.name.endsWith(".AppImage", ignoreCase = true)) return true
        return runCatching {
            file.inputStream().use { input ->
                val header = ByteArray(11)
                val read = input.read(header)
                read >= 10 &&
                    header[0] == 0x7F.toByte() &&
                    header[1] == 'E'.code.toByte() &&
                    header[2] == 'L'.code.toByte() &&
                    header[3] == 'F'.code.toByte() &&
                    header[8] == 'A'.code.toByte() &&
                    header[9] == 'I'.code.toByte()
            }
        }.getOrDefault(false)
    }

    internal fun relaunchLinuxAppImageAndAwaitReady(
        targetFile: File,
        timeoutMs: Long = STARTUP_CONFIRM_TIMEOUT_MS,
    ) {
        val token = UUID.randomUUID()
        val process = ProcessBuilder(targetFile.absolutePath, "$UPDATE_TOKEN_ARG$token").start()
        awaitStartupMarker(token = token, timeoutMs = timeoutMs, spawnedProcess = process)
    }

    internal fun awaitStartupMarker(
        token: UUID,
        timeoutMs: Long,
        spawnedProcess: Process?,
    ) {
        val markerFile = startupMarkerFile(token)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (markerFile.isFile) {
                val recordedToken = runCatching { markerFile.readText().trim() }.getOrNull()
                if (recordedToken == token.toString()) {
                    runCatching { Files.deleteIfExists(markerFile.toPath()) }
                    return
                }
            }
            if (spawnedProcess != null && !spawnedProcess.isAlive) {
                throw IOException(
                    "Обновлённое приложение завершилось до окончания инициализации (код ${spawnedProcess.exitValue()})"
                )
            }
            Thread.sleep(50)
        }
        spawnedProcess?.destroyForcibly()
        throw IOException(
            "Обновлённое приложение не подтвердило успешную инициализацию в течение ${timeoutMs / 1000} с"
        )
    }

    private fun installWindowsExeAndRestart(downloadedFile: File) {
        ProcessBuilder(downloadedFile.absolutePath).start()
        shutdownApplication()
    }

    private fun shutdownApplication() {
        Platform.runLater {
            Platform.exit()
            exitProcess(0)
        }
    }

    data class CommandResult(val exitCode: Int, val output: String)

    private fun runCommand(command: List<String>): CommandResult {
        logger.info("Executing update command: {}", command.joinToString(" "))
        val process = ProcessBuilder(command)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText().trim() }
        val exitCode = process.waitFor()
        return CommandResult(exitCode = exitCode, output = output)
    }

    private fun fetchText(url: String): String {
        val conn = openConnectionFollowingRedirects(url)
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IOException("HTTP $code при обращении к $url")
            }
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun openConnectionFollowingRedirects(url: String, maxRedirects: Int = 5): HttpURLConnection {
        var currentUrl = url
        repeat(maxRedirects) {
            val conn = (URI.create(currentUrl).toURL().openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "DatabaseCopier/${AppInfo.version}")
            }
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (!location.isNullOrBlank()) {
                    currentUrl = URI.create(currentUrl).resolve(location).toString()
                    return@repeat
                }
            }
            return conn
        }
        throw IOException("Слишком много перенаправлений при обращении к $url")
    }
}

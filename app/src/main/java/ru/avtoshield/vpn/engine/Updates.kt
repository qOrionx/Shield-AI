package ru.avtoshield.vpn.engine

import ru.avtoshield.vpn.vpn.AvtoShieldVpnService
import android.app.DownloadManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import ru.avtoshield.vpn.BuildConfig
import ru.avtoshield.vpn.MainActivity
import ru.avtoshield.vpn.R
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/** What GitHub says about the latest release. */
data class Release(val version: String, val changes: List<String>, val url: String, val size: Long, val sha256: String) {
    companion object {
        const val FILE = "Shield-AI.apk"

        /** Null when there is no release with an application in it. */
        fun parse(json: String): Release? = runCatching {
            val root = Json.parseToJsonElement(json).jsonObject
            fun text(name: String) = root[name]?.jsonPrimitive?.content.orEmpty()
            val file = root.getValue("assets").jsonArray.map { it.jsonObject }
                .first { it["name"]?.jsonPrimitive?.content == FILE }
            val url = file.getValue("browser_download_url").jsonPrimitive.content
            require(url.startsWith("https://github.com/"))
            val digest = file["digest"]?.jsonPrimitive?.content.orEmpty()
            Release(
                version = text("tag_name").removePrefix("v").ifBlank { error("no version") },
                changes = changes(text("body")),
                url = url,
                size = file["size"]?.jsonPrimitive?.longOrNull ?: 0L,
                sha256 = digest.takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:").orEmpty().lowercase()
            )
        }.getOrNull()

        /** Notes are written for the site: of them only the points of the list fit a small window. */
        internal fun changes(markdown: String): List<String> = markdown.lines().map { it.trim() }
            .filter { it.startsWith("- ") || it.startsWith("* ") }
            .map { it.drop(2).replace(Regex("""\[([^]]*)]\([^)]*\)"""), "$1").replace("**", "").replace("`", "").trim() }
            .filter { it.isNotEmpty() }

        /** Two days from the moment of reading. A clock set back does not keep the news for ever. */
        internal fun isRecent(readAt: Long, now: Long) = now - readAt in 0 until 2 * 24 * 3600_000L

        /** 0.10.0 is newer than 0.9.1, and 0.3.0 is newer than 0.3.0-beta. */
        fun isNewer(found: String, installed: String): Boolean {
            fun parts(version: String) = version.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
            val (a, b) = parts(found) to parts(installed)
            for (i in 0 until maxOf(a.size, b.size)) {
                val order = (a.getOrElse(i) { 0 }).compareTo(b.getOrElse(i) { 0 })
                if (order != 0) return order > 0
            }
            return '-' !in found && '-' in installed
        }
    }
}

/**
 * New versions from GitHub. The file is taken past the shield, and where this network does not let there - by the
 * download manager of the system, which goes through the shield like any other application. Only a file signed with our own key is installed.
 */
class Updates(private val context: Context, private val fetch: (String) -> String?) {

    /** [progress] is null until the download begins; [asked] - the user has already answered in this visit. */
    data class State(
        val found: Release? = null, val progress: Float? = null, val installing: Boolean = false,
        val error: String = "", val asked: Boolean = false, val checking: Boolean = false, val checkedAt: Long = 0L
    )

    private val _state = MutableStateFlow(State())
    val state = _state.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val busy = AtomicBoolean()
    private val prefs by lazy { context.getSharedPreferences("updates", Context.MODE_PRIVATE) }

    private val _news = MutableStateFlow(freshNews())
    /** What this version has brought, until it is read. Empty after a clean installation: there is nothing to compare with. */
    val news = _news.asStateFlow()

    private val _recent = MutableStateFlow(recentNews())
    /** The same news once they are read: for two days they can be opened again from the first screen. */
    val recent = _recent.asStateFlow()

    private fun points() = Release.changes(context.resources.openRawResource(R.raw.news).bufferedReader().readText())

    private fun freshNews(): List<String> = runCatching {
        if (prefs.getString("read", "") == BuildConfig.VERSION_NAME) return emptyList()
        val own = context.packageManager.getPackageInfo(context.packageName, 0)
        if (own.firstInstallTime == own.lastUpdateTime) return emptyList()
        points()
    }.getOrDefault(emptyList())

    private fun recentNews(): List<String> = runCatching {
        if (prefs.getString("read", "") == BuildConfig.VERSION_NAME && Release.isRecent(prefs.getLong("readAt", 0L), System.currentTimeMillis())) points() else emptyList()
    }.getOrDefault(emptyList())

    /** The two days are counted from the first reading. */
    fun newsRead() {
        if (prefs.getString("read", "") != BuildConfig.VERSION_NAME)
            prefs.edit().putString("read", BuildConfig.VERSION_NAME).putLong("readAt", System.currentTimeMillis()).apply()
        _news.value = emptyList()
        _recent.value = recentNews()
    }

    fun newsAgain() { _news.value = _recent.value }

    /** Other builds are signed with other keys and cannot be replaced by the file from GitHub. */
    val supported = BuildConfig.UPDATES

    /** [manual] - by the button. Otherwise at most once an hour in the application and once a day behind it. */
    fun check(manual: Boolean = false, behind: Boolean = false) {
        if (!supported) return
        val now = System.currentTimeMillis()
        val every = if (behind) DAY else HOUR
        if (manual) _state.update { it.copy(asked = false, error = "") }
        else if (now - prefs.getLong("at", 0L) in 0 until every && (behind || _state.value.found != null || _state.value.checkedAt > 0)) return
        if (!busy.compareAndSet(false, true)) return
        _state.update { it.copy(checking = true) }
        scope.launch {
            var resume = false
            try {
                clean()
                val found = SOURCES.firstNotNullOfOrNull { fetch(it)?.let(Release::parse) }
                if (found == null) {
                    if (manual) _state.update { it.copy(error = "Не удалось проверить обновления. Попробуйте позже.") }
                    return@launch
                }
                prefs.edit().putLong("at", now).apply()
                val newer = found.takeIf { Release.isNewer(it.version, BuildConfig.VERSION_NAME) }
                _state.update { it.copy(found = newer, checkedAt = now, error = "") }
                resume = !behind
                if (newer != null && behind && prefs.getString("told", "") != newer.version) {
                    prefs.edit().putString("told", newer.version).apply()
                    tell(newer)
                }
            } finally {
                _state.update { it.copy(checking = false) }
                busy.set(false)
            }
            if (resume) goOn()
        }
    }

    fun later() = _state.update { it.copy(asked = true, error = "") }

    /** The application is opened again: what was put off may be offered once more. */
    fun opened() {
        _state.update { it.copy(asked = false) }
        _recent.value = recentNews()
        check()
    }

    private fun tell(release: Release) {
        val notifications = context.getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, "Обновления", NotificationManager.IMPORTANCE_DEFAULT)
        )
        val open = PendingIntent.getActivity(
            context, 7, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        notifications.notify(
            NOTIFICATION, NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_shield_tile)
                .setContentTitle("Найдено новое обновление ${release.version}")
                .setContentText("Нажмите, чтобы обновить Щит AI")
                .setContentIntent(open).setAutoCancel(true).build()
        )
    }

    fun install() {
        if (!context.packageManager.canRequestPackageInstalls()) prefs.edit().putLong("wanted", System.currentTimeMillis()).apply()
        begin()
    }

    /**
     * The first time the system asks whether this application may install others and drops the installation. The user has
     * pressed "update" and given the permission, so it goes on without another press.
     */
    fun goOn() {
        val state = _state.value
        if (!supported || state.found == null || state.progress != null) return
        if (System.currentTimeMillis() - prefs.getLong("wanted", 0L) !in 0 until RESUME || !context.packageManager.canRequestPackageInstalls()) return
        prefs.edit().remove("wanted").apply()
        begin()
    }

    /** The file is of no use once the system has its own copy; one could also be left by a version that did not clean up. */
    private fun clean() {
        prefs.getLong("download", -1L).takeIf { it >= 0 }?.let { id ->
            runCatching { context.getSystemService(DownloadManager::class.java).remove(id) }
            prefs.edit().remove("download").apply()
        }
        context.getExternalFilesDir("updates")?.listFiles()?.forEach { it.delete() }
    }

    private fun begin() {
        val release = _state.value.found ?: return
        if (!busy.compareAndSet(false, true)) return
        _state.update { it.copy(progress = 0f, error = "", asked = false) }
        scope.launch {
            try {
                val file = download(release)
                _state.update { it.copy(progress = 1f, installing = true) }
                verify(file, release)
                hand(file)
            } catch (e: UpdateError) {
                AvtoShieldVpnService.resume(context)
                _state.update { it.copy(progress = null, installing = false, error = e.message.orEmpty()) }
            } catch (_: Exception) {
                AvtoShieldVpnService.resume(context)
                _state.update { it.copy(progress = null, installing = false, error = "Не удалось обновить. Попробуйте ещё раз.") }
            } finally {
                clean()
                busy.set(false)
            }
        }
    }

    private class UpdateError(message: String) : Exception(message)

    private suspend fun download(release: Release): File {
        val folder = context.getExternalFilesDir("updates") ?: throw UpdateError("Нет места для загрузки.")
        val manager = context.getSystemService(DownloadManager::class.java)
        clean()
        val file = File(folder, "${release.version.filter { it.isLetterOrDigit() || it in ".-" }}.apk")
        // The system may hold its downloads: data saver, battery, a queue of others.
        if (straight(release, file)) return file
        file.delete()
        _state.update { it.copy(progress = 0f) }
        val id = manager.enqueue(
            DownloadManager.Request(Uri.parse(release.url)).setTitle("Щит AI ${release.version}")
                .setMimeType("application/vnd.android.package-archive")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
                .setDestinationUri(Uri.fromFile(file))
        )
        prefs.edit().putLong("download", id).apply()
        var moved = System.currentTimeMillis()
        var before = -1L
        while (true) {
            delay(400)
            val (status, done, total) = manager.query(DownloadManager.Query().setFilterById(id)).use { row ->
                if (!row.moveToFirst()) throw UpdateError("Загрузка отменена.")
                fun number(name: String) = row.getLong(row.getColumnIndexOrThrow(name))
                Triple(number(DownloadManager.COLUMN_STATUS).toInt(), number(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR),
                    number(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
            }
            if (done != before) { before = done; moved = System.currentTimeMillis() }
            val size = if (total > 0) total else release.size
            _state.update { it.copy(progress = if (size > 0) (done.toFloat() / size).coerceIn(0f, 1f) else 0f) }
            when {
                status == DownloadManager.STATUS_SUCCESSFUL -> return file
                status == DownloadManager.STATUS_FAILED -> throw UpdateError("Не удалось скачать. Попробуйте ещё раз.")
                System.currentTimeMillis() - moved > STUCK -> {
                    manager.remove(id)
                    throw UpdateError("Загрузка остановилась. Проверьте интернет и попробуйте ещё раз.")
                }
            }
        }
    }

    /** False when it is not possible or too slow this way. */
    private fun straight(release: Release, file: File): Boolean = runCatching {
        val connection = java.net.URL(release.url).openConnection() as java.net.HttpURLConnection
        try {
            connection.connectTimeout = 8_000
            connection.readTimeout = 8_000
            connection.setRequestProperty("User-Agent", "Shield-AI")
            if (connection.responseCode != 200) return false
            val size = connection.contentLengthLong.takeIf { it > 0 } ?: release.size
            if (release.size > 0 && size != release.size) return false
            val began = System.currentTimeMillis()
            var done = 0L
            connection.inputStream.use { input ->
                file.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        done += n
                        val spent = System.currentTimeMillis() - began
                        if (spent > SLOW_AFTER && done * 1000 / spent < SLOW) return false
                        if (size > 0) _state.update { it.copy(progress = (done.toFloat() / size).coerceIn(0f, 1f)) }
                    }
                }
            }
            size <= 0 || done == size
        } finally {
            connection.disconnect()
        }
    }.getOrDefault(false)

    private fun verify(file: File, release: Release) {
        val wrong = UpdateError("Файл повреждён или подписан не нами, установка отменена.")
        if (release.sha256.isNotBlank() && sha256(file) != release.sha256) throw wrong
        val packages = context.packageManager
        @Suppress("DEPRECATION")
        val found = packages.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNING_CERTIFICATES) ?: throw wrong
        @Suppress("DEPRECATION")
        val own = packages.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        fun keys(info: android.content.pm.PackageInfo) = info.signingInfo?.apkContentsSigners.orEmpty().map { it.toCharsString() }.toSet()
        if (found.packageName != own.packageName || keys(found).isEmpty() || keys(found) != keys(own)) throw wrong
        if (found.longVersionCode <= own.longVersionCode) throw UpdateError("Эта версия уже установлена.")
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** The rest is up to the system: it asks the user and replaces the application. */
    private suspend fun hand(file: File) {
        val installer = context.packageManager.packageInstaller
        installer.mySessions.forEach { runCatching { installer.abandonSession(it.sessionId) } }
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(file.length())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            session.openWrite("base.apk", 0, file.length()).use { out ->
                file.inputStream().use { it.copyTo(out, 256 * 1024) }
                session.fsync(out)
            }
            val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            AvtoShieldVpnService.pauseForUpdate(context)
            session.commit(
                PendingIntent.getBroadcast(
                    context, id, Intent(context, InstallResult::class.java), PendingIntent.FLAG_UPDATE_CURRENT or mutable
                ).intentSender
            )
        }
    }

    /** [message] is null when the user has simply refused. */
    internal fun finished(message: String?) {
        if (message != "") AvtoShieldVpnService.resume(context)
        _state.update { it.copy(progress = null, installing = false, error = message.orEmpty(), asked = message == null) }
        if (message == null) goOn()
    }

    companion object {
        /**
         * The same words in both. The interface of GitHub answers one address 60 times an hour, and behind a server there
         * are many people, so a plain file of the release is asked first. See tools/release.sh.
         */
        private val SOURCES = listOf(
            "https://github.com/qOrionx/Shield-AI/releases/latest/download/update.json",
            "https://api.github.com/repos/qOrionx/Shield-AI/releases/latest"
        )
        private const val CHANNEL = "updates"
        private const val NOTIFICATION = 77
        private const val HOUR = 3600_000L
        private const val DAY = 24 * HOUR
        private const val STUCK = 90_000L
        /** Bytes in a second; slower than that a server is likely to do better. */
        private const val SLOW = 60_000L
        private const val SLOW_AFTER = 15_000L
        private const val RESUME = 10 * 60_000L
    }
}

/** The answer of the system about the installation. */
class InstallResult : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val updates = (context.applicationContext as ru.avtoshield.vpn.AvtoShieldApp).updates
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val ask = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return updates.finished("Не удалось обновить.")
                runCatching { context.startActivity(ask.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    .onFailure { updates.finished("Откройте приложение и нажмите «Обновить» ещё раз.") }
            }
            PackageInstaller.STATUS_SUCCESS -> updates.finished("")
            PackageInstaller.STATUS_FAILURE_ABORTED -> updates.finished(null)
            PackageInstaller.STATUS_FAILURE_STORAGE -> updates.finished("Не хватает места на телефоне.")
            else -> updates.finished("Система не установила обновление. Попробуйте ещё раз.")
        }
    }
}

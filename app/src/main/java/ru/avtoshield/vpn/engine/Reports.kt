package ru.avtoshield.vpn.engine

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import ru.avtoshield.vpn.BuildConfig
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URL
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Where the reports go: a mailbox on the relay and the public key of the only computer that can open them. */
data class ReportInvite(val box: String, val key: String) {
    companion object {
        private val form = Regex("""shield-report:1:([a-z0-9]{24,60}):([A-Za-z0-9_-]{87})(?![A-Za-z0-9_-])""")
        fun find(text: String): ReportInvite? = form.find(text)?.let { ReportInvite(it.groupValues[1], it.groupValues[2]) }
            ?.takeIf { runCatching { ReportSeal.publicKey(it.key) }.isSuccess }
    }
}

/** One key for one letter (ECDH P-256, HKDF-SHA256, AES-256-GCM): the relay and the phone itself cannot open it later. */
internal object ReportSeal {
    private const val INFO = "shield-report-1"
    private val curve: ECParameterSpec by lazy {
        AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }.getParameterSpec(ECParameterSpec::class.java)
    }

    fun publicKey(text: String): PublicKey {
        val raw = Base64.getUrlDecoder().decode(text)
        require(raw.size == 65 && raw[0].toInt() == 4)
        val x = BigInteger(1, raw.copyOfRange(1, 33))
        val y = BigInteger(1, raw.copyOfRange(33, 65))
        // A point outside the curve would give the secret away.
        val p = (curve.curve.field as java.security.spec.ECFieldFp).p
        require(x < p && y < p && (y * y - (x * x * x + curve.curve.a * x + curve.curve.b)).mod(p).signum() == 0)
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), curve))
    }

    private fun fixed(n: BigInteger): ByteArray = n.toByteArray().let { b ->
        if (b.size >= 32) b.copyOfRange(b.size - 32, b.size) else ByteArray(32 - b.size) + b
    }

    fun raw(key: ECPublicKey): ByteArray = byteArrayOf(4) + fixed(key.w.affineX) + fixed(key.w.affineY)

    fun derive(secret: ByteArray, salt: ByteArray): ByteArray {
        fun hmac(key: ByteArray, data: ByteArray) = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(data) }
        return hmac(hmac(salt, secret), INFO.toByteArray() + 1)
    }

    /** Whether the owner of the key has really said that. */
    fun signed(text: String, signature: String, by: String): Boolean = runCatching {
        java.security.Signature.getInstance("SHA256withECDSA").run {
            initVerify(publicKey(by)); update(text.toByteArray()); verify(Base64.getUrlDecoder().decode(signature))
        }
    }.getOrDefault(false)

    fun close(open: ByteArray, to: String): String {
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val secret = KeyAgreement.getInstance("ECDH").run { init(pair.private); doPhase(publicKey(to), true); generateSecret() }
        val sender = raw(pair.public as ECPublicKey)
        val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val sealed = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(derive(secret, sender), "AES"), GCMParameterSpec(128, nonce)); doFinal(open)
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(sender + nonce + sealed)
    }
}

/** A technical event. Sites, applications, addresses and names of servers are never put here. */
@Serializable
data class ReportEvent(val n: Long, val t: Long, val k: String, val m: String, val p: Boolean = false, val s: String = "")

@Serializable
internal data class ReportHead(val id: String, val name: String, val app: String, val android: String, val model: String, /** The oldest event still kept here. */ val first: Long)

/**
 * Tells one trusted computer what went wrong. Off until the owner of the phone accepts an invitation. Everything waits
 * on the phone until that computer confirms it, so neither of them has to be on the net at the same time.
 */
class Reports(private val context: Context, private val fetch: (String) -> String?, private val state: () -> String) {
    data class Info(val on: Boolean = false, val invited: Boolean = false, val waiting: Int = 0, val receivedAt: Long = 0L, val sending: Boolean = false, val asked: Boolean = true)

    private val prefs by lazy { context.getSharedPreferences("reports", Context.MODE_PRIVATE) }
    private val file by lazy { File(context.filesDir, "reports.jsonl") }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val json = Json { ignoreUnknownKeys = true }
    private val _info = MutableStateFlow(Info())
    val info = _info.asStateFlow()
    private val _events = MutableStateFlow(emptyList<ReportEvent>())
    /** What waits on the phone, for its owner to see. */
    val events = _events.asStateFlow()
    private val lastTold = HashMap<String, Long>()
    @Volatile private var on = false

    init {
        on = prefs.getBoolean("on", false)
        _events.value = runCatching {
            file.readLines().mapNotNull { runCatching { json.decodeFromString<ReportEvent>(it) }.getOrNull() }
        }.getOrDefault(emptyList())
        show()
    }

    private fun show(sending: Boolean = false) {
        _info.value = Info(on, BuildConfig.UPDATES || prefs.contains("box"), _events.value.size, prefs.getLong("received", 0L), sending,
            asked = !BuildConfig.UPDATES || on || prefs.getBoolean("declined", false) || prefs.contains("box"))
    }

    /** The question of the first start has been answered with "no"; it is not repeated. */
    fun decline() { prefs.edit().putBoolean("declined", true).apply(); show() }

    fun accept(invite: ReportInvite, name: String) {
        scope.launch {
            val edit = prefs.edit()
            if (prefs.getString("box", "") != invite.box) edit.putLong("sentTo", 0L).putLong("received", 0L)
            if (prefs.getString("id", "").isNullOrBlank()) edit.putString("id", ByteArray(6).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) })
            edit.putString("box", invite.box).putString("key", invite.key)
                .putString("name", name.ifBlank { Build.MODEL }.take(40)).putBoolean("on", true).putLong("tried", 0L).apply()
            on = true
            add("включено", "Отчёты включены", false)
            send()
        }
    }

    /** Turned off means that nothing is left behind either. */
    fun turn(value: Boolean) {
        if (value && !prefs.contains("box")) return accept(HOME, "")
        scope.launch {
            on = value
            prefs.edit().putBoolean("on", value).putLong("tried", 0L).apply()
            if (value) { add("включено", "Отчёты включены", false); send() } else keep(emptyList())
            show()
        }
    }

    /** [problem] - somebody has noticed it or could have: the state of the phone is added and the letter does not wait. */
    fun note(kind: String, text: String, problem: Boolean = false) {
        if (!on) return
        scope.launch { if (on) add(kind, text, problem) }
    }

    private fun add(kind: String, text: String, problem: Boolean) {
        val now = System.currentTimeMillis()
        // The same thing again and again says nothing new.
        val same = "$kind|$text"
        if (now - (lastTold[same] ?: 0L) in 0 until REPEAT_MS) return
        if (lastTold.size > 200) lastTold.clear()
        lastTold[same] = now
        val n = prefs.getLong("next", 1L)
        prefs.edit().putLong("next", n + 1).also { if (problem) it.putBoolean("urgent", true) }.apply()
        val event = ReportEvent(n, now, kind, text.take(MAX_TEXT), problem, if (problem) runCatching(state).getOrDefault("") else "")
        keep((_events.value + event).filter { now - it.t < KEEP_MS }.takeLast(KEEP))
    }

    private fun keep(list: List<ReportEvent>) {
        val grown = list.size == _events.value.size + 1 && list.dropLast(1) == _events.value
        _events.value = list
        runCatching {
            if (grown) file.appendText(json.encodeToString(list.last()) + "\n")
            else {
                val fresh = File(file.path + ".new")
                fresh.writeText(list.joinToString("") { json.encodeToString(it) + "\n" })
                fresh.renameTo(file)
            }
        }
        show()
    }

    /** Once a minute while the process lives. */
    fun tick() {
        if (!on || _events.value.isEmpty()) return
        scope.launch {
            val now = System.currentTimeMillis()
            val waited = now - prefs.getLong("tried", 0L)
            val fresh = _events.value.any { it.n > prefs.getLong("sentTo", 0L) }
            when {
                waited < 0 || fresh && prefs.getBoolean("urgent", false) && waited >= URGENT_MS || _events.value.isNotEmpty() && waited >= USUAL_MS -> send()
                prefs.getLong("sentTo", 0L) > 0 && _events.value.any { it.n <= prefs.getLong("sentTo", 0L) } && now - prefs.getLong("asked", 0L) >= ASK_MS -> confirm()
            }
        }
    }

    fun sendNow() { scope.launch { add("проверка", "Отправлено вручную", false); prefs.edit().putLong("sentTo", 0L).apply(); send() } }

    /** Takes off the phone what the computer has read. */
    private fun confirm() {
        prefs.edit().putLong("asked", System.currentTimeMillis()).apply()
        val id = prefs.getString("id", "")
        val got = fetch("$RELAY/${prefs.getString("box", "")}-ok/raw?poll=1&since=12h")?.lineSequence()
            ?.mapNotNull { line -> line.trim().split(' ').takeIf { it.size == 3 && it[0] == id && ReportSeal.signed("${it[0]} ${it[1]}", it[2], prefs.getString("key", "").orEmpty()) }?.get(1)?.toLongOrNull() }?.maxOrNull() ?: return
        // Never more than was really sent: the next numbers are still to come.
        val upTo = minOf(got, prefs.getLong("next", 1L) - 1)
        if (_events.value.none { it.n <= upTo }) return
        prefs.edit().putLong("received", System.currentTimeMillis()).apply()
        keep(_events.value.filter { it.n > upTo })
    }

    private fun send() {
        if (!on) return
        show(sending = true)
        try {
            confirm()
            val now = System.currentTimeMillis()
            // The relay forgets a letter in 12 hours: what is not confirmed by then is sent again.
            val again = now - prefs.getLong("sentAt", 0L) > AGAIN_MS
            val from = if (again) 0L else prefs.getLong("sentTo", 0L)
            val list = _events.value.filter { it.n > from }
            prefs.edit().putLong("tried", now).putBoolean("urgent", false).apply()
            if (list.isEmpty()) return
            if (again) prefs.edit().putLong("sentAt", now).apply()
            val head = json.encodeToString(ReportHead(prefs.getString("id", "").orEmpty(), prefs.getString("name", "").orEmpty(),
                BuildConfig.VERSION_NAME, Build.VERSION.RELEASE, Build.MODEL, _events.value.first().n))
            for ((last, letter) in letters(head, list)) {
                if (!post(ReportSeal.close(letter, prefs.getString("key", "").orEmpty()))) {
                    prefs.edit().putBoolean("urgent", true).also { if (again) it.putLong("sentAt", 0L) }.apply()
                    return
                }
                prefs.edit().putLong("sentTo", last).apply()
            }
        } catch (_: Exception) {
            prefs.edit().putBoolean("urgent", true).apply()
        } finally {
            show()
        }
    }

    private fun post(letter: String): Boolean {
        val box = prefs.getString("box", "").orEmpty()
        val direct = runCatching {
            val c = URL("$RELAY/$box").openConnection() as HttpURLConnection
            try {
                c.connectTimeout = 8_000; c.readTimeout = 8_000; c.requestMethod = "POST"; c.doOutput = true
                // Not to the push services of Google: a program reads it, not a person.
                c.setRequestProperty("Firebase", "no")
                c.setRequestProperty("User-Agent", "Shield-AI")
                c.outputStream.use { it.write(letter.toByteArray()) }
                c.responseCode == 200
            } finally { c.disconnect() }
        }.getOrDefault(false)
        // Where this network does not let there: through the server that works now.
        return direct || fetch("$RELAY/$box/publish?firebase=no&message=$letter") != null
    }

    /** How the process ended the last times: Android remembers what the application itself could not write. */
    fun pastEnds() {
        if (!on) return
        val seen = prefs.getLong("ends", System.currentTimeMillis() - 60_000L)
        val crash = File(context.filesDir, "crash.txt").takeIf { it.lastModified() > seen }?.let { runCatching { it.readText() }.getOrNull() }
        scope.launch {
            var latest = seen
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) runCatching {
                context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(context.packageName, 0, 10)
                    .filter { it.timestamp > seen }.sortedBy { it.timestamp }.forEach { end ->
                        latest = maxOf(latest, end.timestamp)
                        add("процесс", "Процесс завершился: ${reason(end.reason)}, ${clock(end.timestamp)}, память ${end.rss / 1024} МБ" +
                            (end.description?.let { ", " + plain(it) } ?: "") + trace(end), end.reason in BAD)
                    }
            }
            if (!crash.isNullOrBlank()) add("сбой", "Приложение упало\n$crash", true)
            prefs.edit().putLong("ends", maxOf(latest, System.currentTimeMillis())).apply()
        }
    }

    private fun trace(end: ApplicationExitInfo): String = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) "" else runCatching {
        when (end.reason) {
            ApplicationExitInfo.REASON_ANR -> end.traceInputStream?.bufferedReader()?.useLines { mainThread(it) }.orEmpty()
            // The record of a native crash is binary: only names of functions are taken out of it.
            ApplicationExitInfo.REASON_CRASH_NATIVE -> end.traceInputStream?.use { functions(it.readNBytesCompat(400_000)) }.orEmpty()
            else -> ""
        }
    }.getOrDefault("")

    private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val part = ByteArray(16_384)
        while (out.size() < limit) { val n = read(part); if (n < 0) break; out.write(part, 0, n) }
        return out.toByteArray()
    }

    companion object {
        const val RELAY = "https://ntfy.sh"
        /** Of the one who makes this build. The key only closes letters, it cannot open them. */
        val HOME = ReportInvite("b9a5dc474be9520eea7f8d3b58620ea1c386fb69", "BNCKHOiT5y_zVNGxrDPMhzlIYso9_xj594x5CgPxTUfEsIo4Or9U-uGPOFDc1243kIAz_tIT8pwngnkSb4cWoYk")
        private const val MINUTE = 60_000L
        private const val REPEAT_MS = 10 * MINUTE
        private const val URGENT_MS = 10 * MINUTE
        private const val USUAL_MS = 180 * MINUTE
        private const val ASK_MS = 30 * MINUTE
        private const val AGAIN_MS = 360 * MINUTE
        private const val KEEP_MS = 30L * 24 * 60 * MINUTE
        private const val KEEP = 3000
        private const val MAX_TEXT = 5000
        /** The relay takes 4096 bytes; the seal and Base64 need their part. */
        private const val LETTER = 2500
        private val BAD = setOf(ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE, ApplicationExitInfo.REASON_ANR,
            ApplicationExitInfo.REASON_LOW_MEMORY, ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE, ApplicationExitInfo.REASON_INITIALIZATION_FAILURE)

        private fun clock(at: Long) = java.text.SimpleDateFormat("dd.MM HH:mm:ss", java.util.Locale.ROOT).format(java.util.Date(at))

        internal fun plain(text: String) = text.replace(Regex("""\S+://\S+|\b\d{1,3}(?:\.\d{1,3}){3}\b|\S+@\S+"""), "…").replace('\n', ' ').take(160)

        internal fun mainThread(lines: Sequence<String>) = lines.dropWhile { !it.startsWith("\"main\"") }.drop(1)
            .takeWhile { it.isNotBlank() }.map { it.trim() }.filter { it.startsWith("at ") || it.startsWith("native:") }.take(25).joinToString("") { "\n  $it" }

        internal fun functions(bytes: ByteArray) = Regex("""[A-Za-z_<][\w<>$.&' ]*(?:::[\w<>$.&' {}#]+)+""").findAll(String(bytes, Charsets.ISO_8859_1))
            .map { it.value.trim().take(140) }.distinct().take(25).joinToString("") { "\n  $it" }

        private fun reason(code: Int) = when (code) {
            ApplicationExitInfo.REASON_EXIT_SELF -> "вышло само"
            ApplicationExitInfo.REASON_SIGNALED -> "остановлено сигналом"
            ApplicationExitInfo.REASON_LOW_MEMORY -> "не хватило памяти телефона"
            ApplicationExitInfo.REASON_CRASH -> "сбой в приложении"
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "сбой в ядре"
            ApplicationExitInfo.REASON_ANR -> "приложение зависло"
            ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "не смогло запуститься"
            ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "сменились разрешения"
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "система сочла расход слишком большим"
            ApplicationExitInfo.REASON_USER_REQUESTED -> "остановлено человеком или обновлением"
            else -> "причина $code"
        }

        internal fun pack(text: String): ByteArray = ByteArrayOutputStream().also { out ->
            DeflaterOutputStream(out, Deflater(9, true)).use { it.write(text.toByteArray()) }
        }.toByteArray()

        /** Letters small enough for the relay, each with the number of its last event. */
        internal fun letters(head: String, events: List<ReportEvent>): List<Pair<Long, ByteArray>> {
            val ready = ArrayList<Pair<Long, ByteArray>>()
            var text = head
            var letter: ByteArray? = null
            var last = 0L
            for (event in events) {
                var e = event
                val more = text + "\n" + Json.encodeToString(e)
                val packed = pack(more)
                if (packed.size <= LETTER) { text = more; letter = packed; last = e.n; continue }
                letter?.let { ready += last to it }
                var alone = head + "\n" + Json.encodeToString(e)
                while (pack(alone).size > LETTER) { e = e.copy(m = e.m.take(e.m.length / 2), s = e.s.take(e.s.length / 2)); alone = head + "\n" + Json.encodeToString(e) }
                text = alone; letter = pack(alone); last = e.n
            }
            letter?.let { ready += last to it }
            return ready
        }
    }
}

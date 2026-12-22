package ru.avtoshield.vpn.vpn

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.ParcelFileDescriptor
import android.os.Process
import java.io.BufferedReader
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Tunnel without the Android VPN: a root helper (native/roottun.c) creates an ordinary interface and routes
 * applications into it. The system reports no VPN, so there is no key in the status bar and applications that
 * refuse to work with a VPN do not notice it. The helper removes its rules as soon as this object is closed or
 * the application dies.
 */
class RootTunnel private constructor(
    private val socket: LocalSocket,
    val tun: ParcelFileDescriptor
) : Closeable {
    private val input: BufferedReader = socket.inputStream.bufferedReader()

    @Synchronized
    private fun ask(command: String): Int = try {
        socket.outputStream.write((command + "\n").toByteArray())
        input.readLine()?.trim()?.toIntOrNull() ?: -1
    } catch (_: IOException) {
        -1
    }

    /** Starts routing; call it when the core is ready to take packets. */
    fun start() {
        val err = ask("go")
        if (err != 0) throw IOException("ядро не приняло правила ($err)")
    }

    /** UID of the application that owns the connection, -1 when unknown. */
    fun owner(proto: Int, srcIp: String, srcPort: Int, dstIp: String, dstPort: Int): Int =
        ask("uid $proto $srcIp $srcPort $dstIp $dstPort")

    override fun close() {
        runCatching { socket.close() }
        runCatching { tun.close() }
    }

    companion object {
        private const val HELPER = "libroottun.so"
        private const val INTERFACE = "rmnet7"
        private const val TABLE = 2077

        fun open(context: Context, mtu: Int): RootTunnel {
            val helper = File(context.applicationInfo.nativeLibraryDir, HELPER)
            val name = "shield." + UUID.randomUUID()
            LocalServerSocket(name).use { server ->
                val su = ProcessBuilder(
                    "su", "-c", "'${helper.path}' $name ${Process.myUid()} $INTERFACE $mtu $TABLE"
                ).redirectErrorStream(true).start()
                // accept() has no timeout of its own: a refused root request must not hang the start.
                val guard = thread(isDaemon = true) {
                    val done = runCatching { su.waitFor(20, TimeUnit.SECONDS) }.getOrDefault(true)
                    if (!done || runCatching { su.exitValue() }.getOrDefault(1) != 0) {
                        su.destroy()
                        runCatching { LocalSocket().use { it.connect(server.localSocketAddress) } }
                    }
                }
                val socket = server.accept()
                guard.interrupt()
                try {
                    if (socket.peerCredentials.uid != 0) throw IOException("нет root-доступа")
                    socket.soTimeout = 5_000
                    if (socket.inputStream.read() != 'T'.code) throw IOException("не удалось создать интерфейс")
                    val fd = socket.ancillaryFileDescriptors?.firstOrNull() ?: throw IOException("не удалось создать интерфейс")
                    val tun = ParcelFileDescriptor.dup(fd)
                    android.system.Os.close(fd)
                    return RootTunnel(socket, tun)
                } catch (e: Exception) {
                    runCatching { socket.close() }
                    throw e
                }
            }
        }
    }
}

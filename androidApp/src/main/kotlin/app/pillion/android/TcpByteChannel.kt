package app.pillion.android

import android.util.Log
import app.pillion.core.ByteChannel
import app.pillion.core.MirrorSettings
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * A [ByteChannel] over TCP to the desktop NaviLite simulator (`receiver.py`).
 *
 * Works over USB via `adb reverse tcp:28220 tcp:28220` (`host = "127.0.0.1"`)
 * or wirelessly over Wi-Fi LAN (`host = "<PC_LAN_IP>"`), speaking the exact same
 * NaviLite wire framing and CCU handshake as Bluetooth RFCOMM.
 */
class TcpByteChannel(
    private val host: String = MirrorSettings.DEFAULT_SIMULATOR_HOST,
    private val port: Int = MirrorSettings.DEFAULT_SIMULATOR_PORT,
) : ByteChannel {
    private var socket: Socket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null
    @Volatile private var connectingSocket: Socket? = null
    @Volatile private var cancelled = false

    override fun open() {
        cancelled = false
        val targetHost = host.trim().ifEmpty { MirrorSettings.DEFAULT_SIMULATOR_HOST }
        Log.d(TAG, "tcp-sim: connecting to $targetHost:$port")
        val s = Socket()
        connectingSocket = s
        try {
            s.tcpNoDelay = true
            if (cancelled) throw IOException("TCP simulator connection cancelled")
            s.connect(InetSocketAddress(targetHost, port), CONNECT_TIMEOUT_MS)
            if (cancelled) throw IOException("TCP simulator connection cancelled")
            socket = s
            input = s.getInputStream()
            output = s.getOutputStream()
            connectingSocket = null
            Log.d(TAG, "tcp-sim: connected to $targetHost:$port")
        } catch (t: Throwable) {
            runCatching { s.close() }
            connectingSocket = null
            throw IOException("XMAX simulator unreachable at $targetHost:$port (${t.message})", t)
        }
    }

    override fun write(bytes: ByteArray) {
        val out = output ?: error("channel not open")
        out.write(bytes)
        out.flush()
    }

    override fun read(buffer: ByteArray): Int =
        (input ?: error("channel not open")).read(buffer)

    override fun close() {
        cancelled = true
        runCatching { connectingSocket?.close() }
        runCatching { socket?.close() }
        connectingSocket = null
        socket = null
        input = null
        output = null
    }

    private companion object {
        const val TAG = "Pillion"
        const val CONNECT_TIMEOUT_MS = 4_000
    }
}

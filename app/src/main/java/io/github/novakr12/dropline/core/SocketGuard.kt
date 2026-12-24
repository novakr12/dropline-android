package io.github.novakr12.dropline.core

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.io.OutputStream
import java.net.Socket
import java.net.SocketTimeoutException

class SocketGuard(private val stallTimeoutMs: Long) {
    private var socket: Socket? = null
    private var closed = false

    @Volatile
    private var stalled = false

    @Volatile
    private var writingSince: Long? = null

    suspend fun <T> run(work: suspend () -> T): T = coroutineScope {
        val watchdog = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                while (!stalled) {
                    delay(stallTimeoutMs / 10)
                    val since = writingSince ?: continue
                    stalled = System.nanoTime() - since >= stallTimeoutMs * 1_000_000L
                }
            } finally {
                close()
            }
        }
        try {
            work()
        } catch (e: Throwable) {
            ensureActive()
            throw e
        } finally {
            watchdog.cancel()
        }
    }

    @Synchronized
    fun track(sock: Socket) {
        check(!closed) { "Stopped" }
        socket = sock
    }

    @Synchronized
    private fun close() {
        closed = true
        val sock = socket ?: return
        runCatching { sock.setSoLinger(true, 0) }
        runCatching { sock.close() }
    }

    fun outputOf(sock: Socket): OutputStream {
        val out = sock.outputStream
        return object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()))

            override fun write(b: ByteArray, off: Int, len: Int) {
                for (start in off until off + len step DroplineConstants.CHUNK_SIZE) {
                    writingSince = System.nanoTime()
                    try {
                        out.write(b, start, minOf(DroplineConstants.CHUNK_SIZE, off + len - start))
                    } catch (e: Exception) {
                        throw if (stalled) SocketTimeoutException("Peer stopped receiving") else e
                    } finally {
                        writingSince = null
                    }
                }
            }

            override fun flush() = out.flush()
        }
    }
}

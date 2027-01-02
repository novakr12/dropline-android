package io.github.novakr12.dropline.core

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.io.OutputStream
import java.net.Socket
import java.net.SocketTimeoutException

class StoppedException : Exception("Stopped")

// Blocking Socket writes have no write timeout and ignore coroutine cancellation, so this
// watches for stalled writes and aborts the socket with SO_LINGER(0) to unblock immediately.
class SocketGuard(private val stallTimeoutMs: Long, private val stop: Job = Job()) {
    private var socket: Socket? = null
    private var closed = false

    @Volatile
    private var stalled = false

    @Volatile
    private var writingSince: Long? = null

    @Volatile
    private var stopped = false

    @Volatile
    var allSent = false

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
        val stopper = launch(start = CoroutineStart.UNDISPATCHED) {
            stop.join()
            // If all bytes are already on the wire, give the peer a brief moment to send its final ack.
            if (allSent) delay(CONFIRM_GRACE_MS)
            stopped = true
            close()
        }
        try {
            work()
        } catch (e: Throwable) {
            ensureActive()
            throw if (stopped) StoppedException() else e
        } finally {
            stopper.cancel()
            watchdog.cancel()
        }
    }

    @Synchronized
    fun checkOpen() = check(!closed) { "Stopped" }

    val isStopped: Boolean
        get() = stopped || stop.isCompleted

    fun onStop(block: () -> Unit): DisposableHandle = stop.invokeOnCompletion { block() }

    @Synchronized
    fun track(sock: Socket) {
        checkOpen()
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

    companion object {
        private const val CONFIRM_GRACE_MS = 2_000L
    }
}

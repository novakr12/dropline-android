package io.github.novakr12.dropline.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import kotlin.coroutines.CoroutineContext

data class BackupItem(
    val key: String,
    val relPath: String,
    val size: Long? = null,
    val open: () -> InputStream,
) {
    constructor(key: String, relPath: String, open: () -> InputStream) : this(key, relPath, null, open)
}

data class BackupState(
    val running: Boolean,
    val message: String,
    val batch: Batch? = null,
    val photo: TransferProgress? = null,
) {
    val fraction: Double
        get() = if (batch == null) 0.0 else (batch.number - 1 + (photo?.fileFraction ?: 0.0)) / batch.total
}

private val STORAGE_ROOT = Regex("^/storage/(?:emulated/\\d+|[^/]+)/")

fun photoFolder(path: String): String {
    val folder = path.replaceFirst(STORAGE_ROOT, "").substringBeforeLast('/', "")
    return if ("/$folder/".contains("/$CAMERA_FOLDER/", ignoreCase = true)) CAMERA_FOLDER else folder
}

// Distinguish local file read errors from network IOExceptions so one bad photo is skipped
// instead of aborting the whole backup.
private class UnreadableFileException(cause: Exception) : IOException(cause)

private class BackupBlockedException(reason: String) : IllegalStateException(reason)

private class PhotoStream(input: InputStream, private val context: CoroutineContext) : FilterInputStream(input) {
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        context.ensureActive()
        return try {
            super.read(b, off, len)
        } catch (e: IOException) {
            throw UnreadableFileException(e)
        }
    }
}

class PhotoBackup(
    private val engine: DroplineEngine,
    private val dir: File,
    private val retryDelayMs: Long = 3_000L,
) {
    private val _state = MutableStateFlow<BackupState?>(null)
    val state: StateFlow<BackupState?> = _state.asStateFlow()

    fun hasHistory(peerFp: String): Boolean = doneFile(peerFp).exists()

    fun forget(peerFp: String) {
        doneFile(peerFp).delete()
    }

    suspend fun run(peerFp: String, findItems: () -> List<BackupItem>, blocked: () -> String?): String {
        var done = 0
        var total = 0
        var result = "Backup failed"
        try {
            _state.value = BackupState(running = true, message = "Looking for photos…")
            val items = findItems()
            val doneFile = doneFile(peerFp)
            val finished = if (doneFile.exists()) doneFile.readLines().toSet() else emptySet()
            val remaining = items.filter { it.key !in finished }
            total = items.size
            done = total - remaining.size
            var unreadable = 0
            for ((index, item) in remaining.withIndex()) {
                try {
                    sendWithRetries(peerFp, item, Batch(index + 1, remaining.size), blocked)
                    if (!engine.isTrusted(peerFp)) throw PeerRefusedException("Device was unpaired")
                    // Record each photo as soon as it lands so an interrupted backup resumes cleanly.
                    doneFile.appendText("${item.key}\n")
                    done++
                } catch (_: UnreadableFileException) {
                    unreadable++
                }
            }
            result = when {
                total == 0 -> "No photos or videos found in the chosen folders"
                unreadable > 0 -> "$done of $total backed up. $unreadable could not be read."
                remaining.isEmpty() -> "Nothing new. All $total already sent."
                else -> "All $total backed up. ${remaining.size} new."
            }
        } catch (e: CancellationException) {
            result = "Stopped. $done of $total backed up."
            throw e
        } catch (e: Exception) {
            val lostConnection = generateSequence<Throwable>(e) { it.cause }.any { it is IOException }
            val reason = if (lostConnection) "can't reach the computer" else e.message
            result = "$done of $total backed up. Stopped: $reason"
        } finally {
            _state.value = BackupState(running = false, message = result)
        }
        return result
    }

    private suspend fun sendWithRetries(peerFp: String, item: BackupItem, batch: Batch, blocked: () -> String?) {
        val context = currentCoroutineContext()
        val name = item.relPath.substringAfterLast('/')
        var file = OutgoingFile(item.relPath, item.size) {
            try {
                PhotoStream(item.open(), context)
            } catch (e: Exception) {
                throw UnreadableFileException(e)
            }
        }
        for (attempt in 1..MAX_ATTEMPTS) {
            blocked()?.let { throw BackupBlockedException(it) }
            var checkedAt = System.nanoTime()
            val stop = Job()
            val cancelHandle = context[Job]?.invokeOnCompletion { stop.complete() }
            try {
                engine.sendFiles(peerFp, listOf(file), backup = true, batch = batch, stop = stop) { progress ->
                    context.ensureActive()
                    // A Tailscale connection survives the switch from Wi-Fi to mobile data.
                    if (System.nanoTime() - checkedAt >= BLOCKED_CHECK_NS) {
                        blocked()?.let { throw BackupBlockedException(it) }
                        checkedAt = System.nanoTime()
                    }
                    _state.value = BackupState(
                        running = true,
                        message = "(${batch.number}/${batch.total}) $name",
                        batch = batch,
                        photo = progress,
                    )
                }
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: StoppedException) {
                context.ensureActive()
                if (attempt == MAX_ATTEMPTS) throw e
                delay(retryDelayMs)
            } catch (e: BackupBlockedException) {
                throw e
            } catch (e: UnreadableFileException) {
                throw e
            } catch (e: PeerRefusedException) {
                throw e
            } catch (e: UnsendableFileException) {
                if (!e.retryWithoutSize || file.size == null || attempt == MAX_ATTEMPTS) {
                    throw UnreadableFileException(e)
                }
                // MediaStore's size can be outdated: measure the file itself instead.
                file = file.copy(size = null)
            } catch (e: Exception) {
                if (attempt == MAX_ATTEMPTS) throw e
                delay(retryDelayMs)
            } finally {
                cancelHandle?.dispose()
                stop.complete()
            }
        }
    }

    private fun doneFile(peerFp: String) = File(dir, "photo-backup-${peerFp.lowercase(Locale.ROOT)}.txt")

    companion object {
        private const val MAX_ATTEMPTS = 3
        private const val BLOCKED_CHECK_NS = 1_000_000_000L
    }
}

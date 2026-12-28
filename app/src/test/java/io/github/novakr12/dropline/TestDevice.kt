package io.github.novakr12.dropline

import io.github.novakr12.dropline.core.DroplineCallbacks
import io.github.novakr12.dropline.core.DroplineEngine
import io.github.novakr12.dropline.core.PendingRequest
import io.github.novakr12.dropline.core.ReceivedFileHandle
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.BindException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

fun <T> whenPortIsFree(open: () -> T): T {
    val end = System.currentTimeMillis() + 10_000
    while (true) {
        try {
            return open()
        } catch (e: BindException) {
            if (System.currentTimeMillis() > end) throw e
            Thread.sleep(10)
        }
    }
}

class TestDevice(name: String) : DroplineCallbacks {
    private val root = Files.createTempDirectory("dropline-device").toFile()
    val downloads = File(root, "downloads").apply { mkdirs() }
    val clips = CopyOnWriteArrayList<String>()
    val links = CopyOnWriteArrayList<String>()
    val notes = CopyOnWriteArrayList<String>()
    val receivedTreeUris = CopyOnWriteArrayList<String?>()
    val engine = DroplineEngine(
        File(root, "state").apply { mkdirs() },
        name,
        this,
        bindHost = "127.0.0.1",
        portOverride = 0,
    )
    val fingerprint get() = engine.identity.fingerprint

    suspend fun nextRequest(): PendingRequest = withTimeout(30_000L) {
        engine.pending.first { it.isNotEmpty() }.first()
    }

    fun stop() {
        engine.stop()
        root.deleteRecursively()
    }

    override fun createReceivedFile(
        receiveId: Long,
        index: Int,
        relPath: String,
        customTreeUri: String?,
    ): ReceivedFileHandle {
        receivedTreeUris += customTreeUri
        val file = File(downloads, relPath)
        return object : ReceivedFileHandle {
            override val output = file.outputStream()
            override val location = file.absolutePath
            override fun commit() = Unit
            override fun abort() {
                file.delete()
            }
        }
    }

    override fun onClipboardText(peerName: String, text: String) {
        clips += text
    }

    override fun onOpenUrl(peerName: String, url: String) {
        links += url
    }

    override fun onNote(peerName: String, text: String) {
        notes += text
    }

    override fun onFileReceived(peerName: String, summary: String, locations: List<String>) = Unit
    override fun onPaired(peerName: String) = Unit
}

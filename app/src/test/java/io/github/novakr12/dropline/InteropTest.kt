package io.github.novakr12.dropline

import io.github.novakr12.dropline.core.OutgoingFile
import io.github.novakr12.dropline.core.StoppedException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class InteropTest {
    private val desktopProgram = System.getenv("DROPLINE_BIN")
    private val desktopSamples = System.getenv("DROPLINE_SAMPLES")
    private val root = Files.createTempDirectory("dropline-interop").toFile()
    private val phone = TestDevice("phone")
    private val stranger = TestDevice("stranger")
    private val started = mutableListOf<Desktop>()

    private class Desktop(private val process: Process) {
        private val output = StringBuffer()
        private val reader = thread(isDaemon = true) {
            process.inputStream.reader().use { input ->
                generateSequence { input.read().takeIf { it >= 0 } }.forEach { output.append(it.toChar()) }
            }
        }

        fun printed(pattern: String): MatchResult? {
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (true) {
                val running = reader.isAlive
                Regex(pattern).find(output)?.let { return it }
                if (!running) return null
                assertTrue("no \"$pattern\" in: $output", System.nanoTime() < end)
                Thread.sleep(10)
            }
        }

        fun answer(line: String) = process.outputStream.run {
            write("$line\n".toByteArray())
            flush()
        }

        fun finish() {
            assertTrue("still running: $output", process.waitFor(60, TimeUnit.SECONDS))
            reader.join()
            assertEquals(output.toString(), 0, process.exitValue())
        }

        fun kill() {
            process.destroyForcibly().waitFor()
        }
    }

    private fun desktop(vararg args: String): Desktop {
        val home = File(root, "home").apply { mkdirs() }
        val programs = File(root, "programs").apply { mkdirs() }
        for (name in listOf("wl-paste", "wl-copy", "tailscale", "notify-send", "xdg-open")) {
            File(programs, name).apply {
                writeText("#!/bin/sh\nexit 1\n")
                setExecutable(true)
            }
        }
        val builder = ProcessBuilder(desktopProgram, *args).directory(home).redirectErrorStream(true)
        builder.environment().apply {
            clear()
            put("PATH", "$programs:/usr/bin:/bin")
            put("HOME", home.path)
            for (name in listOf("CONFIG_HOME", "DATA_HOME", "CACHE_HOME", "STATE_HOME", "RUNTIME_DIR")) {
                put("XDG_$name", File(root, name).apply { mkdirs() }.path)
            }
        }
        return Desktop(builder.start()).also { started += it }
    }

    private fun startReceiving(): Pair<Desktop, Int> {
        repeat(5) {
            val port = ServerSocket(0).use { it.localPort }
            File(root, "CONFIG_HOME/dropline").mkdirs()
            File(root, "CONFIG_HOME/dropline/config.json").writeText(
                """{"device_name":"desktop","port":$port,"download_dir":"$root/received",
                    "sync_clipboard":false,"notifications":false,"check_for_updates":false}"""
            )
            val daemon = desktop("--daemon")
            if (daemon.printed("listening on 0\\.0\\.0\\.0:$port ") != null) return daemon to port
        }
        throw AssertionError("dropline --daemon did not start")
    }

    @After
    fun cleanUp() {
        started.forEach { it.kill() }
        phone.stop()
        stranger.stop()
        root.deleteRecursively()
    }

    private suspend fun pairFromDesktop() {
        val pairing = desktop("pair", "127.0.0.1:${phone.engine.listeningPort}")
        val request = phone.nextRequest()
        val shown = pairing.printed("SAS (.+) - approve on the other device")
        assertEquals("desktop" to request.sasCode, request.peerName to shown?.groupValues?.get(1))
        phone.engine.respondRequest(request.id, true)
        pairing.printed("Does phone show SAS ${request.sasCode}\\?")
        pairing.answer("y")
        pairing.finish()
    }

    @Test
    fun aStoppedSendLeavesNoFileOnTheDesktop() = runBlocking {
        assumeTrue("DROPLINE_BIN is not set", desktopProgram != null)
        phone.engine.start()
        startReceiving()
        pairFromDesktop()
        val computer = phone.engine.trustedPeersSnapshot().single().fingerprint
        val received = File(root, "received")
        val bytes = ByteArray(64 * 1024 * 1024)
        val stop = Job()
        var opened = 0
        val stoppedHalfway = OutgoingFile("movie.mkv") {
            val sending = ++opened == 2
            object : ByteArrayInputStream(bytes) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (sending && pos >= bytes.size / 2 && !stop.isCompleted) {
                        assertEquals(1, received.list()!!.size)
                        stop.complete()
                        Thread.sleep(1_000L)
                    }
                    return super.read(b, off, len)
                }
            }
        }

        val error = runCatching { phone.engine.sendFiles(computer, listOf(stoppedHalfway), stop = stop) }.exceptionOrNull()
        assertTrue("$error", error is StoppedException)
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (received.list()!!.isNotEmpty()) {
            assertTrue(received.list()!!.toList().toString(), System.nanoTime() < end)
            Thread.sleep(20)
        }

        val next = OutgoingFile("movie.mkv") { "x".byteInputStream() }
        assertEquals(listOf(File(received, "movie.mkv").path), phone.engine.sendFiles(computer, listOf(next)))
    }

    @Test
    fun phoneAndDesktopProgramWorkTogether() = runBlocking {
        assumeTrue("DROPLINE_BIN is not set", desktopProgram != null)
        phone.engine.start()
        val (daemon, port) = startReceiving()
        val files = mapOf(
            "empty.txt" to ByteArray(0),
            "video.mp4" to ByteArray(5 * 1024 * 1024 + 7) { (it % 251).toByte() },
            "Žurka 東京 🎉.txt" to "čćžšđ".toByteArray(),
        )

        pairFromDesktop()

        val folder = File(root, "to send").apply { mkdirs() }
        val paths = files.map { (name, bytes) -> File(folder, name).apply { writeBytes(bytes) }.path }
        desktop("send", *paths.toTypedArray(), "--to", "phone").finish()
        for ((name, bytes) in files) assertArrayEquals(name, bytes, File(phone.downloads, name).readBytes())
        desktop("note", "Zdravo, škola 👋", "--to", "phone").finish()
        assertEquals(listOf("Zdravo, škola 👋"), phone.notes)

        val computer = phone.engine.trustedPeersSnapshot().single().fingerprint
        val saved = phone.engine.sendFiles(computer, files.map { (name, bytes) -> OutgoingFile(name) { bytes.inputStream() } })
        assertEquals(files.keys.map { File(root, "received/$it").path }, saved)
        for ((path, bytes) in saved.zip(files.values)) assertArrayEquals(path, bytes, File(path).readBytes())
        phone.engine.sendNote(computer, "Vidimo se u šest")
        assertEquals("phone", daemon.printed("\\[Note In] (.+) — Vidimo se u šest\n")?.groupValues?.get(1))

        phone.engine.unpair(computer)
        val again = async { phone.engine.pairTarget("127.0.0.1:$port") }
        phone.engine.respondRequest(phone.nextRequest().id, true)
        assertEquals("desktop" to computer, again.await().first.let { it.name to it.fingerprint })
    }

    @Test
    fun desktopWithoutAScreenRefusesStrangers() = runBlocking {
        assumeTrue("DROPLINE_BIN is not set", desktopProgram != null)
        val (daemon, port) = startReceiving()

        val pairing = runCatching { stranger.engine.pairTarget("127.0.0.1:$port") }
        assertEquals("pairing declined", pairing.exceptionOrNull()?.message)
        daemon.printed("Declined pair request from stranger")
        assertEquals(emptyList<Any>(), stranger.engine.trustedPeersSnapshot())
    }

    @Test
    fun bothProgramsAreTestedWithTheSameMessages() {
        assumeTrue("DROPLINE_SAMPLES is not set", desktopSamples != null)
        val own = checkNotNull(javaClass.getResource("/protocol-samples.json")).readText()

        assertEquals(File(checkNotNull(desktopSamples)).readText(), own)
    }
}

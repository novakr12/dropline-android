package io.github.novakr12.dropline

import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.DialogInterface
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.os.PersistableBundle
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.RecyclerView
import io.github.novakr12.dropline.core.ActivityItem
import io.github.novakr12.dropline.core.ActivityKind
import io.github.novakr12.dropline.core.AppConfig
import io.github.novakr12.dropline.core.BackupState
import io.github.novakr12.dropline.core.Batch
import io.github.novakr12.dropline.core.DiscoveredPeer
import io.github.novakr12.dropline.core.LinkKind
import io.github.novakr12.dropline.core.OsKind
import io.github.novakr12.dropline.core.PeerEndpoint
import io.github.novakr12.dropline.core.PeerStorage
import io.github.novakr12.dropline.core.TransferDirection
import io.github.novakr12.dropline.core.TransferProgress
import io.github.novakr12.dropline.core.shortFingerprint
import io.github.novakr12.dropline.ui.ActivityAdapter
import io.github.novakr12.dropline.ui.PeerAdapter
import io.github.novakr12.dropline.ui.PeerRow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h740dp-xhdpi")
class ScreenTest {
    private val app get() = RuntimeEnvironment.getApplication() as DroplineApp
    private val computers = mutableListOf<TestDevice>()

    @After
    fun stopReceiving() {
        app.engine.stop()
        computers.forEach { it.stop() }
    }

    @Test
    fun textFitsOnSmallScreensWithLargeText() {
        val cut = mutableListOf<String>()
        for (scale in listOf(1f, 1.3f, 1.5f)) {
            RuntimeEnvironment.setFontScale(scale)
            val screen = openWithLatest("9.9.9")
            waitFor("update label") { screen.view<View>(R.id.updateChip).isShown }
            val peersRecycler = screen.view<RecyclerView>(R.id.peersRecycler)
            val activityRecycler = screen.view<RecyclerView>(R.id.activityRecycler)
            (peersRecycler.adapter as PeerAdapter).submitList(samplePeerRows)
            (activityRecycler.adapter as ActivityAdapter).submitList(sampleActivityRows)
            shadowOf(Looper.getMainLooper()).idle()
            val running = transfer(filesTotal = 100, filesDone = 12)
            screen.showTransfer(running)
            screen.showBackup(
                BackupState(running = true, message = "(12/100) IMG_1.jpg", batch = Batch(12, 100), photo = running)
            )
            shadowOf(Looper.getMainLooper()).idle()
            for (tab in listOf(R.id.navDevices, R.id.navActivity, R.id.navPair)) {
                screen.view<View>(tab).performClick()
                shadowOf(Looper.getMainLooper()).idle()
                when (tab) {
                    R.id.navDevices -> peersRecycler.waitForRows(samplePeerRows.size)
                    R.id.navActivity -> activityRecycler.waitForRows(sampleActivityRows.size)
                }
                cutTexts(screen.window.decorView).mapTo(cut) { "$it at text size $scale" }
            }
            screen.finish()
        }
        assertEquals(emptyList<String>(), cut)
    }

    @Test
    fun onlySeveralFilesGetASecondBar() {
        val screen = openWithLatest(BuildConfig.VERSION_NAME)
        shadowOf(Looper.getMainLooper()).idle()

        screen.showTransfer(transfer(filesTotal = 100, filesDone = 12))
        shadowOf(Looper.getMainLooper()).idle()
        val transferFile = screen.view<View>(R.id.transferFile)
        assertTrue(transferFile.isShown)
        assertEquals("(13/100) IMG_1.jpg", transferFile.findViewById<TextView>(R.id.fileLabel).text.toString())

        screen.showTransfer(transfer(filesTotal = 1, filesDone = 0))
        assertFalse(screen.view<View>(R.id.transferFile).isShown)

        screen.showTransfer(transfer(filesTotal = 100, filesDone = 12, finished = true))
        assertFalse(screen.view<View>(R.id.transferFile).isShown)

        screen.view<View>(R.id.navPair).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        screen.showBackup(
            BackupState(
                running = true,
                message = "(12/100) IMG_1.jpg",
                batch = Batch(12, 100),
                photo = transfer(filesTotal = 100, filesDone = 12),
            )
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(screen.view<View>(R.id.backupFile).isShown)
        assertTrue(screen.view<View>(R.id.backupBar).isShown)

        screen.showBackup(BackupState(running = false, message = "All 100 backed up. 100 new."))
        assertFalse(screen.view<View>(R.id.backupFile).isShown)
        assertFalse(screen.view<View>(R.id.backupBar).isShown)
        assertEquals("All 100 backed up. 100 new.", screen.view<TextView>(R.id.backupStatus).text.toString())
        screen.finish()
    }

    @Test
    fun updateLabelOnlyShowsForNewerVersions() {
        val screen = openWithLatest(BuildConfig.VERSION_NAME)
        Thread.sleep(300)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(screen.view<View>(R.id.updateChip).isShown)
    }

    @Test
    fun settingsAreSaved() {
        val screen = openWithLatest(BuildConfig.VERSION_NAME)
        screen.view<EditText>(R.id.settingName).setText("My Phone")
        screen.view<EditText>(R.id.settingPort).setText("43430")
        listOf(R.id.checkAutoAccept, R.id.checkBackground, R.id.checkUpdates).forEach {
            screen.view<CheckBox>(it).isChecked = false
        }
        screen.view<View>(R.id.btnSaveSettings).performClick()

        val expected = AppConfig("My Phone", 43430, autoAcceptPaired = false, receiveInBackground = false, checkForUpdates = false)
        assertEquals(expected, PeerStorage(app.filesDir).loadConfig(""))
    }

    @Test
    fun anInvalidPortIsNotSaved() {
        val screen = openWithLatest(BuildConfig.VERSION_NAME)
        screen.view<EditText>(R.id.settingName).setText("My Phone")
        val portInput = screen.view<EditText>(R.id.settingPort)
        val save = screen.view<View>(R.id.btnSaveSettings)
        for (typed in listOf("", "0", "65536", "abc")) {
            val before = app.engine.config.value
            portInput.setText(typed)
            save.performClick()
            assertEquals(before, app.engine.config.value)
        }
        portInput.setText("43431")
        save.performClick()
        assertEquals(43431, app.engine.config.value.port)
        screen.finish()
    }

    @Test
    fun aPairingAddressComesBackWhenPairingFails() {
        val screen = openWithLatest(BuildConfig.VERSION_NAME)
        val address = "127.0.0.1:${java.net.ServerSocket(0).use { it.localPort }}"
        val input = screen.view<EditText>(R.id.manualPairInput)
        input.setText(address)
        screen.view<View>(R.id.btnManualPair).performClick()
        assertEquals("", input.text.toString())
        waitFor("typed address") { input.text.toString() == address }
        screen.finish()
    }

    @Test
    fun textThatCouldNotBeSentComesBackUnlessSomethingNewWasTyped() {
        val computer = pairedComputer("PC")
        computer.engine.stop()
        val screen = openWithLatest(BuildConfig.VERSION_NAME)
        waitFor("selected device") { screen.view<TextView>(R.id.sendTargetLabel).shown() == "Send to PC" }
        val input = screen.view<EditText>(R.id.quickInput)
        val toast = screen.view<View>(R.id.toastBar)
        for ((button, typed) in listOf(R.id.btnSendNote to "call mum", R.id.btnSendUrl to "example.com")) {
            input.setText(typed)
            screen.view<View>(button).performClick()
            assertEquals("", input.text.toString())
            waitFor("typed text") { input.text.toString() == typed }
            toast.visibility = View.GONE
            screen.view<View>(button).performClick()
            input.setText("newer")
            waitFor("error") { toast.isShown }
            assertEquals("newer", input.text.toString())
        }
        input.setText("not a link")
        screen.view<View>(R.id.btnSendUrl).performClick()
        assertEquals("not a link", input.text.toString())
        screen.finish()
    }

    @Test
    fun clipboardGoesOnlyToThePickedComputer() {
        val first = pairedComputer("PC")
        val second = pairedComputer("PC")
        runBlocking { app.engine.probeTrustedPeers() }
        assertEquals(2, app.engine.peers.value.count { it.online })

        val cancelled = sendSelected("cancelled")
        openDialog().getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        waitFor("screen to close") { cancelled.isFinishing }

        sendSelected("picked")
        val list = openDialog().listView
        val labels = List(list.adapter.count) { list.adapter.getItem(it).toString() }
        assertEquals(
            listOf(first, second).map { "PC (${shortFingerprint(it.fingerprint)})" }.toSet(),
            labels.toSet(),
        )
        val index = labels.indexOfFirst { shortFingerprint(second.fingerprint) in it }
        shadowOf(list).performItemClick(index)
        waitFor("clipboard") { second.clips.isNotEmpty() }
        assertEquals(listOf("picked"), second.clips.toList())
        assertEquals(emptyList<String>(), first.clips.toList())
    }

    @Test
    fun clipboardGoesToTheOnlyOnlineComputerWithoutAsking() {
        val first = pairedComputer("PC")
        val second = pairedComputer("Laptop")
        first.engine.stop()
        runBlocking { app.engine.probeTrustedPeers() }

        val screen = sendSelected("no question")
        waitFor("clipboard") { second.clips.isNotEmpty() }

        assertEquals(listOf("no question"), second.clips.toList())
        assertTrue(screen.isFinishing)
        assertEquals(null, ShadowDialog.getLatestDialog())
        assertEquals(emptyList<String>(), first.clips.toList())
    }

    @Test
    fun sendContinuesWhenTheScreenCloses() {
        val computer = pairedComputer("PC")
        val bytes = ByteArray(300_000) { (it % 251).toByte() }
        val uri = Uri.parse("content://photos/holiday.jpg")
        val reading = CountDownLatch(1)
        val screenClosed = CountDownLatch(1)
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) {
            object : ByteArrayInputStream(bytes) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    reading.countDown()
                    check(screenClosed.await(30, TimeUnit.SECONDS))
                    return super.read(b, off, len)
                }
            }
        }
        val controller = Robolectric.buildActivity(
            ShareReceiverActivity::class.java,
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uri),
        ).setup()
        val recycler = controller.get().view<RecyclerView>(R.id.sharePeersRecycler)
        waitFor("peer row") { recycler.childCount == 1 }
        recycler.getChildAt(0).performClick()
        waitFor("file to be opened") { reading.count == 0L }

        controller.pause().stop().destroy()
        screenClosed.countDown()

        waitFor("sent file") { app.engine.activity.value.any { it.kind == ActivityKind.FILE_SENT } }
        assertArrayEquals(bytes, File(computer.downloads, "holiday.jpg").readBytes())
        val notifications = shadowOf(app.getSystemService(NotificationManager::class.java))
        waitFor("result notification") {
            notifications.allNotifications.any {
                it.extras.getCharSequence(Notification.EXTRA_TEXT).toString() == "Sent 1 file(s)"
            }
        }
    }

    @Test
    fun sharedTextIsNotLostWhenItCannotBeSent() {
        val computer = pairedComputer("PC")
        computer.engine.stop()

        val screen = share("https://example.com/a")
        val title = screen.view<TextView>(R.id.shareTitle)
        waitFor("failure") { title.shown() == "Failed" }
        val recycler = screen.view<RecyclerView>(R.id.sharePeersRecycler)
        assertTrue(recycler.isShown)

        recycler.getChildAt(0).performClick()
        assertEquals("Sending to PC…", title.shown())
        waitFor("second failure") { title.shown() == "Failed" }
        assertFalse(screen.isFinishing)
    }

    @Test
    fun sharedLinksAreOpenedAndOtherTextIsANote() {
        val computer = pairedComputer("PC")
        for ((text, title) in listOf("https://example.com/a" to "Link opened", "see https://example.com" to "Note sent")) {
            val screen = share(text)
            waitFor("$title title") { screen.view<TextView>(R.id.shareTitle).shown() == title }
        }
        assertEquals(listOf("https://example.com/a"), computer.links.toList())
        assertEquals(listOf("see https://example.com"), computer.notes.toList())
    }

    @Test
    fun sensitiveClipboardIsNeverSent() {
        val computer = pairedComputer("PC")
        val copy = { text: String, sensitive: Boolean ->
            val clip = ClipData.newPlainText("", text)
            clip.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, sensitive)
            }
            app.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        }
        copy("password", true)
        val refused = Robolectric.buildActivity(SendClipboardActivity::class.java).setup().get()
        refused.onWindowFocusChanged(true)
        assertTrue(refused.isFinishing)
        assertEquals("Skipped sensitive clipboard item", ShadowToast.getTextOfLatestToast())

        copy("shopping list", false)
        val allowed = Robolectric.buildActivity(SendClipboardActivity::class.java).setup().get()
        allowed.onWindowFocusChanged(true)
        waitFor("clipboard") { computer.clips.isNotEmpty() }
        assertEquals(listOf("shopping list"), computer.clips.toList())
    }

    @Test
    fun pairingLinksAskFirst() {
        val computer = TestDevice("PC").also { computers += it }
        computer.engine.start()
        File(app.filesDir, "update-check").writeText(BuildConfig.VERSION_NAME)
        Robolectric.buildActivity(
            MainActivity::class.java,
            Intent(Intent.ACTION_VIEW, Uri.parse(computer.engine.pairingUri())),
        ).setup()

        val dialog = openDialog()
        assertEquals(null, app.engine.pairProgress.value)
        assertTrue(computer.engine.pending.value.isEmpty())
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        waitFor("pairing request") { computer.engine.pending.value.isNotEmpty() }
        computer.engine.respondRequest(computer.engine.pending.value.first().id, true)
        waitFor("pairing") { app.engine.trustedPeersSnapshot().isNotEmpty() }

        assertEquals(computer.fingerprint, app.engine.trustedPeersSnapshot().single().fingerprint)
    }

    @Test
    fun acceptingPairsOnlyTheComputerWhoseCodeIsShown() {
        app.engine.start()
        val asking = listOf("A", "B").map { TestDevice(it) }.onEach { computers += it }
        val answers = asking.map { computer ->
            CoroutineScope(Dispatchers.IO).async {
                runCatching { computer.engine.pairTarget("127.0.0.1:${app.engine.listeningPort}") }
            }
        }
        waitFor("both requests") {
            app.engine.pending.value.size == 2 && asking.all { it.engine.pairProgress.value?.sasCode != null }
        }
        val screen = openWithLatest(BuildConfig.VERSION_NAME)
        val title = screen.view<TextView>(R.id.pendingTitle)
        waitFor("first request") { title.isShown }
        val (accepted, declined) = asking.sortedByDescending { it.engine.config.value.deviceName == title.shown() }
        val code = accepted.engine.pairProgress.value?.sasCode
        assertEquals("Pair request · SAS $code", screen.view<TextView>(R.id.pendingDetail).shown())

        screen.view<View>(R.id.btnAccept).performClick()
        waitFor("second request") { title.shown() == declined.engine.config.value.deviceName }
        screen.view<View>(R.id.btnDecline).performClick()
        waitFor("no more requests") { !title.isShown }

        runBlocking {
            accepted.engine.respondRequest(accepted.nextRequest().id, true)
            assertTrue(answers[asking.indexOf(accepted)].await().isSuccess)
            assertEquals("pairing declined", answers[asking.indexOf(declined)].await().exceptionOrNull()?.message)
        }
        assertEquals(listOf(accepted.fingerprint), app.engine.trustedPeersSnapshot().map { it.fingerprint })
        screen.finish()
    }

    @Test
    fun pickedFilesGoToTheComputerThatWasShown() {
        val first = pairedComputer("A")
        val second = pairedComputer("B")
        runBlocking { app.engine.probeTrustedPeers() }
        val uri = Uri.parse("content://files/notes.txt")
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { "x".byteInputStream() }

        val screen = openWithLatest(BuildConfig.VERSION_NAME)
        waitFor("shown computer") { screen.view<TextView>(R.id.sendTargetLabel).shown() == "Send to A" }
        screen.view<View>(R.id.btnSendFiles).performClick()
        val picker = shadowOf(screen).nextStartedActivityForResult.intent
        app.engine.markPeerOffline(first.fingerprint)
        shadowOf(Looper.getMainLooper()).idle()
        shadowOf(screen).receiveResult(picker, Activity.RESULT_OK, Intent().setData(uri))

        waitFor("sent file") { app.engine.activity.value.any { it.kind == ActivityKind.FILE_SENT } }
        assertEquals(listOf("notes.txt"), first.downloads.list()!!.toList())
        assertEquals(emptyList<String>(), second.downloads.list()!!.toList())
    }

    private fun openWithLatest(version: String): MainActivity {
        File(app.filesDir, "update-check").writeText(version)
        return Robolectric.buildActivity(MainActivity::class.java).setup().get()
    }

    private fun pairedComputer(name: String): TestDevice {
        val computer = TestDevice(name)
        computers += computer
        computer.engine.start()
        runBlocking {
            val approval = launch { computer.engine.respondRequest(computer.nextRequest().id, true) }
            app.engine.pairTarget(computer.engine.pairingUri())
            approval.join()
        }
        return computer
    }

    private fun sendSelected(text: String): SendSelectionActivity = Robolectric.buildActivity(
        SendSelectionActivity::class.java,
        Intent(Intent.ACTION_PROCESS_TEXT).putExtra(Intent.EXTRA_PROCESS_TEXT, text),
    ).setup().get()

    private fun share(text: String): ShareReceiverActivity {
        val screen = Robolectric.buildActivity(
            ShareReceiverActivity::class.java,
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, text),
        ).setup().get()
        val recycler = screen.view<RecyclerView>(R.id.sharePeersRecycler)
        waitFor("peer row") { recycler.childCount == 1 }
        recycler.getChildAt(0).performClick()
        return screen
    }

    private fun openDialog(): AlertDialog {
        waitFor("dialog") { ShadowDialog.getLatestDialog()?.isShowing == true }
        return ShadowDialog.getLatestDialog() as AlertDialog
    }

    private fun transfer(filesTotal: Int, filesDone: Int, finished: Boolean = false) = TransferProgress(
        transferId = "many",
        peerName = "PC",
        direction = TransferDirection.RECEIVE,
        currentFile = "IMG_1.jpg",
        filesDone = filesDone,
        filesTotal = filesTotal,
        bytesDone = 2_000_000L * filesDone,
        bytesTotal = 2_000_000L * filesTotal,
        finished = finished,
        fileBytesDone = 1_000_000L,
        fileBytesTotal = 2_000_000L,
    )

    private fun <T : View> Activity.view(id: Int): T = findViewById(id)

    private fun TextView.shown() = text.toString()

    private fun waitFor(what: String, done: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!done()) {
            assertTrue("no $what", System.currentTimeMillis() < end)
            Thread.sleep(20)
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun cutTexts(view: View): List<String> = when {
        !view.isShown -> emptyList()
        view is ViewGroup -> (0 until view.childCount).flatMap { cutTexts(view.getChildAt(it)) }
        view is TextView && view !is EditText && view.text.isNotEmpty() && isCut(view) -> listOf(view.text.toString())
        else -> emptyList()
    }

    private fun isCut(view: TextView): Boolean {
        val layout = view.layout ?: return true
        val room = view.height - view.compoundPaddingTop - view.compoundPaddingBottom
        val breaksWord = (1 until layout.lineCount).map(layout::getLineStart).any {
            view.text[it - 1].isLetter() && view.text[it].isLetter()
        }
        return breaksWord || layout.height > room || layout.getEllipsisCount(layout.lineCount - 1) > 0 ||
            view.left < 0 || view.right > (view.parent as View).width
    }

    private fun RecyclerView.waitForRows(expected: Int) {
        waitFor("$expected rows") { childCount == expected }
    }

    private val samplePeerRows = listOf(
        PeerRow(
            DiscoveredPeer(
                deviceId = "living-room-pc",
                name = "Living Room PC",
                os = OsKind.WINDOWS,
                fingerprint = "1a2b3c4d5e6f70819293a4b5c6d7e8f9",
                endpoints = listOf(PeerEndpoint("192.168.1.24", 42420, LinkKind.LAN)),
                paired = true,
                online = true,
                lastSeenMs = 1_700_000_000_000,
            ),
            selected = false,
        ),
        PeerRow(
            DiscoveredPeer(
                deviceId = "work-laptop",
                name = "Work Laptop",
                os = OsKind.LINUX,
                fingerprint = "9f8e7d6c5b4a39281706f5e4d3c2b1a0",
                endpoints = listOf(PeerEndpoint("100.100.12.34", 42420, LinkKind.TAILSCALE)),
                paired = false,
                online = true,
                lastSeenMs = 1_700_000_000_000,
            ),
            selected = false,
        ),
    )

    private val sampleActivityRows = listOf(
        ActivityItem(
            id = 1,
            timestampMs = 1_700_000_000_000,
            peerName = "Living Room PC",
            kind = ActivityKind.FILE_RECEIVED,
            summary = "holiday-video.mp4",
            detail = "1.4 GB",
            locations = listOf("/storage/emulated/0/Download/Dropline/holiday-video.mp4"),
        ),
        ActivityItem(
            id = 2,
            timestampMs = 1_699_999_000_000,
            peerName = "Work Laptop",
            kind = ActivityKind.FILE_SENT,
            summary = "12 files",
            detail = "38.2 MB",
        ),
        ActivityItem(
            id = 3,
            timestampMs = 1_699_998_000_000,
            peerName = "Work Laptop",
            kind = ActivityKind.NOTE_RECEIVED,
            summary = "See you at 6",
            detail = "Note",
        ),
    )
}

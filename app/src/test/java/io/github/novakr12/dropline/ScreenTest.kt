package io.github.novakr12.dropline

import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.DialogInterface
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.PersistableBundle
import android.provider.DocumentsContract
import android.text.SpannableString
import android.text.SpannedString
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
import io.github.novakr12.dropline.core.OutgoingFile
import io.github.novakr12.dropline.core.PendingKind
import io.github.novakr12.dropline.core.PeerEndpoint
import io.github.novakr12.dropline.core.PeerStorage
import io.github.novakr12.dropline.core.TransferDirection
import io.github.novakr12.dropline.core.TransferProgress
import io.github.novakr12.dropline.core.nsdName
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
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowPowerManager
import org.robolectric.shadows.ShadowToast
import java.io.ByteArrayInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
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
    fun switchesAreSavedAtOnceWithoutTheTypedNameAndPort() {
        val screen = openWithLatest(BuildConfig.VERSION_NAME)
        assertFalse(File(app.filesDir, "config.json").exists())
        val before = app.engine.config.value
        screen.view<EditText>(R.id.settingName).setText("Half")
        screen.view<EditText>(R.id.settingPort).setText("1")
        val autoAccept = screen.view<CheckBox>(R.id.checkAutoAccept)
        autoAccept.performClick()
        assertEquals(before.copy(autoAcceptPaired = false), PeerStorage(app.filesDir).loadConfig(""))
        screen.view<CheckBox>(R.id.checkBackground).performClick()
        assertEquals(
            before.copy(autoAcceptPaired = false, receiveInBackground = false),
            PeerStorage(app.filesDir).loadConfig(""),
        )
        screen.view<CheckBox>(R.id.checkUpdates).performClick()
        assertEquals(
            before.copy(autoAcceptPaired = false, receiveInBackground = false, checkForUpdates = false),
            PeerStorage(app.filesDir).loadConfig(""),
        )
        repeat(3) { autoAccept.performClick() }
        assertTrue(PeerStorage(app.filesDir).loadConfig("").autoAcceptPaired)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(screen.view<View>(R.id.toastBar).isShown)
        screen.finish()
    }

    @Test
    fun backgroundSwitchStopsAndStartsTheReceiver() {
        val screen = openWithLatest(BuildConfig.VERSION_NAME)
        app.onReceiverServiceRunning()
        shadowOf(app).clearStartedServices()
        val bgCheck = screen.view<CheckBox>(R.id.checkBackground)
        bgCheck.performClick()
        assertEquals(DroplineService::class.java.name, shadowOf(app).nextStoppedService.component?.className)
        assertEquals(null, shadowOf(app).nextStartedService)
        bgCheck.performClick()
        assertEquals(DroplineService::class.java.name, shadowOf(app).nextStartedService.component?.className)
        screen.finish()
    }

    @Test
    fun reopeningTheScreenKeepsTheCurrentSwitches() {
        File(app.filesDir, "update-check").writeText(BuildConfig.VERSION_NAME)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        controller.get().view<EditText>(R.id.settingName).setText("Half")
        val state = Bundle()
        controller.saveInstanceState(state).pause().stop().destroy()
        val changed = app.engine.config.value.copy(
            autoAcceptPaired = false,
            receiveInBackground = false,
            checkForUpdates = false,
        )
        app.engine.updateConfig(changed)
        val screen = Robolectric.buildActivity(MainActivity::class.java).setup(state).get()
        assertEquals("Half", screen.view<EditText>(R.id.settingName).shown())
        assertFalse(screen.view<CheckBox>(R.id.checkAutoAccept).isChecked)
        assertFalse(screen.view<CheckBox>(R.id.checkBackground).isChecked)
        assertFalse(screen.view<CheckBox>(R.id.checkUpdates).isChecked)
        assertEquals(changed, app.engine.config.value)
        screen.finish()
    }

    @Test
    fun theScreenComesBackAsItWasAfterARotation() {
        pairedComputer("Laptop")
        pairedComputer("PC")
        runBlocking { app.engine.probeTrustedPeers() }
        assertEquals(2, app.engine.peers.value.count { it.online })
        File(app.filesDir, "update-check").writeText(BuildConfig.VERSION_NAME)

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val screen = controller.get()
        val label = screen.view<TextView>(R.id.sendTargetLabel)
        waitFor("first device picked") { label.shown() == "Send to Laptop" }

        val peers = screen.view<RecyclerView>(R.id.peersRecycler)
        peers.waitForRows(2)
        (0 until peers.childCount)
            .map(peers::getChildAt)
            .first { it.findViewById<TextView>(R.id.peerName).shown() == "PC" }
            .findViewById<View>(R.id.peerCard)
            .performClick()
        waitFor("picked device") { label.shown() == "Send to PC" }
        screen.view<View>(R.id.navActivity).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(screen.view<View>(R.id.tabActivity).isShown)

        val recreated = controller.recreate().get()
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse(recreated.isFinishing)
        assertTrue(recreated.view<View>(R.id.tabActivity).isShown)
        assertFalse(recreated.view<View>(R.id.tabDevices).isShown)
        waitFor("picked device") { recreated.view<TextView>(R.id.sendTargetLabel).shown() == "Send to PC" }
        recreated.finish()
    }

    @Test
    fun unpairingAsksFirst() {
        val computer = pairedComputer("PC")
        val list = File(app.filesDir, "photo-backup-${computer.fingerprint.lowercase()}.txt")
        val screen = openWithLatest(BuildConfig.VERSION_NAME)
        val peers = screen.view<RecyclerView>(R.id.peersRecycler)
        peers.waitForRows(1)

        fun askToUnpair(): AlertDialog {
            peers.getChildAt(0).findViewById<View>(R.id.peerAction2).performClick()
            return openDialog()
        }

        val first = askToUnpair()
        assertEquals("Unpair PC?", first.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.shown())
        val message = first.findViewById<TextView>(android.R.id.message)
        assertTrue(message == null || message.text.isEmpty())
        first.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, app.engine.trustedPeersSnapshot().size)

        list.writeText("a.jpg\n")
        val second = askToUnpair()
        assertEquals(
            "This also erases the list of photos already backed up to it.",
            second.findViewById<TextView>(android.R.id.message)?.shown(),
        )
        second.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, app.engine.trustedPeersSnapshot().size)
        assertTrue(list.exists())

        val third = askToUnpair()
        third.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        waitFor("unpairing") { app.engine.trustedPeersSnapshot().isEmpty() }
        assertFalse(list.exists())
        screen.finish()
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
    fun cancelStopsAFileThatIsBeingShared() {
        val computer = pairedComputer("PC")
        val asking = computer.engine.config.value.copy(autoAcceptPaired = false)
        computer.engine.updateConfig(asking)

        val window = shareFile("staying.txt")
        waitFor("offer") { computer.engine.pending.value.size == 1 }
        val night = Configuration(app.resources.configuration)
        night.uiMode = Configuration.UI_MODE_TYPE_NORMAL or Configuration.UI_MODE_NIGHT_YES
        val staying = window.configurationChange(night).get()
        staying.view<View>(R.id.btnShareClose).performClick()
        waitFor("stop") { staying.view<TextView>(R.id.shareTitle).shown() == "Stopped" }
        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
        assertTrue(staying.isFinishing)
        assertEquals(null, app.engine.transfer.value)

        val reading = CountDownLatch(1)
        val screenClosed = CountDownLatch(1)
        val leaving = shareFile("leaving.txt") {
            reading.countDown()
            check(screenClosed.await(30, TimeUnit.SECONDS))
        }
        waitFor("file to be opened") { reading.count == 0L }
        leaving.get().view<View>(R.id.btnShareClose).performClick()
        leaving.pause().stop().destroy()
        screenClosed.countDown()
        waitFor("released wake lock") { !ShadowPowerManager.getLatestWakeLock().isHeld }
        assertEquals(null, app.engine.transfer.value)

        waitFor("cancelled offer removed") { computer.engine.pending.value.isEmpty() }
        computer.engine.updateConfig(asking.copy(autoAcceptPaired = true))
        val next = shareFile("next.txt").get()
        waitFor("sent file") { next.view<TextView>(R.id.shareTitle).shown() == "Sent" }
        assertEquals(listOf("next.txt"), computer.downloads.list()!!.toList())
        val notifications = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications
        val texts = notifications.map { it.extras.getCharSequence(Notification.EXTRA_TEXT).toString() }
        assertEquals(listOf("Paired with PC"), texts.filter { "Sent" in it || "Stopped" in it || "Paired" in it })
    }

    @Test
    fun cancelStopsSharedTextButNotWhenItWasAlreadySent() {
        val computer = pairedComputer("PC")
        val sent = share("buy milk")
        waitFor("sent note") { sent.view<TextView>(R.id.shareTitle).shown() == "Note sent" }
        sent.view<View>(R.id.btnShareClose).performClick()
        assertTrue(sent.isFinishing)
        assertEquals("Note sent", sent.view<TextView>(R.id.shareTitle).shown())

        val port = computer.engine.listeningPort
        computer.engine.stop()
        whenPortIsFree { ServerSocket(port, 50, InetAddress.getByName("127.0.0.1")) }.use {
            val stopped = share("call mum")
            stopped.view<View>(R.id.btnShareClose).performClick()
            waitFor("stop") { stopped.view<TextView>(R.id.shareTitle).shown() == "Stopped" }
            shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
            assertTrue(stopped.isFinishing)
        }
        assertEquals(listOf("buy milk"), computer.notes.toList())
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

        title.text = ""
        recycler.getChildAt(0).performClick()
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

    @Test
    fun saveToOnlyAppearsForIncomingFiles() {
        val computer = pairedComputer("PC")
        app.engine.updateConfig(app.engine.config.value.copy(autoAcceptPaired = false))
        val screen = openWithLatest(BuildConfig.VERSION_NAME)
        val saveTo = screen.view<View>(R.id.btnSaveTo)
        assertFalse(saveTo.isShown)

        val sending = CoroutineScope(Dispatchers.IO).async {
            runCatching {
                computer.engine.sendFiles(
                    app.engine.identity.fingerprint,
                    listOf(OutgoingFile("notes.txt") { "x".byteInputStream() }),
                )
            }
        }
        waitFor("file offer") { app.engine.pending.value.any { it.kind is PendingKind.FileOffer } }
        waitFor("save to") { saveTo.isShown }

        // Backing out of the folder picker keeps the banner and the other choices.
        saveTo.performClick()
        val picker = shadowOf(screen).nextStartedActivityForResult.intent
        shadowOf(screen).receiveResult(picker, Activity.RESULT_CANCELED, null)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(saveTo.isShown)
        assertTrue(screen.view<View>(R.id.pendingBanner).isShown)

        screen.view<View>(R.id.btnDecline).performClick()
        waitFor("offer declined") { app.engine.pending.value.isEmpty() }
        runBlocking { sending.await() }

        val laptop = TestDevice("Laptop").also { computers += it }
        laptop.engine.start()
        val pairing = CoroutineScope(Dispatchers.IO).async {
            runCatching { laptop.engine.pairTarget("127.0.0.1:${app.engine.listeningPort}") }
        }
        waitFor("pair request") { app.engine.pending.value.any { it.kind is PendingKind.Pair } }
        waitFor("pair request shown") {
            screen.view<TextView>(R.id.pendingDetail).shown().startsWith("Pair request")
        }
        assertFalse(saveTo.isShown)

        screen.view<View>(R.id.btnDecline).performClick()
        waitFor("no requests") { app.engine.pending.value.isEmpty() }
        runBlocking { pairing.await() }
        screen.finish()
    }

    @Test
    fun aFolderPickedAfterTheRequestExpiredSaysSo() {
        val computer = pairedComputer("PC")
        app.engine.updateConfig(app.engine.config.value.copy(autoAcceptPaired = false))
        val screen = openWithLatest(BuildConfig.VERSION_NAME)
        val sending = CoroutineScope(Dispatchers.IO).async {
            runCatching {
                val file = OutgoingFile("notes.txt") { "x".byteInputStream() }
                computer.engine.sendFiles(app.engine.identity.fingerprint, listOf(file))
            }
        }
        val saveTo = screen.view<View>(R.id.btnSaveTo)
        waitFor("save to") { saveTo.isShown }
        saveTo.performClick()
        val picker = shadowOf(screen).nextStartedActivityForResult.intent
        app.engine.respondRequest(app.engine.pending.value.single().id, false)
        runBlocking { sending.await() }

        val folder = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADocuments")
        shadowOf(screen).receiveResult(picker, Activity.RESULT_OK, Intent().setData(folder))

        val toast = screen.view<TextView>(R.id.toastBar)
        waitFor("expired message") { toast.isShown && "expired" in toast.shown() }
        screen.finish()
    }

    @Test
    fun aRestartedAppKeepsUnreadNotifications() {
        app.onNote("PC", "first")
        val restarted = DroplineApp()
        ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
            .apply { isAccessible = true }
            .invoke(restarted, app.baseContext)
        restarted.onNote("PC", "second")

        val shown = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications
            .map { it.extras.getCharSequence(Notification.EXTRA_TEXT).toString() }
        assertEquals(setOf("first", "second"), shown.toSet())
    }

    @Test
    fun aVeryLongDeviceNameDoesNotStopDiscovery() {
        app.engine.updateConfig(app.engine.config.value.copy(deviceName = "手".repeat(200)))
        app.nsd.restart()
        assertEquals("手".repeat(83), nsdName("手".repeat(200)))
    }

    @Test
    fun openFolderShowsTheFolderTheFilesWereSavedIn() {
        val storage = "com.android.externalstorage.documents"
        val saved = "content://$storage/tree/primary%3ADocuments%2FWork/document/primary%3ADocuments%2FWork%2Fa.txt"
        val folders = mapOf(
            saved to "primary:Documents/Work",
            "content://media/external/downloads/7" to "primary:Download/Dropline",
            "/storage/emulated/0/Download/Dropline/a.txt" to "primary:Download/Dropline",
        )
        for ((location, folder) in folders) {
            app.onFileReceived("PC", "a.txt", listOf(location))
            val posted = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications.last()
            val action = posted.actions.single { it.title == "Open Folder" }.actionIntent
            val screen = Robolectric.buildActivity(OpenReceivedActivity::class.java, shadowOf(action).savedIntent)
                .create().get()
            val show = shadowOf(screen).nextStartedActivity
            assertEquals(DocumentsContract.buildDocumentUri(storage, folder), show.data)
            // Android refuses to start other file managers when asked to pass on access we do not hold.
            assertEquals(0, show.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    @Test
    fun aFailedReceiveIsReportedWhileTheCardShowsAnotherTransfer() {
        app.windowVisible = true
        val failed = transfer(2, 1, finished = true).copy(transferId = "b", peerName = "Laptop", error = "disk full")
        app.engine.publishTransfer(failed)
        app.onReceiveFailed("Laptop", "disk full")
        assertEquals(emptyList<DroplineApp.PendingUiEvent>(), app.uiEvents.value)

        app.engine.publishTransfer(transfer(2, 1))
        app.engine.publishTransfer(failed)
        app.onReceiveFailed("Laptop", "disk full")
        assertEquals(
            listOf(DroplineApp.UiEvent.Toast("Couldn't receive from Laptop: disk full", true)),
            app.uiEvents.value.map { it.event },
        )
    }

    @Test
    fun rotatingDuringPairingAndNoteSendKeepsThemRunning() {
        val computer = TestDevice("PC").also { computers += it }
        computer.engine.start()
        File(app.filesDir, "update-check").writeText(BuildConfig.VERSION_NAME)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val screen = controller.get()
        screen.view<EditText>(R.id.manualPairInput).setText("127.0.0.1:${computer.engine.listeningPort}")
        screen.view<View>(R.id.btnManualPair).performClick()
        waitFor("pair request on computer") { computer.engine.pending.value.isNotEmpty() }

        // Rotate while waiting for approval and SAS confirmation.
        val rotated = controller.recreate().get()
        computer.engine.respondRequest(computer.engine.pending.value.first().id, true)
        waitFor("SAS confirmation banner") {
            rotated.view<View>(R.id.pendingBanner).isShown &&
                rotated.view<TextView>(R.id.pendingDetail).shown().contains("SAS")
        }
        rotated.view<EditText>(R.id.manualPairInput).setText("127.0.0.1:1")
        rotated.view<View>(R.id.btnManualPair).performClick()
        waitFor("second address back with a reason") {
            rotated.view<EditText>(R.id.manualPairInput).shown() == "127.0.0.1:1" &&
                rotated.view<TextView>(R.id.toastBar).shown() == "Finish the current pairing first"
        }
        rotated.view<View>(R.id.btnAccept).performClick()
        waitFor("paired after rotation") { app.engine.trustedPeersSnapshot().isNotEmpty() }

        // Now stop the computer and send a note, rotating mid-send so the draft restores in the new activity.
        computer.engine.stop()
        waitFor("selected peer") { rotated.view<TextView>(R.id.sendTargetLabel).shown() == "Send to PC" }
        rotated.view<EditText>(R.id.quickInput).setText("remember milk")
        rotated.view<View>(R.id.btnSendNote).performClick()
        val rotatedAgain = controller.recreate().get()
        waitFor("restored draft") { rotatedAgain.view<EditText>(R.id.quickInput).text.toString() == "remember milk" }
        rotatedAgain.finish()
    }

    @Test
    fun shareScreenSurvivesProviderRefusingNameLookup() {
        pairedComputer("PC")
        val authority = "com.example.refusing"
        val info = android.content.pm.ProviderInfo().apply { this.authority = authority }
        Robolectric.buildContentProvider(RefusingProvider::class.java).create(info)
        val uri = Uri.parse("content://$authority/items/secret.pdf")

        val screen = Robolectric.buildActivity(
            ShareReceiverActivity::class.java,
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uri),
        ).setup().get()

        assertFalse(screen.isFinishing)
        assertEquals("secret.pdf", screen.view<TextView>(R.id.shareSubtitle).shown())
        screen.finish()
    }

    @Test
    fun sharingStyledTextSendsNoteAndLink() {
        val computer = pairedComputer("PC")
        val styledNote: CharSequence = SpannableString("buy milk")
        val styledLink: CharSequence = SpannedString("https://example.com/styled")

        val noteScreen = share(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, styledNote)).get()
        assertFalse(noteScreen.isFinishing)
        waitFor("styled note") { noteScreen.view<TextView>(R.id.shareTitle).shown() == "Note sent" }

        val linkScreen = share(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, styledLink)).get()
        assertFalse(linkScreen.isFinishing)
        waitFor("styled link") { linkScreen.view<TextView>(R.id.shareTitle).shown() == "Link opened" }

        assertEquals(listOf("buy milk"), computer.notes.toList())
        assertEquals(listOf("https://example.com/styled"), computer.links.toList())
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

    private fun share(text: String) = share(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, text)).get()

    private fun shareFile(name: String, onOpen: () -> Unit = {}): ActivityController<ShareReceiverActivity> {
        val uri = Uri.parse("content://files/$name")
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) {
            onOpen()
            name.byteInputStream()
        }
        return share(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uri))
    }

    private fun share(intent: Intent): ActivityController<ShareReceiverActivity> {
        val controller = Robolectric.buildActivity(ShareReceiverActivity::class.java, intent).setup()
        val recycler = controller.get().view<RecyclerView>(R.id.sharePeersRecycler)
        waitFor("peer row") { recycler.childCount == 1 }
        recycler.getChildAt(0).performClick()
        return controller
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

class RefusingProvider : android.content.ContentProvider() {
    override fun onCreate() = true
    override fun query(
        uri: Uri,
        projection: Array<String>?,
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String?,
    ): android.database.Cursor = throw SecurityException("Permission Denial")

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: android.content.ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?) = 0
    override fun update(
        uri: Uri,
        values: android.content.ContentValues?,
        selection: String?,
        selectionArgs: Array<String>?,
    ) = 0
}

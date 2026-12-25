package io.github.novakr12.dropline

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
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
import io.github.novakr12.dropline.ui.ActivityAdapter
import io.github.novakr12.dropline.ui.PeerAdapter
import io.github.novakr12.dropline.ui.PeerRow
import org.junit.After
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
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h740dp-xhdpi")
class ScreenTest {
    private val app get() = RuntimeEnvironment.getApplication() as DroplineApp

    @After
    fun stopReceiving() = app.engine.stop()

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

    private fun openWithLatest(version: String): MainActivity {
        File(app.filesDir, "update-check").writeText(version)
        return Robolectric.buildActivity(MainActivity::class.java).setup().get()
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

    private fun <T : View> MainActivity.view(id: Int): T = findViewById(id)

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

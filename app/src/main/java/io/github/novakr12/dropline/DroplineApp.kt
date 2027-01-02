package io.github.novakr12.dropline

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.LruCache
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import io.github.novakr12.dropline.core.BackupState
import io.github.novakr12.dropline.core.DiscoveredPeer
import io.github.novakr12.dropline.core.DroplineCallbacks
import io.github.novakr12.dropline.core.DroplineEngine
import io.github.novakr12.dropline.core.NsdDiscovery
import io.github.novakr12.dropline.core.OutgoingFile
import io.github.novakr12.dropline.core.PendingKind
import io.github.novakr12.dropline.core.PendingRequest
import io.github.novakr12.dropline.core.PhotoBackup
import io.github.novakr12.dropline.core.ReceivedFileHandle
import io.github.novakr12.dropline.core.StoppedException
import io.github.novakr12.dropline.core.TransferDirection
import io.github.novakr12.dropline.core.TransferProgress
import io.github.novakr12.dropline.core.clipTargets
import io.github.novakr12.dropline.core.previewLine
import io.github.novakr12.dropline.core.removeAbandonedParts
import io.github.novakr12.dropline.core.reserveFile
import io.github.novakr12.dropline.core.shortFingerprint
import io.github.novakr12.dropline.ui.DOWNLOADS_AUTHORITY
import io.github.novakr12.dropline.ui.STORAGE_AUTHORITY
import io.github.novakr12.dropline.ui.resolveDisplayName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class DroplineApp : Application(), DroplineCallbacks {
    sealed class UiEvent {
        data class Toast(val message: String, val isError: Boolean) : UiEvent()
        data class Paired(val peerFp: String, val peerName: String, val sas: String) : UiEvent()
        data class PairFailed(val target: String, val message: String) : UiEvent()
        data class QuickSendFailed(val text: String, val message: String) : UiEvent()
    }

    data class PendingUiEvent(val id: Long, val event: UiEvent)

    lateinit var engine: DroplineEngine
        private set
    lateinit var nsd: NsdDiscovery
        private set
    lateinit var photoBackup: PhotoBackup
        private set
    private var backupJob: Job? = null
    private var backupTargetFp: String? = null
    private var pairJob: Job? = null

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val nextUiEventId = AtomicLong(1)
    private val _uiEvents = MutableStateFlow<List<PendingUiEvent>>(emptyList())
    val uiEvents: StateFlow<List<PendingUiEvent>> = _uiEvents.asStateFlow()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val notifIds by lazy { AtomicInteger(firstFreeNotificationId()) }

    /** Where each received folder is saved (a document ID for "Save to…"), by receive and relative path. */
    private val savedFolders = LruCache<String, String>(1_000)
    private val startupCleanupDone = CountDownLatch(1)
    private var awakeJobs = 0
    private var receiverServiceRunning = false

    @Volatile
    var windowVisible = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        val defaultName = Build.MODEL.ifBlank { "Android" }
        engine = DroplineEngine(
            storageDir = filesDir,
            defaultDeviceName = defaultName,
            callbacks = this,
        )
        nsd = NsdDiscovery(this, engine)
        photoBackup = PhotoBackup(engine, filesDir)
        appScope.launch { engine.pending.collect(::showWaitingRequests) }
        appScope.launch {
            engine.transfer.collect {
                showTransferProgress(it)
                delay(PROGRESS_EVERY_MS)
            }
        }
        appScope.launch {
            photoBackup.state.collect {
                showBackupProgress(it)
                delay(PROGRESS_EVERY_MS)
            }
        }
        appScope.launch {
            try {
                removeAbandonedParts(legacyDownloadDir())
            } finally {
                startupCleanupDone.countDown()
            }
            engine.start()
            nsd.start()
        }
    }

    @Synchronized
    fun startReceiverService() {
        val intent = Intent(this, DroplineService::class.java)
        try {
            ContextCompat.startForegroundService(this, intent)
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun onReceiverServiceRunning() {
        receiverServiceRunning = true
        stopReceiverServiceIfUnused()
    }

    @Synchronized
    fun stopReceiverServiceIfUnused() {
        val needed = awakeJobs > 0 || engine.config.value.receiveInBackground
        if (needed || !receiverServiceRunning) return
        receiverServiceRunning = false
        stopService(Intent(this, DroplineService::class.java))
    }

    fun startPhotoBackup(peerFp: String, everything: Boolean) {
        synchronized(this) {
            if (backupJob?.isCompleted == false) return
            backupTargetFp = peerFp.lowercase(Locale.ROOT)
            backupJob = appScope.launch {
                try {
                    keepAwake("dropline:photo-backup") { stayAwake ->
                        if (everything) photoBackup.forget(peerFp)
                        val result = photoBackup.run(
                            peerFp,
                            findItems = { findPhotos(engine.config.value.deviceName, engine.config.value.photoFolders) },
                            blocked = {
                                stayAwake()
                                if (isOnWifi()) null else "connect to Wi-Fi to continue"
                            },
                        )
                        postNotification("Photo backup", result)
                    }
                } finally {
                    synchronized(this@DroplineApp) {
                        if (backupTargetFp == peerFp.lowercase(Locale.ROOT)) {
                            backupTargetFp = null
                        }
                    }
                }
            }
        }
    }

    /** Unpairs [peerFp], stopping any active backup to it first so its history is not recreated. */
    fun unpairAndForgetBackup(peerFp: String) {
        engine.unpair(peerFp)
        val key = peerFp.lowercase(Locale.ROOT)
        val runningForPeer = synchronized(this) {
            if (backupTargetFp == key) backupJob?.takeIf { !it.isCompleted } else null
        }
        if (runningForPeer == null) {
            photoBackup.forget(peerFp)
        } else {
            runningForPeer.cancel()
            appScope.launch {
                runningForPeer.join()
                photoBackup.forget(peerFp)
            }
        }
    }

    private fun postUiEvent(event: UiEvent) {
        val entry = PendingUiEvent(nextUiEventId.getAndIncrement(), event)
        _uiEvents.update { (it + entry).takeLast(32) }
    }

    fun consumeUiEvent(id: Long) {
        _uiEvents.update { list -> list.filterNot { it.id == id } }
    }

    fun pairWith(target: String, displayName: String? = null, restoreTarget: Boolean = false) {
        synchronized(this) {
            if (pairJob?.isCompleted == false || engine.pairProgress.value != null) {
                postPairFailure(target, "Finish the current pairing first", restoreTarget)
                return
            }
            pairJob = appScope.launch {
                runCatching { engine.pairTarget(target, displayName) }
                    .onSuccess { (peer, sas) ->
                        postUiEvent(UiEvent.Paired(peer.fingerprint, peer.name, sas))
                    }
                    .onFailure { err -> postPairFailure(target, err.message ?: "Pair failed", restoreTarget) }
            }
        }
    }

    private fun postPairFailure(target: String, message: String, restoreTarget: Boolean) =
        postUiEvent(if (restoreTarget) UiEvent.PairFailed(target, message) else UiEvent.Toast(message, true))

    fun sendNote(peerFp: String, text: String) {
        appScope.launch {
            runCatching { engine.sendNote(peerFp, text) }
                .onSuccess { postUiEvent(UiEvent.Toast("Note sent via ${it.label}", false)) }
                .onFailure { postUiEvent(UiEvent.QuickSendFailed(text, it.message ?: "Failed")) }
        }
    }

    fun sendUrl(peerFp: String, validUrl: String, rawInput: String) {
        appScope.launch {
            runCatching { engine.sendUrl(peerFp, validUrl) }
                .onSuccess { postUiEvent(UiEvent.Toast("Link opened via ${it.label}", false)) }
                .onFailure { postUiEvent(UiEvent.QuickSendFailed(rawInput, it.message ?: "Failed")) }
        }
    }

    fun sendClipboard(peerFp: String, text: String) {
        appScope.launch {
            runCatching { engine.sendClipboardText(peerFp, text) }
                .onSuccess { postUiEvent(UiEvent.Toast("Clipboard sent via ${it.label}", false)) }
                .onFailure { postUiEvent(UiEvent.Toast(it.message ?: "Failed", true)) }
        }
    }

    suspend fun sendUris(
        peerFp: String,
        uris: List<Uri>,
        stop: Job = Job(),
        onProgress: ((TransferProgress) -> Unit)? = null,
        senderVisible: () -> Boolean = { windowVisible },
    ): List<String> {
        uris.forEach { uri ->
            runCatching { grantUriPermission(packageName, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
        val sending = appScope.async {
            try {
                keepAwake("dropline:send") { stayAwake ->
                    val files = uris.map { uri ->
                        OutgoingFile(resolveDisplayName(contentResolver, uri), resolveFileSize(contentResolver, uri)) {
                            stayAwake()
                            contentResolver.openInputStream(uri)
                                ?: throw IllegalStateException("Cannot read selected file")
                        }
                    }
                    engine.sendFiles(peerFp, files, stop = stop) { progress ->
                        engine.publishTransfer(progress)
                        onProgress?.invoke(progress)
                    }
                }
            } finally {
                uris.forEach { uri ->
                    runCatching {
                        revokeUriPermission(packageName, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                }
            }
        }
        appScope.launch {
            val result = runCatching { sending.await() }
            if (senderVisible() || result.exceptionOrNull() is StoppedException) return@launch
            val outcome = result.fold({ "Sent ${it.size} file(s)" }, { it.message ?: "Send failed" })
            postNotification("Dropline", outcome)
        }
        return sending.await()
    }

    private suspend fun <T> keepAwake(tag: String, work: suspend (stayAwake: () -> Unit) -> T): T {
        val wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag)
            .apply { setReferenceCounted(false) }
        val stayAwake = { wakeLock.acquire(WAKE_LOCK_MS) }
        synchronized(this) {
            awakeJobs++
            startReceiverService()
        }
        stayAwake()
        try {
            return work(stayAwake)
        } finally {
            wakeLock.release()
            synchronized(this) {
                awakeJobs--
                stopReceiverServiceIfUnused()
            }
        }
    }

    private fun isOnWifi(): Boolean {
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
        val local = network.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            network.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        return local && !network.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
    }

    fun stopPhotoBackup() {
        backupJob?.cancel()
    }

    private fun createNotificationChannels() {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val bg = NotificationChannel(
            CHANNEL_BG,
            getString(R.string.notif_channel_bg),
            NotificationManager.IMPORTANCE_LOW,
        ).apply { setShowBadge(false) }
        val events = NotificationChannel(
            CHANNEL_EVENTS,
            getString(R.string.notif_channel_events),
            NotificationManager.IMPORTANCE_DEFAULT,
        )
        val progress = NotificationChannel(
            CHANNEL_PROGRESS,
            getString(R.string.notif_channel_progress),
            NotificationManager.IMPORTANCE_LOW,
        ).apply { setShowBadge(false) }
        mgr.createNotificationChannel(bg)
        mgr.createNotificationChannel(events)
        mgr.createNotificationChannel(progress)
    }

    private fun legacyDownloadDir() = File(
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
        "Dropline",
    )

    override fun createReceivedFile(
        receiveId: Long,
        index: Int,
        relPath: String,
        customTreeUri: String?,
    ): ReceivedFileHandle {
        val baseName = File(relPath).name.ifBlank { "file-$index" }
        if (customTreeUri != null) return createReceivedFileInTree(customTreeUri, receiveId, relPath, baseName)
        val folder = relPath.substringBeforeLast('/', "")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, baseName)
                put(MediaStore.Downloads.RELATIVE_PATH, DOWNLOADS_PATH + freeFolder(receiveId, folder))
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val insert = { resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) }
            val uri = runCatching(insert).getOrNull()
                ?: run {
                    values.put(MediaStore.Downloads.DISPLAY_NAME, unusedName(baseName))
                    insert()
                }
                ?: throw IllegalStateException("Failed to create download entry for $baseName")
            val out = resolver.openOutputStream(uri)
                ?: throw IllegalStateException("Failed to open output stream for $baseName")
            return object : ReceivedFileHandle {
                override val output: OutputStream = out
                override val location: String = uri.toString()
                override fun commit() {
                    val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                    try {
                        resolver.update(uri, done, null, null)
                    } catch (_: RuntimeException) {
                        done.put(MediaStore.Downloads.DISPLAY_NAME, unusedName(baseName))
                        resolver.update(uri, done, null, null)
                    }
                }

                override fun abort() {
                    try {
                        resolver.delete(uri, null, null)
                    } catch (_: Exception) {
                    }
                }
            }
        } else {
            startupCleanupDone.await(2, TimeUnit.SECONDS)
            val dir = legacyDownloadDir()
            dir.mkdirs()
            val part = File(dir, ".$receiveId-$index.part")
            val out = FileOutputStream(part)
            return object : ReceivedFileHandle {
                override val output: OutputStream = out
                private var target: File? = null
                override val location: String get() = target?.absolutePath.orEmpty()
                override fun commit() {
                    val reserved = reserveFile(File(dir, freeFolder(receiveId, folder)).apply { mkdirs() }, baseName)
                        .also { target = it }
                    if (!part.renameTo(reserved)) {
                        part.copyTo(reserved, overwrite = true)
                        part.delete()
                    }
                }

                override fun abort() {
                    part.delete()
                    target?.delete()
                }
            }
        }
    }

    /** The path to save [folder] under, with names already taken by a file numbered: "notes (1)/". */
    private fun freeFolder(receiveId: Long, folder: String): String {
        var saved = ""
        var key = "$receiveId"
        for (segment in folder.split('/').filter { it.isNotEmpty() }) {
            key += "/$segment"
            val parent = saved
            // Looked up once, so the whole receive lands in the same folder.
            saved = savedFolders.get(key) ?: generateSequence(0) { it + 1 }
                .map { n -> if (n == 0) segment else "$segment ($n)" }
                .first { !isSavedFile(parent, it) }
                .let { "$parent$it/" }
                .also { savedFolders.put(key, it) }
        }
        return saved
    }

    private fun isSavedFile(folder: String, name: String): Boolean {
        if (File(legacyDownloadDir(), folder + name).isFile) return true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        // Android 10 hides the path itself; folders are listed here too, but without a type.
        return contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Downloads._ID),
            "${MediaStore.Downloads.RELATIVE_PATH} = ? AND ${MediaStore.Downloads.DISPLAY_NAME} = ? " +
                "AND ${MediaStore.Downloads.MIME_TYPE} IS NOT NULL",
            arrayOf(DOWNLOADS_PATH + folder, name),
            null,
        )?.use { it.count > 0 } ?: false
    }

    /**
     * Writes one received file into the folder the user picked with "Save to…", recreating the
     * sender's relative folders inside that SAF tree. The provider picks the final document name,
     * so [ReceivedFileHandle.location] reports the document that was created.
     */
    private fun createReceivedFileInTree(
        customTreeUri: String,
        receiveId: Long,
        relPath: String,
        baseName: String,
    ): ReceivedFileHandle {
        val tree = Uri.parse(customTreeUri)
        var dirDocId = DocumentsContract.getTreeDocumentId(tree)
        val parts = relPath.split('/').filter { it.isNotEmpty() }
        var folder = "$receiveId"
        for (segment in parts.dropLast(1)) {
            folder += "/$segment"
            // The provider may have stored the folder under another name, so it is looked up only once.
            dirDocId = savedFolders.get(folder)
                ?: findOrCreateSubdir(tree, dirDocId, segment).also { savedFolders.put(folder, it) }
        }
        val ext = baseName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val mime = if (ext.isNotEmpty()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        } else {
            "application/octet-stream"
        }
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(tree, dirDocId)
        // Phone storage takes the type from the final name; cloud storage may keep the one given here.
        val docMime = if (tree.authority == STORAGE_AUTHORITY) "application/octet-stream" else mime
        val createDoc = { suffix: String ->
            val create = { name: String ->
                DocumentsContract.createDocument(contentResolver, parentUri, docMime, name + suffix)
            }
            runCatching { create(baseName) }.getOrNull()
                ?: create(unusedName(baseName))
                ?: throw IllegalStateException("Failed to create $baseName in chosen folder")
        }
        var usePart = tree.authority == STORAGE_AUTHORITY || tree.authority == DOWNLOADS_AUTHORITY
        var docUri = createDoc(if (usePart) ".part" else "")
        if (usePart && !canRename(docUri)) {
            usePart = false
            runCatching { DocumentsContract.deleteDocument(contentResolver, docUri) }
            docUri = createDoc("")
        }
        val out = contentResolver.openOutputStream(docUri)
            ?: throw IllegalStateException("Failed to open output stream for $baseName")
        return object : ReceivedFileHandle {
            override val output: OutputStream = out
            override val location: String get() = docUri.toString()
            override fun commit() {
                if (!usePart) return
                val rename = { name: String -> DocumentsContract.renameDocument(contentResolver, docUri, name) }
                docUri = runCatching { rename(baseName) }.getOrNull()
                    ?: rename(unusedName(baseName))
                    ?: throw IllegalStateException("Failed to save $baseName in chosen folder")
            }

            override fun abort() {
                runCatching { DocumentsContract.deleteDocument(contentResolver, docUri) }
            }
        }
    }

    private fun canRename(document: Uri): Boolean = runCatching {
        contentResolver.query(document, arrayOf(DocumentsContract.Document.COLUMN_FLAGS), null, null)?.use {
            val flags = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_FLAGS)
            it.moveToFirst() && it.getInt(flags) and DocumentsContract.Document.FLAG_SUPPORTS_RENAME != 0
        }
    }.getOrNull() ?: false

    /** The document ID of the child folder [name] under [dirDocId], creating it when missing. */
    private fun findOrCreateSubdir(tree: Uri, dirDocId: String, name: String): String {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, dirDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        val folders = mutableListOf<Pair<String, String>>()
        contentResolver.query(children, projection, null, null)?.use { cursor ->
            val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            if (idCol < 0 || nameCol < 0 || mimeCol < 0) return@use
            while (cursor.moveToNext()) {
                val isFolder = cursor.getString(mimeCol) == DocumentsContract.Document.MIME_TYPE_DIR
                if (isFolder) folders += cursor.getString(nameCol).orEmpty() to cursor.getString(idCol)
            }
        }
        val storedName = name.replace(UNSAFE_NAME_CHARS, "_")
        val existing = folders.firstOrNull { it.first == name }
            ?: folders.firstOrNull { it.first.equals(storedName, ignoreCase = true) }
        if (existing != null) return existing.second
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(tree, dirDocId)
        val created = DocumentsContract.createDocument(
            contentResolver,
            parentUri,
            DocumentsContract.Document.MIME_TYPE_DIR,
            name,
        ) ?: throw IllegalStateException("Failed to create folder $name in chosen folder")
        return DocumentsContract.getDocumentId(created)
    }

    override fun onClipboardText(peerName: String, text: String) {
        mainHandler.post {
            try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Dropline", text))
            } catch (_: Exception) {
            }
            val preview = previewLine(text, 80)
            postNotification("Clipboard from $peerName", preview, copyText = text, forcedId = CLIPBOARD_NOTIF_ID)
        }
    }

    override fun onOpenUrl(peerName: String, url: String) {
        val id = notifIds.getAndIncrement()
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val pi = PendingIntent.getActivity(
            this,
            id,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        postNotification("Link from $peerName", url, pendingIntent = pi, copyText = url, forcedId = id)
    }

    override fun onNote(peerName: String, text: String) {
        postNotification("Note from $peerName", text, copyText = text)
    }

    override fun onFileReceived(peerName: String, summary: String, locations: List<String>) {
        val id = notifIds.getAndIncrement()
        val actions = buildList {
            if (locations.size == 1) add("Open" to openReceivedIntent(id + 20_000, locations.first()))
            if (locations.isNotEmpty()) add("Open Folder" to openReceivedIntent(id + 30_000, locations.first(), showFolder = true))
        }
        postNotification(
            "From $peerName",
            summary,
            pendingIntent = openAppIntent(id),
            forcedId = id,
            actions = actions,
        )
    }

    private fun openReceivedIntent(requestCode: Int, location: String, showFolder: Boolean = false): PendingIntent {
        val intent = Intent(this, OpenReceivedActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(OpenReceivedActivity.EXTRA_LOCATION, location)
            putExtra(OpenReceivedActivity.EXTRA_SHOW_FOLDER, showFolder)
        }
        return PendingIntent.getActivity(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun openAppIntent(id: Int): PendingIntent {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        return PendingIntent.getActivity(
            this,
            id,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    override fun onReceiveFailed(peerName: String, reason: String) {
        val shown = engine.transfer.value
        if (!windowVisible) {
            postNotification("Couldn't receive from $peerName", reason)
        } else if (shown?.peerName != peerName || shown.error != reason) {
            // The card shows another transfer, so this failure would go unseen.
            postUiEvent(UiEvent.Toast("Couldn't receive from $peerName: $reason", true))
        }
    }

    override fun onPaired(peerName: String) {
        postNotification("Dropline", "Paired with $peerName")
    }

    private fun showWaitingRequests(requests: List<PendingRequest>) {
        val request = requests.lastOrNull()
        if (request == null) {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(REQUEST_NOTIF_ID)
        } else if (!windowVisible) {
            val wants = if (request.kind is PendingKind.FileOffer) "wants to send you files" else "wants to pair"
            postNotification(
                "Dropline",
                "${request.peerName} $wants",
                pendingIntent = openAppIntent(REQUEST_NOTIF_ID),
                forcedId = REQUEST_NOTIF_ID,
            )
        }
    }

    fun sendClipboardFrom(activity: AppCompatActivity, text: String) {
        activity.lifecycleScope.launch {
            val paired = engine.peers.value.filter { it.paired }
            if (paired.size > 1 && paired.count { it.online } < 2) {
                val check = appScope.launch { engine.probeTrustedPeers() }
                withTimeoutOrNull(ONLINE_CHECK_MS) { check.join() }
            }
            chooseClipTarget(activity, text)
        }
    }

    private fun chooseClipTarget(activity: AppCompatActivity, text: String) {
        val targets = clipTargets(engine.peers.value)
        if (targets.size > 1) {
            val names = targets.map { peer ->
                val sameName = targets.count { it.name == peer.name } > 1
                if (sameName) "${peer.name} (${shortFingerprint(peer.fingerprint)})" else peer.name
            }
            AlertDialog.Builder(activity)
                .setTitle("Send clipboard to")
                .setItems(names.toTypedArray()) { _, index -> pushClipboard(targets[index], text) }
                .setNegativeButton("Cancel", null)
                .setOnDismissListener { activity.finish() }
                .show()
            return
        }
        val peer = targets.firstOrNull()
        if (peer == null) {
            Toast.makeText(this, "No paired Dropline device", Toast.LENGTH_SHORT).show()
        } else {
            pushClipboard(peer, text)
        }
        activity.finish()
    }

    private fun pushClipboard(peer: DiscoveredPeer, text: String) {
        appScope.launch {
            runCatching { engine.sendClipboardText(peer.fingerprint, text) }
                .onSuccess { link ->
                    mainHandler.post {
                        Toast.makeText(
                            this@DroplineApp,
                            "Sent clipboard to ${peer.name} (${link.label})",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
                .onFailure { err ->
                    mainHandler.post {
                        Toast.makeText(
                            this@DroplineApp,
                            err.message ?: "Failed to send clipboard",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
        }
    }

    private fun showTransferProgress(progress: TransferProgress?) {
        if (progress == null || progress.finished) {
            cancelProgress(TRANSFER_NOTIF_ID)
            return
        }
        val title = if (progress.direction == TransferDirection.SEND) {
            "Sending to ${progress.peerName}"
        } else {
            "Receiving from ${progress.peerName}"
        }
        val max = if (progress.bytesTotal > 0L) 100 else 0
        val percent = if (max == 0) 0 else (progress.fraction * 100).toInt().coerceIn(0, 100)
        val text = if (progress.currentFile == "Preparing…") {
            "Preparing…"
        } else {
            "${progress.fileLabel} · $percent%"
        }
        showProgress(TRANSFER_NOTIF_ID, title, text, percent, max)
    }

    private fun showBackupProgress(state: BackupState?) {
        if (state == null || !state.running) {
            cancelProgress(BACKUP_NOTIF_ID)
            return
        }
        val percent = (state.fraction * 100).toInt()
        if (state.batch == null) {
            showProgress(BACKUP_NOTIF_ID, "Backing up photos", state.message, 0, 0)
        } else {
            showProgress(BACKUP_NOTIF_ID, "Backing up photos", "${state.message} · $percent%", percent, 100)
        }
    }

    private fun showProgress(id: Int, title: String, text: String, value: Int, max: Int) {
        val notification = NotificationCompat.Builder(this, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(openAppIntent(id))
            .setProgress(max, value, max == 0)
            .build()
        try {
            val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            mgr.notify(id, notification)
        } catch (_: SecurityException) {
        }
    }

    private fun cancelProgress(id: Int) {
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(id)
    }

    /** Notifications outlive the process, so a new one must not reuse the number of one still showing. */
    private fun firstFreeNotificationId(): Int {
        val shown = (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).activeNotifications
        // Android adds a tagged group summary of its own with the highest possible number.
        return maxOf(FIRST_NOTIF_ID, (shown.filter { it.tag == null }.maxOfOrNull { it.id } ?: 0) + 1)
    }

    private fun postNotification(
        title: String,
        body: String,
        pendingIntent: PendingIntent? = null,
        copyText: String? = null,
        forcedId: Int? = null,
        actions: List<Pair<String, PendingIntent>> = emptyList(),
    ) {
        val id = forcedId ?: notifIds.getAndIncrement()
        val builder = NotificationCompat.Builder(this, CHANNEL_EVENTS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
        if (pendingIntent != null) builder.setContentIntent(pendingIntent)
        if (!copyText.isNullOrEmpty() && copyText.length <= MAX_COPY_ACTION_CHARS) {
            val copyIntent = Intent(this, CopyActionReceiver::class.java)
                .putExtra(CopyActionReceiver.EXTRA_TEXT, copyText)
            val copyPi = PendingIntent.getBroadcast(
                this,
                id + 10_000,
                copyIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(0, "Copy", copyPi)
        }
        for ((label, intent) in actions) builder.addAction(0, label, intent)
        try {
            val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            mgr.notify(id, builder.build())
        } catch (_: SecurityException) {
        }
    }

    companion object {
        private val DOWNLOADS_PATH = "${Environment.DIRECTORY_DOWNLOADS}/Dropline/"
        private const val WAKE_LOCK_MS = 30 * 60_000L
        private const val ONLINE_CHECK_MS = 1_000L
        private const val REQUEST_NOTIF_ID = 2
        private const val CLIPBOARD_NOTIF_ID = 3
        private const val TRANSFER_NOTIF_ID = 4
        private const val BACKUP_NOTIF_ID = 5
        private const val FIRST_NOTIF_ID = 100
        private const val PROGRESS_EVERY_MS = 500L
        private const val MAX_COPY_ACTION_CHARS = 100_000
        const val CHANNEL_BG = "dropline_bg"
        const val CHANNEL_EVENTS = "dropline_events"
        const val CHANNEL_PROGRESS = "dropline_progress"
    }
}

private val uniqueNameSeq = AtomicLong(1)

/** Android gives up after about 32 files called "name (n)". */
private fun unusedName(name: String): String {
    val file = File(name)
    val ext = file.extension
    val suffix = " (${System.currentTimeMillis()}-${uniqueNameSeq.getAndIncrement()})"
    return if (ext.isEmpty()) name + suffix else file.nameWithoutExtension + suffix + ".$ext"
}

/**
 * The size of the content behind [uri], or `null` when the provider does not know it. Knowing it
 * lets the engine stream the file once and hash it on the way instead of reading it twice.
 */
internal fun resolveFileSize(resolver: ContentResolver, uri: Uri): Long? {
    runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (idx >= 0 && !cursor.isNull(idx)) {
                    val size = cursor.getLong(idx)
                    if (size > 0L) return size
                }
            }
        }
    }
    return null
}

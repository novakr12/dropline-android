package io.github.novakr12.dropline

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.github.novakr12.dropline.core.BackupState
import io.github.novakr12.dropline.core.CAMERA_FOLDER
import io.github.novakr12.dropline.core.DOWNLOADS_URL
import io.github.novakr12.dropline.core.DiscoveredPeer
import io.github.novakr12.dropline.core.OsKind
import io.github.novakr12.dropline.core.PairingInfo
import io.github.novakr12.dropline.core.PendingKind
import io.github.novakr12.dropline.core.TransferProgress
import io.github.novakr12.dropline.core.choosePeer
import io.github.novakr12.dropline.core.dailyUpdateCheck
import io.github.novakr12.dropline.core.detectNetworkIps
import io.github.novakr12.dropline.core.fetchLatestRelease
import io.github.novakr12.dropline.core.formatBytes
import io.github.novakr12.dropline.core.newerRelease
import io.github.novakr12.dropline.core.shortFingerprint
import io.github.novakr12.dropline.core.validateOpenUrl
import io.github.novakr12.dropline.ui.ActivityAdapter
import io.github.novakr12.dropline.ui.PeerAdapter
import io.github.novakr12.dropline.ui.TransferCardController
import io.github.novakr12.dropline.ui.generateQrBitmap
import io.github.novakr12.dropline.ui.openReceivedFile
import io.github.novakr12.dropline.ui.openReceivedFolder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : AppCompatActivity() {
    private val app get() = application as DroplineApp
    private val engine get() = app.engine

    private var selectedFp: String? = null
    private var selectedByUser = false
    private var currentPeers: List<DiscoveredPeer> = emptyList()
    private var currentTab = 0
    private var backupFp: String? = null
    private var backupEverything = false
    private var lastQrUri: String? = null
    private var lastQrBitmap: Bitmap? = null

    /** The request whose "Save to…" folder picker is currently open, if any. */
    private var pendingSaveRequestId: Long? = null

    private lateinit var peerAdapter: PeerAdapter
    private lateinit var activityAdapter: ActivityAdapter

    private lateinit var headerSubtitle: TextView
    private lateinit var networkBadge: TextView
    private lateinit var pendingBanner: View
    private lateinit var pendingTitle: TextView
    private lateinit var pendingDetail: TextView
    private lateinit var btnAccept: View
    private lateinit var btnDecline: View
    private lateinit var btnSaveTo: View
    private lateinit var outgoingPairBanner: View
    private lateinit var outgoingPairTitle: TextView
    private lateinit var outgoingPairDetail: TextView
    private lateinit var outgoingPairSas: TextView
    private lateinit var btnManualPair: TextView
    private lateinit var emptyPeers: View
    private lateinit var emptyActivity: View
    private lateinit var sendTargetLabel: TextView
    private lateinit var transferCardController: TransferCardController
    private lateinit var localFpText: TextView
    private lateinit var localIpsText: TextView
    private lateinit var localQrImage: ImageView
    private lateinit var toastBar: TextView
    private lateinit var btnBackup: TextView
    private lateinit var btnPhotoFolders: TextView
    private lateinit var btnBackupAgain: View
    private lateinit var backupStatus: TextView
    private lateinit var backupBar: ProgressBar
    private lateinit var backupFile: View
    private lateinit var tabDevices: View
    private lateinit var tabActivity: View
    private lateinit var tabPair: View
    private lateinit var navTabs: List<TextView>

    private val pickFilesLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) sendUris(uris)
    }

    private val pickSaveFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        val reqId = pendingSaveRequestId
        pendingSaveRequestId = null
        if (reqId != null && uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
            if (!engine.respondRequestTo(reqId, uri.toString())) {
                showToast("The request expired. Ask the sender to try again.", true)
            }
        }
    }

    private val scanQrLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val raw = res.data?.getStringExtra(QrScannerActivity.EXTRA_QR_RESULT)
        if (!raw.isNullOrBlank()) {
            pairWith(raw)
        }
    }

    private val startPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    private val photoPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { startBackupIfAllowed() }

    private val folderPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (canReadAllPhotos()) {
            showPhotoFolderDialog()
        } else {
            showToast("Allow access to all photos and videos in Android settings", true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)

        selectedFp = savedInstanceState?.getString(STATE_SELECTED_FP)
        selectedByUser = savedInstanceState?.getBoolean(STATE_SELECTED_BY_USER) ?: false
        backupFp = savedInstanceState?.getString(STATE_BACKUP_FP)
        backupEverything = savedInstanceState?.getBoolean(STATE_BACKUP_EVERYTHING) ?: false
        currentTab = savedInstanceState?.getInt(STATE_CURRENT_TAB, 0) ?: 0
        pendingSaveRequestId = savedInstanceState
            ?.takeIf { it.containsKey(STATE_PENDING_SAVE_REQUEST_ID) }
            ?.getLong(STATE_PENDING_SAVE_REQUEST_ID)

        val root = findViewById<View>(R.id.rootContainer)
        val baseLeft = root.paddingLeft
        val baseTop = root.paddingTop
        val baseRight = root.paddingRight
        val baseBottom = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars()
                    or WindowInsetsCompat.Type.displayCutout()
                    or WindowInsetsCompat.Type.ime()
            )
            v.setPadding(
                baseLeft + insets.left,
                baseTop + insets.top,
                baseRight + insets.right,
                baseBottom + insets.bottom,
            )
            windowInsets
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            startPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            startPermLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }

        headerSubtitle = findViewById(R.id.headerSubtitle)
        networkBadge = findViewById(R.id.networkBadge)
        pendingBanner = findViewById(R.id.pendingBanner)
        pendingTitle = findViewById(R.id.pendingTitle)
        pendingDetail = findViewById(R.id.pendingDetail)
        btnAccept = findViewById(R.id.btnAccept)
        btnDecline = findViewById(R.id.btnDecline)
        btnSaveTo = findViewById(R.id.btnSaveTo)
        outgoingPairBanner = findViewById(R.id.outgoingPairBanner)
        outgoingPairTitle = findViewById(R.id.outgoingPairTitle)
        outgoingPairDetail = findViewById(R.id.outgoingPairDetail)
        outgoingPairSas = findViewById(R.id.outgoingPairSas)
        btnManualPair = findViewById(R.id.btnManualPair)
        emptyPeers = findViewById(R.id.emptyPeers)
        emptyActivity = findViewById(R.id.emptyActivity)
        sendTargetLabel = findViewById(R.id.sendTargetLabel)
        transferCardController = TransferCardController(
            root = root,
            onCancel = { id -> engine.cancelTransfer(id) },
            onDismiss = { engine.clearTransfer() },
            onOpenFile = { location -> openReceivedFile(location)?.let { showToast(it, true) } },
            onOpenFolder = { location -> openReceivedFolder(location)?.let { showToast(it, true) } },
        )
        localFpText = findViewById(R.id.localFpText)
        localIpsText = findViewById(R.id.localIpsText)
        localQrImage = findViewById(R.id.localQrImage)
        toastBar = findViewById(R.id.toastBar)
        btnBackup = findViewById(R.id.btnBackup)
        btnPhotoFolders = findViewById(R.id.btnPhotoFolders)
        btnBackupAgain = findViewById(R.id.btnBackupAgain)
        backupStatus = findViewById(R.id.backupStatus)
        backupBar = findViewById(R.id.backupBar)
        backupFile = findViewById(R.id.backupFile)
        tabDevices = findViewById(R.id.tabDevices)
        tabActivity = findViewById(R.id.tabActivity)
        tabPair = findViewById(R.id.tabPair)
        navTabs = listOf(
            findViewById(R.id.navDevices),
            findViewById(R.id.navActivity),
            findViewById(R.id.navPair),
        )

        val peersRecycler = findViewById<RecyclerView>(R.id.peersRecycler)
        val activityRecycler = findViewById<RecyclerView>(R.id.activityRecycler)

        peerAdapter = PeerAdapter(
            onSelect = { peer ->
                selectPeer(peer.fingerprint)
            },
            onClip = { peer -> sendCurrentClipboard(peer.fingerprint) },
            onPair = { peer ->
                val target = peer.primaryHost()
                if (target != null) pairWith(target, peer.name) else showToast("No address for ${peer.name}", true)
            },
            onUnpair = ::confirmUnpair,
        )
        peersRecycler.layoutManager = LinearLayoutManager(this)
        peersRecycler.adapter = peerAdapter

        activityAdapter = ActivityAdapter(
            onCopy = { copyText(it, "Copied") },
            onOpen = { location ->
                openReceivedFile(location)?.let { showToast(it, true) }
            },
            onOpenFolder = { location ->
                openReceivedFolder(location)?.let { showToast(it, true) }
            },
        )
        activityRecycler.layoutManager = LinearLayoutManager(this)
        activityRecycler.adapter = activityAdapter

        findViewById<View>(R.id.btnRefresh).setOnClickListener {
            refreshNetwork()
            showToast("Scanning…", false)
        }
        findViewById<View>(R.id.btnSendFiles).setOnClickListener {
            if (selectedFp == null) {
                showToast("Select a device first", true)
            } else {
                selectedByUser = true
                pickFilesLauncher.launch(arrayOf("*/*"))
            }
        }
        findViewById<View>(R.id.btnSendNote).setOnClickListener {
            val input = findViewById<EditText>(R.id.quickInput)
            val txt = input.text.toString().trim()
            val fp = selectedFp
            if (fp == null) {
                showToast("Select a device first", true)
                return@setOnClickListener
            }
            if (txt.isEmpty()) return@setOnClickListener
            input.setText("")
            app.sendNote(fp, txt)
        }
        findViewById<View>(R.id.btnSendUrl).setOnClickListener {
            val input = findViewById<EditText>(R.id.quickInput)
            val raw = input.text.toString().trim()
            val fp = selectedFp
            if (fp == null) {
                showToast("Select a device first", true)
                return@setOnClickListener
            }
            if (raw.isEmpty()) return@setOnClickListener
            val candidate = if (!raw.contains("://") && raw.none { it.isWhitespace() } && raw.contains('.')) {
                "https://$raw"
            } else {
                raw
            }
            val validUrl = validateOpenUrl(candidate)
            if (validUrl == null) {
                showToast("Enter a valid http:// or https:// URL", true)
                return@setOnClickListener
            }
            input.setText("")
            app.sendUrl(fp, validUrl, raw)
        }

        findViewById<View>(R.id.btnScanQr).setOnClickListener {
            scanQrLauncher.launch(Intent(this, QrScannerActivity::class.java))
        }
        findViewById<View>(R.id.btnManualPair).setOnClickListener {
            val input = findViewById<EditText>(R.id.manualPairInput)
            if (engine.pairProgress.value != null) return@setOnClickListener
            val target = input.text.toString().trim()
            if (target.isEmpty()) return@setOnClickListener
            input.setText("")
            pairWith(target, restoreTarget = true)
        }
        findViewById<View>(R.id.btnCopyUri).setOnClickListener {
            copyText(engine.pairingUri(), "Pairing URI copied")
        }

        btnBackup.setOnClickListener {
            if (app.photoBackup.state.value?.running == true) app.stopPhotoBackup() else chooseBackupComputer(false)
        }
        btnPhotoFolders.setOnClickListener {
            if (canReadAllPhotos()) showPhotoFolderDialog() else folderPermLauncher.launch(photoPermissions)
        }
        btnBackupAgain.setOnClickListener { chooseBackupComputer(true) }
        setUpUpdateCheck()

        val nameInput = findViewById<EditText>(R.id.settingName)
        val portInput = findViewById<EditText>(R.id.settingPort)
        val autoAcceptCheck = findViewById<CheckBox>(R.id.checkAutoAccept)
        val bgCheck = findViewById<CheckBox>(R.id.checkBackground)
        val updatesCheck = findViewById<CheckBox>(R.id.checkUpdates)

        val initialCfg = engine.config.value
        nameInput.setText(initialCfg.deviceName)
        portInput.setText(initialCfg.port.toString())
        autoAcceptCheck.isChecked = initialCfg.autoAcceptPaired
        bgCheck.isChecked = initialCfg.receiveInBackground
        updatesCheck.isChecked = initialCfg.checkForUpdates

        autoAcceptCheck.setOnCheckedChangeListener { _, on ->
            engine.updateConfig(engine.config.value.copy(autoAcceptPaired = on), quiet = true)
        }
        bgCheck.setOnCheckedChangeListener { _, on ->
            engine.updateConfig(engine.config.value.copy(receiveInBackground = on), quiet = true)
            if (on) app.startReceiverService() else app.stopReceiverServiceIfUnused()
        }
        updatesCheck.setOnCheckedChangeListener { _, on ->
            engine.updateConfig(engine.config.value.copy(checkForUpdates = on), quiet = true)
        }

        findViewById<View>(R.id.btnSaveSettings).setOnClickListener {
            val port = portInput.text.toString().trim().toIntOrNull()?.takeIf { it in 1..65535 }
            if (port == null) {
                showToast("Port must be a number from 1 to 65535", true)
                return@setOnClickListener
            }
            val updated = engine.config.value.copy(
                deviceName = nameInput.text.toString().trim().ifBlank { "Android" },
                port = port,
            )
            val nameChanged = engine.updateConfig(updated)
            if (nameChanged) app.nsd.restart()
            updateLocalPairCard()
            headerSubtitle.text = updated.deviceName
        }

        navTabs[0].setOnClickListener { selectTab(0) }
        navTabs[1].setOnClickListener { selectTab(1) }
        navTabs[2].setOnClickListener { selectTab(2) }

        observeEngine()
        updateNetworkUi()
        updateLocalPairCard()
        selectTab(currentTab)
        if (savedInstanceState == null) handleIncomingDeepLink(intent)
    }

    override fun onStart() {
        super.onStart()
        app.windowVisible = true
        if (engine.config.value.receiveInBackground) {
            app.startReceiverService()
        }
        refreshNetwork()
        checkForUpdatesDaily()
    }

    override fun onStop() {
        app.windowVisible = false
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_CURRENT_TAB, currentTab)
        selectedFp?.let { outState.putString(STATE_SELECTED_FP, it) }
        outState.putBoolean(STATE_SELECTED_BY_USER, selectedByUser)
        backupFp?.let { outState.putString(STATE_BACKUP_FP, it) }
        outState.putBoolean(STATE_BACKUP_EVERYTHING, backupEverything)
        pendingSaveRequestId?.let { outState.putLong(STATE_PENDING_SAVE_REQUEST_ID, it) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingDeepLink(intent)
    }

    private fun handleIncomingDeepLink(intent: Intent?) {
        val data = intent?.data?.toString() ?: return
        if (!data.startsWith("dropline://pair?")) return
        val info = runCatching { PairingInfo.fromUri(data) }.getOrElse {
            showToast("Invalid pairing link", true)
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Pair with ${info.name.take(60)}?")
            .setMessage(
                "A link wants to pair this phone with a device at ${info.endpoints().first().host} " +
                    "(${shortFingerprint(info.fingerprint)}). Paired devices can send files and links and " +
                    "change your clipboard. Only continue if you opened this link yourself."
            )
            .setPositiveButton("Pair") { _, _ -> pairWith(data) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun observeEngine() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    engine.peers.collect { list ->
                        currentPeers = list
                        val chosen = choosePeer(list, selectedFp, selectedByUser)
                        selectedByUser = selectedByUser && chosen == selectedFp
                        selectedFp = chosen
                        emptyPeers.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                        peerAdapter.submit(list, selectedFp)
                        updateSelectedUi()
                    }
                }
                launch {
                    engine.activity.collect { list ->
                        emptyActivity.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                        activityAdapter.submit(list)
                    }
                }
                launch {
                    engine.pending.collect { list ->
                        val req = list.firstOrNull()
                        if (req == null) {
                            pendingBanner.visibility = View.GONE
                        } else {
                            pendingBanner.visibility = View.VISIBLE
                            pendingTitle.text = req.peerName
                            pendingDetail.text = when (val k = req.kind) {
                                PendingKind.Pair -> "Pair request · SAS ${req.sasCode}"
                                PendingKind.ConfirmPair -> "Accept only if the other device shows SAS ${req.sasCode}"
                                is PendingKind.FileOffer -> {
                                    val label = if (k.files.size == 1) k.files[0].relPath else "${k.files.size} files"
                                    "$label (${formatBytes(k.totalBytes)})"
                                }
                            }
                            btnAccept.setOnClickListener { engine.respondRequest(req.id, true) }
                            btnDecline.setOnClickListener { engine.respondRequest(req.id, false) }
                            if (req.kind is PendingKind.FileOffer) {
                                btnSaveTo.visibility = View.VISIBLE
                                btnSaveTo.setOnClickListener {
                                    pendingSaveRequestId = req.id
                                    runCatching { pickSaveFolderLauncher.launch(null) }
                                        .onFailure {
                                            pendingSaveRequestId = null
                                            showToast("No folder picker available", true)
                                        }
                                }
                            } else {
                                btnSaveTo.visibility = View.GONE
                                btnSaveTo.setOnClickListener(null)
                            }
                        }
                    }
                }
                launch {
                    engine.pairProgress.collect { prog ->
                        if (prog == null) {
                            outgoingPairBanner.visibility = View.GONE
                            btnManualPair.isEnabled = true
                            btnManualPair.alpha = 1f
                            btnManualPair.text = "Pair"
                        } else {
                            outgoingPairBanner.visibility = View.VISIBLE
                            outgoingPairTitle.text = "Pairing with ${prog.target}"
                            outgoingPairDetail.text = when (prog.stage) {
                                io.github.novakr12.dropline.core.PairStage.CONNECTING -> "Connecting…"
                                io.github.novakr12.dropline.core.PairStage.WAITING_FOR_APPROVAL -> "Waiting for approval on other device"
                            }
                            if (prog.sasCode != null) {
                                outgoingPairSas.visibility = View.VISIBLE
                                outgoingPairSas.text = "SAS ${prog.sasCode}"
                            } else {
                                outgoingPairSas.visibility = View.GONE
                            }
                            btnManualPair.isEnabled = false
                            btnManualPair.alpha = 0.55f
                            btnManualPair.text = "Pairing…"
                        }
                    }
                }
                launch {
                    engine.transfer.collect { prog -> showTransfer(prog) }
                }
                launch {
                    engine.config.collect { cfg ->
                        btnPhotoFolders.text = photoFoldersLabel(cfg.photoFolders)
                    }
                }
                launch {
                    app.photoBackup.state.collect { state -> showBackup(state) }
                }
                launch {
                    engine.notices.collect { msg -> showToast(msg, false) }
                }
            }
        }
        // Collect one-shot UI events in RESUMED so EditText restorations run after onRestoreInstanceState.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                app.uiEvents.collect { pending ->
                    for (item in pending) {
                        app.consumeUiEvent(item.id)
                        when (val event = item.event) {
                            is DroplineApp.UiEvent.Toast -> showToast(event.message, event.isError)
                            is DroplineApp.UiEvent.Paired -> {
                                selectPeer(event.peerFp)
                                showToast("Paired with ${event.peerName} (SAS ${event.sas})", false)
                                selectTab(0)
                            }
                            is DroplineApp.UiEvent.PairFailed -> {
                                val input = findViewById<EditText>(R.id.manualPairInput)
                                if (input.text.isEmpty()) input.setText(event.target)
                                showToast(event.message, true)
                            }
                            is DroplineApp.UiEvent.QuickSendFailed -> {
                                val input = findViewById<EditText>(R.id.quickInput)
                                if (input.text.isEmpty()) input.setText(event.text)
                                showToast(event.message, true)
                            }
                        }
                    }
                }
            }
        }
    }

    internal fun showTransfer(prog: TransferProgress?) = transferCardController.showTransfer(prog)

    internal fun showBackup(state: BackupState?) {
        val running = state?.running == true
        btnBackup.text = if (running) "Stop" else "Back up now"
        btnBackupAgain.visibility = if (running) View.GONE else View.VISIBLE
        btnPhotoFolders.visibility = if (running) View.GONE else View.VISIBLE
        val batch = state?.takeIf { it.running }?.batch
        if (state != null) {
            backupStatus.text = if (batch != null) {
                "Backing up · ${(state.fraction * 100).toInt()}%"
            } else {
                state.message
            }
        }
        backupBar.visibility = if (batch != null) View.VISIBLE else View.GONE
        backupBar.progress = ((state?.fraction ?: 0.0) * 1000).toInt()
        transferCardController.showFileProgress(backupFile, state?.message?.takeIf { batch != null }, state?.photo)
    }

    private fun chooseBackupComputer(everything: Boolean) {
        backupEverything = everything
        val computers = currentPeers.filter { it.paired && it.os != OsKind.ANDROID }
        when (computers.size) {
            0 -> showToast("Pair with a computer first", true)
            1 -> requestBackup(computers.single().fingerprint)
            else -> AlertDialog.Builder(this)
                .setTitle("Back up to")
                .setItems(computers.map { it.name }.toTypedArray()) { _, i -> requestBackup(computers[i].fingerprint) }
                .show()
        }
    }

    private fun confirmUnpair(peer: DiscoveredPeer) {
        AlertDialog.Builder(this)
            .setTitle("Unpair ${peer.name.take(60)}?")
            .setMessage(
                if (app.photoBackup.hasHistory(peer.fingerprint)) {
                    "This also erases the list of photos already backed up to it."
                } else {
                    null
                }
            )
            .setPositiveButton("Unpair") { _, _ ->
                app.unpairAndForgetBackup(peer.fingerprint)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun requestBackup(peerFp: String) {
        backupFp = peerFp
        if (canReadAllPhotos()) startBackupIfAllowed() else photoPermLauncher.launch(photoPermissions)
    }

    private fun startBackupIfAllowed() {
        val fp = backupFp ?: return
        if (canReadAllPhotos()) {
            app.startPhotoBackup(fp, backupEverything)
        } else {
            showToast("Allow access to all photos and videos in Android settings", true)
        }
    }

    private fun photoFoldersLabel(folders: Set<String>): String = if (folders.size == 1) {
        "Folders: ${photoFolderLabel(folders.first())}"
    } else {
        "Folders: ${folders.size} chosen"
    }

    private fun photoFolderLabel(folder: String) = folder.substringAfterLast('/').ifEmpty { "Phone storage" }

    private fun showPhotoFolderDialog() {
        lifecycleScope.launch {
            btnPhotoFolders.isEnabled = false
            val scan = runCatching { withContext(Dispatchers.IO) { countPhotoFolders() } }
            btnPhotoFolders.isEnabled = true
            val counts = scan.getOrElse {
                showToast("Couldn't read your photo folders", true)
                return@launch
            }
            val chosen = engine.config.value.photoFolders
            val folders = (counts.keys + chosen + CAMERA_FOLDER)
                .distinct()
                .sortedWith(
                    compareBy<String> { if (it == CAMERA_FOLDER) 0 else 1 }
                        .thenByDescending { counts[it] ?: 0 }
                        .thenBy { it }
                )
            val shared = folders.map { it.substringAfterLast('/') }
                .groupingBy { it }
                .eachCount()
                .filterValues { it > 1 }
                .keys
            val labels = folders.map { folder ->
                val label = if (folder in shared) folder else photoFolderLabel(folder)
                "$label (${counts[folder] ?: 0})"
            }
            val ticked = chosen.toMutableSet()
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Folders to back up")
                .setMultiChoiceItems(
                    labels.toTypedArray(),
                    BooleanArray(folders.size) { folders[it] in chosen },
                ) { _, which, isChecked ->
                    if (isChecked) ticked.add(folders[which]) else ticked.remove(folders[which])
                }
                .setPositiveButton("Save") { _, _ ->
                    if (ticked.isEmpty()) {
                        showToast("Choose at least one folder", true)
                    } else {
                        engine.updateConfig(engine.config.value.copy(photoFolders = ticked.toSet()))
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun refreshNetwork() {
        updateNetworkUi()
        updateLocalPairCard()
        lifecycleScope.launch { engine.probeTrustedPeers() }
    }

    private fun updateNetworkUi() {
        headerSubtitle.text = engine.config.value.deviceName
        lifecycleScope.launch {
            val ips = withContext(Dispatchers.IO) { detectNetworkIps() }
            if (!ips.tailscaleIp.isNullOrBlank()) {
                networkBadge.text = "Tailscale"
                networkBadge.setBackgroundResource(R.drawable.bg_chip_success)
                networkBadge.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.dl_success))
            } else {
                networkBadge.text = "LAN"
                networkBadge.setBackgroundResource(R.drawable.bg_chip)
                networkBadge.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.dl_muted))
            }
        }
    }

    private fun updateLocalPairCard() {
        localFpText.text = shortFingerprint(engine.identity.fingerprint)
        lifecycleScope.launch {
            val (ips, uri) = withContext(Dispatchers.IO) {
                detectNetworkIps() to engine.pairingUri()
            }
            val lines = buildList {
                ips.lanIp?.let { add("LAN: $it:${engine.listeningPort}") }
                ips.tailscaleIp?.let { add("TS: $it:${engine.listeningPort}") }
            }
            localIpsText.text = lines.joinToString("\n").ifBlank { "No network IP" }
            if (uri == lastQrUri && lastQrBitmap != null) {
                localQrImage.setImageBitmap(lastQrBitmap)
                return@launch
            }
            val bmp = withContext(Dispatchers.Default) {
                runCatching { generateQrBitmap(uri, 320) }.getOrNull()
            }
            if (bmp != null) {
                lastQrUri = uri
                lastQrBitmap = bmp
                localQrImage.setImageBitmap(bmp)
            }
        }
    }

    private fun selectPeer(fp: String) {
        selectedFp = fp
        selectedByUser = true
        updateSelectedUi()
        peerAdapter.submit(currentPeers, selectedFp)
    }

    private fun updateSelectedUi() {
        val peer = currentPeers.firstOrNull { it.fingerprint.equals(selectedFp, true) }
        sendTargetLabel.text = peer?.let { "Send to ${it.name}" } ?: "Select a device"
    }

    private fun selectTab(idx: Int) {
        currentTab = idx
        tabDevices.visibility = if (idx == 0) View.VISIBLE else View.GONE
        tabActivity.visibility = if (idx == 1) View.VISIBLE else View.GONE
        tabPair.visibility = if (idx == 2) View.VISIBLE else View.GONE

        for ((i, tv) in navTabs.withIndex()) {
            if (i == idx) {
                tv.setBackgroundResource(R.drawable.bg_tab_pill)
                tv.setTextColor(ContextCompat.getColor(this, R.color.dl_on_accent))
                tv.setTypeface(null, android.graphics.Typeface.BOLD)
            } else {
                tv.background = null
                tv.setTextColor(ContextCompat.getColor(this, R.color.dl_muted))
                tv.setTypeface(null, android.graphics.Typeface.NORMAL)
            }
        }
        if (idx == 2) updateLocalPairCard()
    }

    private fun pairWith(target: String, displayName: String? = null, restoreTarget: Boolean = false) {
        app.pairWith(target, displayName, restoreTarget)
    }

    private fun sendCurrentClipboard(fp: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cm.primaryClip
        if (io.github.novakr12.dropline.ui.isSensitiveClip(clip)) {
            showToast("Skipped sensitive clipboard item", true)
            return
        }
        val txt = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        if (txt.isEmpty()) {
            showToast("Clipboard is empty", true)
            return
        }
        app.sendClipboard(fp, txt)
    }

    private fun sendUris(uris: List<Uri>) {
        val fp = selectedFp ?: return
        lifecycleScope.launch {
            runCatching { app.sendUris(fp, uris) }
                .onSuccess { showToast("Sent ${it.size} file(s)", false) }
                .onFailure {
                    if (it is CancellationException) throw it
                    showToast(it.message ?: "Send failed", true)
                }
        }
    }

    private fun copyText(value: String, msg: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Dropline", value))
        showToast(msg, false)
    }

    private fun setUpUpdateCheck() {
        val status = findViewById<TextView>(R.id.versionStatus)
        val button = findViewById<TextView>(R.id.btnUpdate)
        val current = BuildConfig.VERSION_NAME
        status.text = "Dropline v$current"
        button.setOnClickListener {
            lifecycleScope.launch {
                button.isEnabled = false
                button.alpha = 0.55f
                button.text = "Checking…"
                val result = withContext(Dispatchers.IO) {
                    runCatching { newerRelease(current, fetchLatestRelease()) }
                }
                button.isEnabled = true
                button.alpha = 1f
                val latest = result.getOrNull()
                if (latest != null) {
                    showUpdate(latest)
                } else if (result.isSuccess) {
                    status.text = "Dropline v$current · You're up to date."
                    button.text = "Check for updates"
                } else {
                    status.text = "Dropline v$current · Couldn't check."
                    button.text = "Check for updates"
                }
            }
        }
    }

    private fun showUpdate(latest: String) {
        val status = findViewById<TextView>(R.id.versionStatus)
        val button = findViewById<TextView>(R.id.btnUpdate)
        val current = BuildConfig.VERSION_NAME
        status.text = "Dropline v$current · $latest is out."
        button.text = "Download"
        val padLeft = button.paddingLeft
        val padTop = button.paddingTop
        val padRight = button.paddingRight
        val padBottom = button.paddingBottom
        button.setBackgroundResource(R.drawable.bg_btn_primary)
        button.setPadding(padLeft, padTop, padRight, padBottom)
        button.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.dl_on_accent))
        button.setOnClickListener { openDownloads() }
        val chip = findViewById<TextView>(R.id.updateChip)
        chip.text = "v$latest is out"
        chip.visibility = View.VISIBLE
        chip.setOnClickListener { openDownloads() }
    }

    private fun checkForUpdatesDaily() {
        if (!engine.config.value.checkForUpdates) return
        lifecycleScope.launch {
            val latest = withContext(Dispatchers.IO) {
                dailyUpdateCheck(File(filesDir, "update-check"), BuildConfig.VERSION_NAME)
            }
            if (latest != null) showUpdate(latest)
        }
    }

    private fun openDownloads() {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(DOWNLOADS_URL)))
        } catch (_: ActivityNotFoundException) {
            showToast("No browser found", true)
        }
    }

    private fun showToast(msg: String, isError: Boolean) {
        toastBar.text = msg
        toastBar.visibility = View.VISIBLE
        if (isError) {
            toastBar.setBackgroundResource(R.drawable.bg_chip_danger)
            toastBar.setTextColor(ContextCompat.getColor(this, R.color.dl_danger))
        } else {
            toastBar.setBackgroundResource(R.drawable.bg_chip_success)
            toastBar.setTextColor(ContextCompat.getColor(this, R.color.dl_success))
        }
        toastBar.removeCallbacks(hideToast)
        toastBar.postDelayed(hideToast, 3200L)
    }

    private val hideToast = Runnable {
        toastBar.visibility = View.GONE
    }

    companion object {
        private const val STATE_CURRENT_TAB = "current_tab"
        private const val STATE_SELECTED_FP = "selected_fp"
        private const val STATE_SELECTED_BY_USER = "selected_by_user"
        private const val STATE_BACKUP_FP = "backup_fp"
        private const val STATE_BACKUP_EVERYTHING = "backup_everything"
        private const val STATE_PENDING_SAVE_REQUEST_ID = "pending_save_request_id"
    }
}

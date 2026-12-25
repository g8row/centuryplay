package com.airplay.streamer

import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.airplay.streamer.databinding.ActivityMainBinding
import com.airplay.streamer.discovery.AirPlayDevice
import com.airplay.streamer.engine.SinkFactory
import com.airplay.streamer.engine.Transport
import com.airplay.streamer.engine.SessionState
import com.airplay.streamer.engine.SpeakerStatus
import com.airplay.streamer.service.AudioCaptureService
import com.airplay.streamer.service.MediaInfoTracker
import com.airplay.streamer.service.StreamController
import com.airplay.streamer.shizuku.ShizukuManager
import com.airplay.streamer.ui.MainViewModel
import com.airplay.streamer.ui.SpeakerAdapter
import com.airplay.streamer.ui.SpeakerRow
import com.airplay.streamer.ui.formatSummary
import com.airplay.streamer.ui.statusLabel
import com.airplay.streamer.util.LogServer
import com.airplay.streamer.util.Prefs
import com.google.android.material.color.DynamicColors
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val viewModel: MainViewModel by viewModels()
    private lateinit var adapter: SpeakerAdapter
    private lateinit var prefs: Prefs
    private var autoConnectDone = false
    private var groupDragging = false
    private var dismissedSetup: String? = null
    private var lastSession = SessionState()
    private var lastMedia = MediaInfoTracker.MediaInfo()
    private val endDrag = Runnable { groupDragging = false }
    private val tabletPane by lazy { resources.getBoolean(R.bool.tablet_pane) }

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
        if (results[Prefs.LOCAL_NETWORK] == true) viewModel.refreshDiscovery()
        updateSetupCard()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        DynamicColors.applyToActivityIfAvailable(this)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = Prefs(this)
        if (prefs.debugLogServer || BuildConfig.DEBUG) LogServer.start(applicationContext)
        ShizukuManager.init(this)

        setupInsets()
        setupList()
        if (tabletPane) renderNowPlaying(lastMedia)
        setupControls()
        observe()
        // Without this Android 17+ hides every speaker: ask right away. With Shizuku installed
        // the setup card's one tap grants it (its binder isn't connected yet at this point).
        if (savedInstanceState == null && Prefs.needsLocalNetworkPermission(this) &&
            ShizukuManager.status.value == ShizukuManager.Status.NOT_INSTALLED
        ) {
            permissionLauncher.launch(arrayOf(Prefs.LOCAL_NETWORK))
        }
    }

    override fun onResume() {
        super.onResume()
        ShizukuManager.refresh()
        viewModel.refreshTracker()
        viewModel.onForeground()
        checkForManualDevice()
        updateSetupCard()
        window.apply {
            if (prefs.keepScreenOn && AudioCaptureService.state.value.capturing) addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun setupInsets() {
        // Side insets (landscape navigation bar, cutouts); children still get the rest.
        ViewCompat.setOnApplyWindowInsetsListener(binding.mainContent) { v, insets ->
            val side = insets.getInsets(WindowInsetsCompat.Type.navigationBars() or WindowInsetsCompat.Type.displayCutout())
            v.updatePadding(left = side.left, right = side.right)
            insets
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.header) { v, insets ->
            v.updatePadding(top = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top + dp(16))
            insets
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.controlsContent) { v, insets ->
            v.updatePadding(bottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom + dp(12))
            insets
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.speakersRecyclerView) { v, insets ->
            val controlsVisible = binding.controlsCard.visibility == View.VISIBLE
            v.updatePadding(bottom = if (controlsVisible) dp(16) else insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom + dp(16))
            insets
        }
    }

    private fun setupList() {
        adapter = SpeakerAdapter(
            onClick = ::onSpeakerClick,
            onLongClick = ::showSpeakerDetails,
            onVolume = { row, v -> StreamController.setSpeakerVolume(row.device.identity, v) },
        )
        val columns = resources.getInteger(R.integer.speaker_columns)
        binding.speakersRecyclerView.layoutManager =
            if (columns > 1) androidx.recyclerview.widget.GridLayoutManager(this, columns) else LinearLayoutManager(this)
        binding.speakersRecyclerView.adapter = adapter
        binding.speakersRecyclerView.itemAnimator?.changeDuration = 120
    }

    private fun onSpeakerClick(row: SpeakerRow) {
        val device = row.device
        if (!row.supported) {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.fairplay_required_title)
                .setMessage(getString(R.string.fairplay_required_message, device.displayName))
                .setPositiveButton(R.string.ok, null)
                .show()
            return
        }
        when (row.state?.status) {
            SpeakerStatus.NEEDS_PASSWORD -> askPassword(device)
            SpeakerStatus.NEEDS_PIN -> askPin(device)
            SpeakerStatus.FAILED, SpeakerStatus.NEEDS_ACCEPT -> {
                StreamController.disconnect(this, device.identity)
                StreamController.connect(this, device)
            }
            null -> StreamController.connect(this, device)
            else -> StreamController.disconnect(this, device.identity)
        }
    }

    private fun showSleepTimer() {
        val options = intArrayOf(15, 30, 45, 60, 90, 0)
        val labels = options.map { if (it == 0) getString(R.string.sleep_timer_off) else getString(R.string.duration_minutes, it) }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.sleep_timer)
            .setItems(labels) { _, i -> StreamController.setSleepTimer(this, options[i]) }
            .show()
    }

    private var pinDialogFor: String? = null

    /** AirPlay 2 pairing code (shown on an Apple TV) or the receiver's AirPlay password. */
    private fun askPin(device: AirPlayDevice) {
        if (pinDialogFor == device.identity) return
        pinDialogFor = device.identity
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            hint = getString(R.string.pin_hint)
        }
        val container = FrameLayout(this).apply { setPadding(dp(24), dp(8), dp(24), 0); addView(input) }
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.pin_title, device.displayName.lowercase()))
            .setMessage(if (macWithPassword(device)) R.string.pin_message_mac_password else R.string.pin_message)
            .setView(container)
            .setPositiveButton(R.string.ok) { _, _ -> StreamController.submitPin(device.identity, input.text.toString()) }
            .setNegativeButton(R.string.cancel) { _, _ -> StreamController.submitPin(device.identity, null) }
            .setOnDismissListener { pinDialogFor = null }
            .show()
    }

    private fun askPassword(device: AirPlayDevice) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = getString(R.string.password_hint)
            setText(prefs.password(device.identity) ?: "")
        }
        val container = FrameLayout(this).apply { setPadding(dp(24), dp(8), dp(24), 0); addView(input) }
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.password_title, device.displayName.lowercase()))
            .setView(container)
            .setPositiveButton(R.string.ok) { _, _ ->
                prefs.setPassword(device.identity, input.text.toString().ifEmpty { null })
                StreamController.disconnect(this, device.identity)
                StreamController.connect(this, device)
            }
            .setNegativeButton(R.string.cancel) { _, _ -> StreamController.disconnect(this, device.identity) }
            .show()
    }

    private fun showSpeakerDetails(row: SpeakerRow) {
        val d = row.device
        val info = buildString {
            appendLine(getString(R.string.info_address, d.host))
            appendLine(getString(R.string.info_port, d.port))
            d.raopPort?.let { appendLine(getString(R.string.info_raop, it)) }
            val protocol = when (row.transport) {
                Transport.AIRPLAY2 -> getString(R.string.protocol_airplay2)
                Transport.RAOP -> "RAOP"
                Transport.UNSUPPORTED -> getString(R.string.info_unsupported)
            }
            appendLine(getString(R.string.info_protocol, protocol))
            val model = d.features["am"] ?: d.features["model"]
            SpeakerAdapter.prettyModel(model)?.let { appendLine(getString(R.string.info_model, it)) }
            model?.let { appendLine(getString(R.string.info_model_id, it)) }
            d.features["srcvers"]?.let { appendLine(getString(R.string.info_version, it)) }
            d.features["et"]?.let { appendLine(getString(R.string.info_encryption, it)) }
            d.features["cn"]?.let { appendLine(getString(R.string.info_codecs, it)) }
            row.state?.let { speaker ->
                appendLine()
                appendLine(getString(R.string.info_status, getString(speaker.statusLabel())))
                speaker.formatSummary(this@MainActivity)?.let { appendLine(it) }
                speaker.stats?.let {
                    appendLine(getString(R.string.info_stats, it.codec, getString(it.format.labelRes), it.sent, it.resent))
                }
            }
        }
        val offsetLabel = TextView(this).apply {
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelLarge)
        }
        fun label(ms: Int) = getString(R.string.audio_delay_label, if (ms > 0) "+$ms" else "$ms")
        val slider = com.google.android.material.slider.Slider(this).apply {
            valueFrom = -500f; valueTo = 500f; stepSize = 10f
            value = prefs.speakerOffsetMs(d.identity).toFloat().coerceIn(-500f, 500f)
            isTickVisible = false
            addOnChangeListener { _, v, fromUser ->
                offsetLabel.text = label(v.toInt())
                if (fromUser) StreamController.setSpeakerOffset(this@MainActivity, d.identity, v.toInt())
            }
        }
        offsetLabel.text = label(slider.value.toInt())
        val panel = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(24), dp(4), dp(24), 0)
            addView(TextView(this@MainActivity).apply { text = info.trim() })
            addView(offsetLabel, android.widget.LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(16) })
            addView(slider)
            if (SinkFactory.raopPossible(d) && SinkFactory.airPlay2Possible(d)) {
                addView(TextView(this@MainActivity).apply {
                    setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelLarge)
                    text = getString(R.string.protocol_label)
                }, android.widget.LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(16); bottomMargin = dp(4) })
                addView(protocolToggle(d))
            }
        }
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(d.displayName.lowercase())
            .setView(android.widget.ScrollView(this).apply { addView(panel) })
            .setPositiveButton(R.string.ok, null)
        if (d.identity.startsWith("manual_")) {
            builder.setNeutralButton(R.string.remove_speaker) { _, _ -> viewModel.removeManualSpeaker(d.identity) }
        } else if (prefs.password(d.identity) != null) {
            builder.setNeutralButton(R.string.forget_password) { _, _ -> prefs.setPassword(d.identity, null) }
        } else if (row.transport == com.airplay.streamer.engine.Transport.AIRPLAY2) {
            if (prefs.hapStore.load(d.identity) != null) {
                builder.setNeutralButton(R.string.forget_pairing) { _, _ -> StreamController.forgetPairing(this, d.identity) }
            } else {
                builder.setNeutralButton(R.string.pair_with_code) { _, _ -> StreamController.pairWithCode(this, d) }
            }
        }
        builder.show()
    }

    /** Auto / AirPlay 1 / AirPlay 2 for speakers that offer both (mainly for troubleshooting). */
    private fun protocolToggle(d: AirPlayDevice): View {
        val options = listOf(null to R.string.protocol_auto, Transport.RAOP to R.string.protocol_airplay1, Transport.AIRPLAY2 to R.string.protocol_airplay2)
        val group = com.google.android.material.button.MaterialButtonToggleGroup(this).apply {
            isSingleSelection = true
            isSelectionRequired = true
        }
        val current = prefs.transportOverride(d.identity)
        options.forEach { (transport, label) ->
            val button = com.google.android.material.button.MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                id = View.generateViewId()
                text = getString(label)
                isAllCaps = false
                tag = transport
            }
            group.addView(button, android.widget.LinearLayout.LayoutParams(0, -2, 1f))
            if (transport == current) group.check(button.id)
        }
        group.addOnButtonCheckedListener { g, id, checked ->
            if (checked) viewModel.setTransportOverride(d, g.findViewById<View>(id).tag as Transport?)
        }
        return group
    }

    /**
     * A Mac with "require password" on advertises flags bit 9 (one-time pairing required) and
     * refuses transient pairing; it then wants that password, though a code briefly flashes.
     */
    private fun macWithPassword(device: AirPlayDevice): Boolean {
        val model = device.features["model"] ?: device.features["am"] ?: ""
        val flags = device.features["flags"]?.removePrefix("0x")?.toLongOrNull(16) ?: 0L
        return model.startsWith("Mac") && (flags and 0x200L) != 0L
    }

    private fun setupControls() {
        binding.settingsButton.setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        binding.refreshButton.setOnClickListener {
            viewModel.refreshDiscovery()
            binding.refreshButton.animate().rotationBy(360f).setDuration(500).start()
        }
        binding.stopButton.setOnClickListener { StreamController.stopAll(this) }
        binding.timerButton.setOnClickListener { showSleepTimer() }
        binding.playPauseButton.setOnClickListener { viewModel.togglePlayback() }
        binding.nextButton.setOnClickListener { viewModel.next() }
        binding.prevButton.setOnClickListener { viewModel.previous() }
        binding.groupVolumeSlider.addOnChangeListener { value, fromUser ->
            if (fromUser) {
                groupDragging = true
                StreamController.setGroupVolume(value)
                binding.groupVolumeSlider.removeCallbacks(endDrag)
                binding.groupVolumeSlider.postDelayed(endDrag, 600)
            }
        }
        binding.setupDismiss.setOnClickListener {
            dismissedSetup = binding.setupTitle.text.toString()
            if (dismissedSetup == getString(R.string.setup_tip_title) || dismissedSetup == getString(R.string.setup_start_title)) {
                prefs.raw.edit().putBoolean("shizuku_tip_dismissed", true).apply()
            }
            binding.setupCard.visibility = View.GONE
        }
    }

    private fun observe() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state ->
                    val oldFirst = adapter.currentList.firstOrNull()?.device?.identity
                    adapter.submitList(state.rows) {
                        // Active speakers move to the top; keep them in view.
                        if (state.rows.firstOrNull()?.device?.identity != oldFirst) binding.speakersRecyclerView.scrollToPosition(0)
                    }
                    binding.emptyView.visibility = if (state.searching) View.VISIBLE else View.GONE
                    renderSession(state.session)
                    val supported = state.rows.count { it.supported }
                    binding.statusText.text = when {
                        state.session.isStreaming -> getString(R.string.status_playing_on, viewModel.playingNames())
                        supported == 0 -> getString(R.string.status_searching)
                        supported == 1 -> getString(R.string.status_found_one)
                        else -> getString(R.string.status_found, supported)
                    }
                    maybeAutoConnect(state.rows)
                    renderGroups(state)
                    state.rows.firstOrNull { it.state?.status == SpeakerStatus.NEEDS_PIN }?.let { askPin(it.device) }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.mediaInfo.collect(::renderNowPlaying)
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                AudioCaptureService.sleepAt.collect { renderBottomPanel() }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(ShizukuManager.status, ShizukuManager.privileged) { a, b -> a to b }.collect { updateSetupCard() }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    if (binding.controlsCard.visibility == View.VISIBLE) {
                        binding.levelMeter.setProgressCompat((AudioCaptureService.level * 100).toInt(), true)
                        val progress = viewModel.trackProgress()
                        binding.trackProgress.visibility = if (progress == null) View.INVISIBLE else View.VISIBLE
                        if (progress != null) binding.trackProgress.setProgressCompat((progress * 1000).toInt(), false)
                    }
                    delay(120)
                }
            }
        }
    }

    private fun renderSession(session: SessionState) {
        lastSession = session
        renderBottomPanel()
    }

    /**
     * The bottom panel doubles as a mini player: it shows the current track + cover art
     * whenever something plays (so you can see what you're about to send), and adds the
     * group volume, level meter and stop button while streaming.
     */
    private fun renderBottomPanel() {
        val session = lastSession
        val streaming = session.capturing && session.speakers.isNotEmpty()
        val mediaVisible = prefs.showNowPlaying && MediaInfoTracker.hasNotificationAccess(this) &&
            (lastMedia.hasContent || streaming)
        // Tablets in landscape keep the player pane, so the speakers grid doesn't jump around.
        val show = streaming || mediaVisible || tabletPane
        if ((binding.controlsCard.visibility == View.VISIBLE) != show) {
            androidx.transition.TransitionManager.beginDelayedTransition(
                binding.mainContent,
                androidx.transition.ChangeBounds().setDuration(350)
                    .setInterpolator(android.view.animation.OvershootInterpolator(1.2f))
            )
            binding.controlsCard.visibility = if (show) View.VISIBLE else View.GONE
            ViewCompat.requestApplyInsets(binding.speakersRecyclerView)
        }
        binding.nowPlayingLayout.visibility = if (mediaVisible || tabletPane) View.VISIBLE else View.GONE
        binding.streamingRow.visibility = if (streaming) View.VISIBLE else View.GONE
        binding.groupVolumeLayout.visibility = if (streaming) View.VISIBLE else View.GONE
        if (!streaming) return
        val playing = session.speakers.filter { it.status == SpeakerStatus.PLAYING }
        val sleepAt = AudioCaptureService.sleepAt.value
        binding.streamingStatusText.text = when {
            playing.isEmpty() -> getString(R.string.connecting)
            sleepAt > 0 -> getString(R.string.status_playing_on, playing.joinToString(" + ") { it.name.lowercase() }) + " · " +
                getString(R.string.sleep_timer_set, java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(sleepAt)))
            else -> getString(R.string.status_playing_on, playing.joinToString(" + ") { it.name.lowercase() })
        }
        binding.timerButton.alpha = if (sleepAt > 0) 1f else 0.6f
        if (!groupDragging) binding.groupVolumeSlider.setValue((session.speakers.maxOfOrNull { it.volume } ?: 0f).coerceIn(0f, 1f))
        if (prefs.keepScreenOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun renderNowPlaying(info: MediaInfoTracker.MediaInfo) {
        lastMedia = info
        renderBottomPanel()
        if (info.hasContent) {
            binding.nowPlayingTitle.text = (info.title ?: "").lowercase()
            binding.nowPlayingArtist.text = (info.artist ?: getString(R.string.unknown_artist)).lowercase()
        } else {
            binding.nowPlayingTitle.text = getString(R.string.waiting_for_music)
            binding.nowPlayingArtist.text = getString(R.string.play_something)
        }
        binding.playPauseButton.setImageResource(if (info.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        if (info.albumArt != null) {
            binding.albumArt.imageTintList = null
            binding.albumArt.setContentPadding(0, 0, 0, 0)
            binding.albumArt.setImageBitmap(info.albumArt)
        } else {
            binding.albumArt.setImageResource(R.drawable.ic_music_note)
            val pad = dp(14)
            binding.albumArt.setContentPadding(pad, pad, pad, pad)
            binding.albumArt.imageTintList = ColorStateList.valueOf(
                MaterialColors.getColor(binding.albumArt, com.google.android.material.R.attr.colorOnSecondaryContainer)
            )
        }
    }

    // ------------------------------------------------------------------ setup card

    private enum class Setup { LOCAL_NETWORK, PERMISSIONS, SHIZUKU_PERMISSION, SHIZUKU_SETUP, NOTIFICATION_ACCESS, SHIZUKU_TIP, SHIZUKU_START }

    private fun pendingSetup(): Setup? {
        val shizuku = ShizukuManager.status.value
        val needsProjectionApproval = !ShizukuManager.projectionPreApproved(this)
        val hasListener = MediaInfoTracker.hasNotificationAccess(this)
        return when {
            shizuku == ShizukuManager.Status.NO_PERMISSION -> Setup.SHIZUKU_PERMISSION
            // One Shizuku tap grants local network too, so it goes first when available.
            shizuku == ShizukuManager.Status.READY && (needsProjectionApproval || !hasListener || !StreamController.hasRuntimePermissions(this)) -> Setup.SHIZUKU_SETUP
            Prefs.needsLocalNetworkPermission(this) -> Setup.LOCAL_NETWORK
            !StreamController.hasRuntimePermissions(this) -> Setup.PERMISSIONS
            !hasListener && prefs.showNowPlaying -> Setup.NOTIFICATION_ACCESS
            // Dismissing either Shizuku tip hides it for good.
            prefs.raw.getBoolean("shizuku_tip_dismissed", false) -> null
            shizuku == ShizukuManager.Status.NOT_INSTALLED -> Setup.SHIZUKU_TIP
            shizuku == ShizukuManager.Status.NOT_RUNNING -> Setup.SHIZUKU_START
            else -> null
        }
    }

    private fun updateSetupCard() {
        val setup = pendingSetup()
        val (title, text, button) = when (setup) {
            Setup.LOCAL_NETWORK -> Triple(R.string.setup_network_title, R.string.setup_network_text, R.string.setup_network_button)
            Setup.PERMISSIONS -> Triple(R.string.setup_permissions_title, R.string.setup_permissions_text, R.string.setup_permissions_button)
            Setup.SHIZUKU_PERMISSION -> Triple(R.string.setup_shizuku_perm_title, R.string.setup_shizuku_perm_text, R.string.setup_shizuku_perm_button)
            Setup.SHIZUKU_SETUP -> Triple(R.string.setup_shizuku_title, R.string.setup_shizuku_text, R.string.setup_shizuku_button)
            Setup.NOTIFICATION_ACCESS -> Triple(R.string.setup_listener_title, R.string.setup_listener_text, R.string.setup_listener_button)
            Setup.SHIZUKU_TIP -> Triple(R.string.setup_tip_title, R.string.setup_tip_text, R.string.setup_tip_button)
            Setup.SHIZUKU_START -> Triple(R.string.setup_start_title, R.string.setup_start_text, R.string.setup_start_button)
            null -> {
                binding.setupCard.visibility = View.GONE
                return
            }
        }
        if (dismissedSetup == getString(title)) return
        binding.setupTitle.setText(title)
        binding.setupText.text = if (setup == Setup.SHIZUKU_TIP || setup == Setup.SHIZUKU_START) {
            getString(text) + "\n" + getString(R.string.shizuku_pluses)
        } else getString(text)
        binding.setupButton.setText(button)
        binding.setupButton.isEnabled = true
        binding.setupCard.visibility = View.VISIBLE
        binding.setupButton.setOnClickListener {
            when (setup) {
                Setup.LOCAL_NETWORK -> {
                    if (shouldShowRequestPermissionRationale(Prefs.LOCAL_NETWORK) || !prefs.raw.getBoolean("asked_local_network", false)) {
                        prefs.raw.edit().putBoolean("asked_local_network", true).apply()
                        permissionLauncher.launch(arrayOf(Prefs.LOCAL_NETWORK))
                    } else {
                        // Denied permanently: the app's settings page is the only way back.
                        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:$packageName")))
                    }
                }
                Setup.PERMISSIONS -> permissionLauncher.launch(StreamController.runtimePermissions())
                Setup.SHIZUKU_PERMISSION -> ShizukuManager.requestPermission()
                Setup.SHIZUKU_SETUP -> {
                    binding.setupButton.isEnabled = false
                    lifecycleScope.launch {
                        val report = ShizukuManager.setupPermissions(this@MainActivity)
                        viewModel.refreshTracker()
                        // Local network may have just been granted: discovery started without it.
                        viewModel.refreshDiscovery()
                        MaterialAlertDialogBuilder(this@MainActivity)
                            .setTitle(R.string.setup_done)
                            .setMessage(report)
                            .setPositiveButton(R.string.ok, null)
                            // The listener grant shows up in settings a moment later than the others.
                            .setOnDismissListener { updateSetupCard() }
                            .show()
                        updateSetupCard()
                    }
                }
                Setup.NOTIFICATION_ACCESS -> startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                Setup.SHIZUKU_TIP -> startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://shizuku.rikka.app/")))
                Setup.SHIZUKU_START -> packageManager.getLaunchIntentForPackage(ShizukuManager.PACKAGE)?.let { startActivity(it) }
            }
        }
    }

    // ------------------------------------------------------------------ misc

    private var renderedGroups: List<Pair<Set<String>, String>>? = null

    /** One-tap chips for recently used multi-speaker groups whose speakers are all present. */
    private fun renderGroups(state: com.airplay.streamer.ui.MainUiState) {
        val present = state.rows.filter { it.supported }.map { it.device.identity }.toSet()
        val groups = if (state.session.capturing) emptyList()
        else prefs.recentGroups.filter { (ids, _) -> present.containsAll(ids) }
        if (groups == renderedGroups) return
        renderedGroups = groups
        binding.groupChips.removeAllViews()
        for ((ids, label) in groups) {
            binding.groupChips.addView(com.google.android.material.chip.Chip(this).apply {
                text = label
                setChipIconResource(R.drawable.ic_speaker)
                isChipIconVisible = true
                setOnClickListener {
                    state.rows.filter { it.device.identity in ids }.forEach { StreamController.connect(this@MainActivity, it.device) }
                }
            })
        }
        binding.groupsScroll.visibility = if (groups.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun maybeAutoConnect(rows: List<SpeakerRow>) {
        if (autoConnectDone || !prefs.autoConnect || AudioCaptureService.state.value.capturing) return
        val wanted = prefs.lastSpeakers
        if (wanted.isEmpty()) {
            autoConnectDone = true
            return
        }
        val found = rows.filter { it.device.identity in wanted && it.supported }
        if (found.size == wanted.size || (found.isNotEmpty() && rows.size > 3)) {
            autoConnectDone = true
            found.forEach { StreamController.connect(this, it.device) }
        }
    }

    private fun checkForManualDevice() {
        val raw = prefs.raw
        if (!raw.getBoolean("manual_device_pending", false)) return
        val host = raw.getString("manual_device_host", null) ?: return
        val port = raw.getInt("manual_device_port", 5000)
        viewModel.addManualSpeaker("$host:$port")
        raw.edit().putBoolean("manual_device_pending", false).apply()
        Toast.makeText(this, getString(R.string.added_device, host, port), Toast.LENGTH_SHORT).show()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}

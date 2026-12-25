package com.airplay.streamer

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import com.airplay.streamer.engine.ClockMode
import com.airplay.streamer.service.AudioCaptureService
import com.airplay.streamer.util.AppLanguage
import java.util.Locale
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.airplay.streamer.service.MediaInfoTracker
import com.airplay.streamer.shizuku.ShizukuManager
import com.airplay.streamer.util.LogServer
import com.airplay.streamer.util.Prefs
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.color.DynamicColors
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import kotlinx.coroutines.launch
import org.xmlpull.v1.XmlPullParser

class SettingsActivity : AppCompatActivity() {

    companion object {
        const val PREFS_NAME = Prefs.NAME
        const val KEY_DEBUG_MODE = "debug_mode"
        const val KEY_MANUAL_HOST = "manual_host"
    }

    private lateinit var prefs: Prefs
    private lateinit var container: LinearLayout
    private val refreshers = mutableListOf<() -> Unit>()

    override fun onCreate(savedInstanceState: Bundle?) {
        DynamicColors.applyToActivityIfAvailable(this)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_settings)
        prefs = Prefs(this)
        container = findViewById(R.id.settingsContainer)
        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.appBar)) { v, insets ->
            v.updatePadding(top = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top); insets
        }
        ViewCompat.setOnApplyWindowInsetsListener(container) { v, insets ->
            v.updatePadding(bottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom + dp(32)); insets
        }
        build()
        // Shizuku's binder arrives asynchronously (after onResume's refresh): follow its status.
        lifecycleScope.launch {
            repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                ShizukuManager.status.collect { refreshers.forEach { it() } }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        ShizukuManager.refresh()
        refreshers.forEach { it() }
    }

    private fun clockLabel(mode: ClockMode) =
        if (mode == ClockMode.AUTO) getString(R.string.protocol_auto) else mode.name

    private fun languagePicker() {
        // Use the same BCP 47 list as Android's per-app language settings.
        val tags = mutableListOf("")
        resources.getXml(R.xml.locales_config).use { parser ->
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == XmlPullParser.START_TAG && parser.name == "locale") {
                    tags += parser.getAttributeValue("http://schemas.android.com/apk/res/android", "name")
                }
            }
        }
        val labels = tags.map { tag ->
            if (tag.isEmpty()) getString(R.string.language_system)
            else Locale.forLanguageTag(tag).run { getDisplayName(this) }
        }.toTypedArray()
        fun selected() = tags.indexOf(AppCompatDelegate.getApplicationLocales()[0]?.toLanguageTag().orEmpty())
            .coerceAtLeast(0)
        action(getString(R.string.language), { labels[selected()] }) {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.language)
                .setSingleChoiceItems(labels, selected()) { dialog, index ->
                    dialog.dismiss()
                    val tag = tags[index]
                    AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tag))
                    if (Build.VERSION.SDK_INT < 33) {
                        AppLanguage.onSelection(this, tag)
                        AudioCaptureService.instance?.refreshLanguage()
                    }
                    refreshers.forEach { it() }
                    AirPlayWidget.update(applicationContext, AudioCaptureService.state.value)
                }.show()
        }
    }

    private fun build() {
        shizukuCard()
        section(getString(R.string.streaming))
        slider(
            getString(R.string.latency), getString(R.string.latency_desc),
            0.15f, 4f, 0.05f, prefs.latencyMs / 1000f, { getString(R.string.duration_seconds, it) }
        ) { prefs.latencyMs = (it * 1000).toInt() }
        val qualityRow = row()
        texts(qualityRow, getString(R.string.audio_quality), getString(R.string.quality_desc))
        val qualityValue = TextView(this).apply {
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelLarge)
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorPrimary))
            gravity = Gravity.END
        }
        qualityRow.addView(qualityValue, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dp(16); gravity = Gravity.TOP })
        refreshers += { qualityValue.setText(prefs.audioQuality.labelRes) }
        qualityRow.setOnClickListener {
            val modes = com.airplay.streamer.engine.AudioQuality.values()
            MaterialAlertDialogBuilder(this)
                .setTitle(getString(R.string.audio_quality))
                .setSingleChoiceItems(modes.map { getString(it.labelRes) }.toTypedArray(), modes.indexOf(prefs.audioQuality)) { d, i ->
                    prefs.audioQuality = modes[i]
                    qualityValue.setText(modes[i].labelRes)
                    d.dismiss()
                }.show()
        }
        container.addView(qualityRow)
        switch(getString(R.string.alac), getString(R.string.alac_desc), !prefs.preferPcm) { prefs.preferPcm = !it }
        switch(getString(R.string.prefer_ap2), getString(R.string.prefer_ap2_desc), prefs.preferAirPlay2) { prefs.preferAirPlay2 = it }
        switch(getString(R.string.games), getString(R.string.games_desc), prefs.includeGames) { prefs.includeGames = it }
        switch(getString(R.string.metadata), getString(R.string.metadata_desc), prefs.sendMetadata) { prefs.sendMetadata = it }

        section(getString(R.string.phone))
        switch(getString(R.string.silent), getString(R.string.silent_desc), prefs.silencePhone) { prefs.silencePhone = it }
        switch(getString(R.string.volume_keys), getString(R.string.volume_keys_desc), prefs.volumeKeysControlSpeakers) { prefs.volumeKeysControlSpeakers = it }
        slider(getString(R.string.auto_stop), getString(R.string.auto_stop_desc), 0f, 60f, 5f, prefs.autoStopMinutes.toFloat(),
            { if (it < 1f) getString(R.string.never) else getString(R.string.duration_minutes, it.toInt()) }) { prefs.autoStopMinutes = it.toInt() }
        switch(getString(R.string.auto_play), getString(R.string.auto_play_desc), prefs.autoPlay) { prefs.autoPlay = it }
        switch(getString(R.string.reconnect), getString(R.string.reconnect_desc), prefs.autoConnect) { prefs.autoConnect = it }
        switch(getString(R.string.screen_on), getString(R.string.screen_on_desc), prefs.keepScreenOn) { prefs.keepScreenOn = it }
        switch(getString(R.string.now_playing), getString(R.string.now_playing_desc), prefs.showNowPlaying) { prefs.showNowPlaying = it }

        section(getString(R.string.integration))
        switch(getString(R.string.switcher), getString(R.string.switcher_desc), prefs.systemSwitcher) { prefs.systemSwitcher = it }
        action(getString(R.string.skip_prompt), {
            if (ShizukuManager.projectionPreApproved(this)) getString(R.string.skip_done)
            else getString(R.string.skip_adb)
        }) {
            val cmd = "adb shell appops set $packageName PROJECT_MEDIA allow"
            MaterialAlertDialogBuilder(this)
                .setTitle(getString(R.string.skip_title))
                .setMessage(getString(R.string.skip_steps, cmd))
                .setPositiveButton(getString(R.string.copy)) { _, _ ->
                    val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("adb", cmd))
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
        switch(getString(R.string.shizuku_capture), getString(R.string.shizuku_capture_desc), prefs.useShizukuCapture) { prefs.useShizukuCapture = it }
        action(getString(R.string.track_access), {
            if (MediaInfoTracker.hasNotificationAccess(this)) getString(R.string.access_yes) else getString(R.string.access_no)
        }) { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
        action(getString(R.string.battery), {
            val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
            if (pm.isIgnoringBatteryOptimizations(packageName)) getString(R.string.battery_yes)
            else getString(R.string.battery_no)
        }) {
            runCatching {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            }.onFailure { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
        action(getString(R.string.tile), { getString(R.string.tile_desc) }) {
            if (Build.VERSION.SDK_INT >= 33) requestTile()
            else Toast.makeText(this, getString(R.string.tile_help), Toast.LENGTH_LONG).show()
        }

        action(getString(R.string.widget), { getString(R.string.widget_desc) }) {
            val awm = android.appwidget.AppWidgetManager.getInstance(this)
            if (awm.isRequestPinAppWidgetSupported) {
                awm.requestPinAppWidget(android.content.ComponentName(this, AirPlayWidget::class.java), null, null)
            } else {
                Toast.makeText(this, getString(R.string.widget_help), Toast.LENGTH_LONG).show()
            }
        }

        section(getString(R.string.advanced))
        action(getString(R.string.clock), {
            val description = when (prefs.clockMode) {
                ClockMode.AUTO -> R.string.clock_auto
                ClockMode.NTP -> R.string.clock_ntp
                ClockMode.PTP -> R.string.clock_ptp
            }
            getString(R.string.clock_summary, clockLabel(prefs.clockMode), getString(description))
        }) {
            val modes = ClockMode.values()
            MaterialAlertDialogBuilder(this)
                .setTitle(getString(R.string.clock))
                .setSingleChoiceItems(modes.map { clockLabel(it) }.toTypedArray(), modes.indexOf(prefs.clockMode)) { d, i ->
                    prefs.clockMode = modes[i]
                    d.dismiss()
                    recreate()
                }
                .show()
        }
        switch(getString(R.string.external), getString(R.string.external_desc), prefs.externalControl) { prefs.externalControl = it }
        action(getString(R.string.commands), { getString(R.string.commands_desc) }) {
            val text = getString(R.string.commands_help)
            MaterialAlertDialogBuilder(this)
                .setTitle(getString(R.string.commands_title))
                .setMessage(text)
                .setPositiveButton(getString(R.string.copy)) { _, _ ->
                    val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("centuryplay", text))
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
        switch(getString(R.string.log_server), getString(R.string.log_server_desc), prefs.debugLogServer) {
            prefs.debugLogServer = it
            if (it) LogServer.start(applicationContext) else LogServer.stop()
        }
        action(getString(R.string.sender_name), { prefs.senderName }) { editSenderName() }
        action(getString(R.string.share_log), { getString(R.string.share_desc) }) {
            val header = "centuryplay ${BuildConfig.VERSION_NAME} · ${Build.MANUFACTURER} ${Build.MODEL} · android ${Build.VERSION.RELEASE} (sdk ${Build.VERSION.SDK_INT})\n" +
                "shizuku: ${ShizukuManager.status.value} · capture pre-approved: ${ShizukuManager.projectionPreApproved(this)}\n\n"
            val text = header + LogServer.snapshot().joinToString("\n")
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, getString(R.string.log_subject))
                putExtra(Intent.EXTRA_TEXT, text.takeLast(200_000))
            }, getString(R.string.share_log)))
        }
        action(getString(R.string.add_manual), { getString(R.string.manual_desc) }) { addManualDevice() }
        languagePicker()
        action(getString(R.string.version), { getString(R.string.version_desc, BuildConfig.VERSION_NAME) }) {}
    }

    // ------------------------------------------------------------------ actions

    private fun shizukuSummary(): String = when (ShizukuManager.status.value) {
        ShizukuManager.Status.NOT_INSTALLED -> getString(R.string.shizuku_missing)
        ShizukuManager.Status.NOT_RUNNING -> getString(R.string.shizuku_stopped)
        ShizukuManager.Status.NO_PERMISSION -> getString(R.string.shizuku_running)
        ShizukuManager.Status.READY -> getString(R.string.shizuku_active)
    }

    private fun shizukuButton(): String = when (ShizukuManager.status.value) {
        ShizukuManager.Status.NOT_INSTALLED -> getString(R.string.setup_tip_button)
        ShizukuManager.Status.NOT_RUNNING -> getString(R.string.setup_start_button)
        ShizukuManager.Status.NO_PERMISSION -> getString(R.string.setup_shizuku_perm_button)
        ShizukuManager.Status.READY -> getString(R.string.setup_again)
    }

    /** The highlighted card at the top: what Shizuku unlocks, its state and the next step. */
    private fun shizukuCard() {
        val card = com.google.android.material.card.MaterialCardView(this).apply {
            radius = dp(24).toFloat()
            cardElevation = 0f
            strokeWidth = 0
            setCardBackgroundColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorPrimaryContainer))
        }
        val onCard = MaterialColors.getColor(card, com.google.android.material.R.attr.colorOnPrimaryContainer)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(20), dp(20), dp(16)) }
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val icon = android.widget.ImageView(this)
        head.addView(icon, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(16) })
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(TextView(this).apply {
            text = getString(R.string.shizuku_name)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleLarge)
            setTextColor(onCard)
        })
        val status = TextView(this).apply {
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
            setTextColor(onCard)
        }
        titles.addView(status)
        head.addView(titles, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        col.addView(head)
        col.addView(TextView(this).apply {
            text = getString(R.string.shizuku_pluses)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
            setTextColor(onCard)
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(14), 0, 0)
        })
        val button = com.google.android.material.button.MaterialButton(this).apply { setOnClickListener { onShizukuClicked() } }
        col.addView(button, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.END; topMargin = dp(8)
        })
        card.addView(col)
        container.addView(card, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            setMargins(dp(16), dp(8), dp(16), dp(8))
        })
        refreshers += {
            // The real Shizuku icon once it's installed; a plain key until then.
            val appIcon = runCatching { packageManager.getApplicationIcon(ShizukuManager.PACKAGE) }.getOrNull()
            if (appIcon != null) {
                icon.setImageDrawable(appIcon); icon.imageTintList = null
            } else {
                icon.setImageResource(R.drawable.ic_shizuku); icon.imageTintList = android.content.res.ColorStateList.valueOf(onCard)
            }
            status.text = shizukuSummary()
            button.text = shizukuButton()
        }
        refreshers.last()()
    }

    private fun onShizukuClicked() {
        when (ShizukuManager.status.value) {
            ShizukuManager.Status.NOT_INSTALLED -> startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/")))
            ShizukuManager.Status.NOT_RUNNING -> packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")?.let { startActivity(it) }
            ShizukuManager.Status.NO_PERMISSION -> ShizukuManager.requestPermission()
            ShizukuManager.Status.READY -> lifecycleScope.launch {
                val report = ShizukuManager.setupPermissions(this@SettingsActivity)
                MaterialAlertDialogBuilder(this@SettingsActivity).setTitle(R.string.setup_done).setMessage(report)
                    .setPositiveButton(R.string.ok, null).show()
                refreshers.forEach { it() }
            }
        }
    }

    private fun requestTile() {
        if (Build.VERSION.SDK_INT < 33) return
        val sbm = getSystemService(android.app.StatusBarManager::class.java)
        sbm.requestAddTileService(
            android.content.ComponentName(this, com.airplay.streamer.service.AirPlayTileService::class.java),
            getString(R.string.tile_label),
            android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_airplay_tile),
            mainExecutor,
        ) {}
    }

    private fun editSenderName() {
        val input = EditText(this).apply {
            setText(prefs.customSenderName)
            hint = prefs.senderName
        }
        val frame = FrameLayout(this).apply { setPadding(dp(24), dp(8), dp(24), 0); addView(input) }
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.sender_name))
            .setMessage(getString(R.string.sender_desc))
            .setView(frame)
            .setPositiveButton(R.string.ok) { _, _ ->
                prefs.customSenderName = input.text.toString()
                refreshers.forEach { it() }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun addManualDevice() {
        val input = EditText(this).apply {
            hint = getString(R.string.manual_connect_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(prefs.raw.getString(KEY_MANUAL_HOST, ""))
        }
        val frame = FrameLayout(this).apply { setPadding(dp(24), dp(8), dp(24), 0); addView(input) }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.manual_connect_title)
            .setView(frame)
            .setPositiveButton(R.string.save_manual_device) { _, _ ->
                val text = input.text.toString().trim()
                val host = text.substringBefore(":")
                val port = text.substringAfter(":", "5000").toIntOrNull() ?: 5000
                if (host.isEmpty()) return@setPositiveButton
                prefs.raw.edit()
                    .putString(KEY_MANUAL_HOST, text)
                    .putString("manual_device_host", host)
                    .putInt("manual_device_port", port)
                    .putBoolean("manual_device_pending", true)
                    .apply()
                Toast.makeText(this, getString(R.string.added_device, host, port), Toast.LENGTH_SHORT).show()
                finish()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ------------------------------------------------------------------ row builders

    private fun section(title: String) {
        container.addView(TextView(this).apply {
            text = title
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelLarge)
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorPrimary))
            setPadding(dp(24), dp(24), dp(24), dp(8))
        })
    }

    private fun row(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPaddingRelative(dp(24), dp(14), dp(20), dp(14))
        val ripple = android.util.TypedValue()
        context.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
        setBackgroundResource(ripple.resourceId)
    }

    private fun texts(parent: LinearLayout, title: String, summary: String): TextView {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(TextView(this).apply {
            text = title
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyLarge)
        })
        val sum = TextView(this).apply {
            text = summary
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
        }
        col.addView(sum)
        parent.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        return sum
    }

    private fun switch(title: String, summary: String, value: Boolean, onChange: (Boolean) -> Unit) {
        val r = row()
        texts(r, title, summary)
        val sw = MaterialSwitch(this).apply { isChecked = value; setOnCheckedChangeListener { _, c -> onChange(c) } }
        r.addView(sw, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dp(16) })
        r.setOnClickListener { sw.toggle() }
        container.addView(r)
    }

    private fun action(title: String, summary: () -> String, onClick: () -> Unit) {
        val r = row()
        val sum = texts(r, title, summary())
        refreshers += { sum.text = summary() }
        r.setOnClickListener { onClick() }
        container.addView(r)
    }

    private fun slider(
        title: String, summary: String, from: Float, to: Float, step: Float, value: Float,
        label: (Float) -> String, onChange: (Float) -> Unit,
    ) {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(14), dp(20), dp(4))
        }
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        texts(head, title, summary)
        val valueText = TextView(this).apply {
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelLarge)
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorPrimary))
            setPadding(dp(12), 0, 0, 0)
        }
        head.addView(valueText)
        col.addView(head)
        val sl = Slider(this).apply {
            valueFrom = from; valueTo = to; stepSize = step
            this.value = (Math.round(value / step) * step).coerceIn(from, to)
            labelBehavior = com.google.android.material.slider.LabelFormatter.LABEL_GONE
            isTickVisible = false
            addOnChangeListener { _, v, fromUser -> valueText.text = label(v); if (fromUser) onChange(v) }
        }
        valueText.text = label(sl.value)
        col.addView(sl)
        container.addView(col)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}

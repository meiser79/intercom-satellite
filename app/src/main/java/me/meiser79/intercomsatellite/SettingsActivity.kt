package me.meiser79.intercomsatellite

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.net.toUri
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.google.android.material.timepicker.MaterialTimePicker
import com.google.android.material.timepicker.TimeFormat
import java.io.ByteArrayOutputStream
import java.util.Locale
import org.json.JSONObject

class SettingsActivity : AppCompatActivity() {
    private val permissions = PermissionHelper(this)
    private lateinit var config: Config
    private lateinit var nameLayout: TextInputLayout
    private lateinit var keyLayout: TextInputLayout
    private lateinit var relayUrlLayout: TextInputLayout
    private lateinit var relayTokenLayout: TextInputLayout
    private lateinit var relaySlugLayout: TextInputLayout
    private lateinit var fieldRelayUrl: TextInputEditText
    private lateinit var fieldRelayToken: TextInputEditText
    private lateinit var fieldRelaySlug: TextInputEditText
    private lateinit var switchRelay: MaterialSwitch
    private lateinit var textRelayStatus: TextView
    private var showingImport = false
    private val handler = Handler(Looper.getMainLooper())
    private val relayTick =
        object : Runnable {
            override fun run() {
                bindRelayStatus()
                handler.postDelayed(this, 1000)
            }
        }

    private lateinit var fieldName: TextInputEditText
    private lateinit var fieldKey: TextInputEditText
    private lateinit var switchTls: MaterialSwitch
    private lateinit var switchAnnouncements: MaterialSwitch
    private lateinit var switchVideo: MaterialSwitch
    private lateinit var switchBoot: MaterialSwitch
    private lateinit var switchAndroidDnd: MaterialSwitch
    private lateinit var switchPushToTalk: MaterialSwitch
    private lateinit var switchSpeakerDefault: MaterialSwitch
    private lateinit var rowBattery: View
    private lateinit var rowRingtone: View
    private lateinit var rowQuiet: View
    private lateinit var rowFullScreen: View
    private lateinit var rowTheme: View
    private lateinit var rowVideoQuality: View
    private lateinit var rowExport: View
    private lateinit var rowImport: View
    private lateinit var rowVersion: View
    private lateinit var rowMaintainer: View
    private lateinit var rowGithub: View

    /** Name, key or TLS changed: the intercom restarts with them when the screen is left. */
    private var identityChanged = false

    /** Without a key the intercom never ran; the first key starts it. */
    private var firstSetup = false

    /** The slug as saved when the field last showed it. */
    private var shownSlug: String? = null

    private val exportFile =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) {
            if (it != null) exportTo(it)
        }
    private val importFile =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) {
            if (it != null) confirmImport(it)
        }
    private val ringtonePicker =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            if (result.resultCode != RESULT_OK || data == null) return@registerForActivityResult
            config.setAppRingtone(Ringtones.picked(data, Settings.System.DEFAULT_RINGTONE_URI))
            bindRows()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        config = Config(this)
        setContentView(R.layout.activity_settings)
        Ui.setupSubScreen(this, R.string.settings_title)
        Ui.applyBottomInsets(findViewById(R.id.scroll))

        nameLayout = findViewById(R.id.layout_name)
        keyLayout = findViewById(R.id.layout_key)
        fieldName = findViewById(R.id.field_name)
        fieldKey = findViewById(R.id.field_key)
        switchTls = findViewById(R.id.switch_tls)
        switchAnnouncements = findViewById(R.id.switch_announcements)
        switchVideo = findViewById(R.id.switch_video)
        switchBoot = findViewById(R.id.switch_boot)
        switchAndroidDnd = findViewById(R.id.switch_android_dnd)
        switchPushToTalk = findViewById(R.id.switch_push_to_talk)
        switchSpeakerDefault = findViewById(R.id.switch_speaker_default)
        rowVideoQuality = findViewById(R.id.row_video_quality)
        rowBattery = findViewById(R.id.row_battery)
        rowRingtone = findViewById(R.id.row_ringtone)
        rowQuiet = findViewById(R.id.row_quiet)
        rowFullScreen = findViewById(R.id.row_fullscreen)
        rowTheme = findViewById(R.id.row_theme)
        rowExport = findViewById(R.id.row_export)
        rowImport = findViewById(R.id.row_import)
        rowVersion = findViewById(R.id.row_version)
        rowMaintainer = findViewById(R.id.row_maintainer)
        rowGithub = findViewById(R.id.row_github)
        switchRelay = findViewById(R.id.switch_relay)
        relayUrlLayout = findViewById(R.id.layout_relay_url)
        relayTokenLayout = findViewById(R.id.layout_relay_token)
        fieldRelayUrl = findViewById(R.id.field_relay_url)
        fieldRelayToken = findViewById(R.id.field_relay_token)
        relaySlugLayout = findViewById(R.id.layout_relay_slug)
        fieldRelaySlug = findViewById(R.id.field_relay_slug)
        textRelayStatus = findViewById(R.id.text_relay_status)

        if (savedInstanceState == null) {
            fieldName.setText(config.name())
            fieldKey.setText(config.key())
            showSwitches()
            switchRelay.isChecked = config.relayEnabled()
            fieldRelayUrl.setText(config.relayUrl())
            fieldRelayToken.setText(config.relayToken())
            fieldRelaySlug.setText(config.relaySlug())
        } else {
            identityChanged = savedInstanceState.getBoolean("identityChanged")
        }
        firstSetup =
            config.key().isEmpty() || savedInstanceState?.getBoolean("firstSetup") == true

        // Every change is saved as it is made.
        fieldName.doAfterTextChanged { saveIdentity() }
        fieldKey.doAfterTextChanged { saveIdentity() }
        fieldRelayUrl.doAfterTextChanged { saveRelay() }
        fieldRelayToken.doAfterTextChanged { saveRelay() }
        fieldRelaySlug.doAfterTextChanged { saveRelay() }
        switchRelay.setOnCheckedChangeListener { _, _ -> saveRelay() }
        switchTls.setOnCheckedChangeListener { _, _ -> saveIdentity() }
        switchBoot.setOnCheckedChangeListener { _, on -> config.setAutoStart(on) }
        switchAnnouncements.setOnCheckedChangeListener { _, on -> config.setAcceptAnnouncements(on) }
        switchVideo.setOnCheckedChangeListener { _, on -> config.setVideo(on) }
        switchAndroidDnd.setOnCheckedChangeListener { _, on ->
            config.setFollowAndroidDnd(on)
            refreshEngine()
        }
        switchPushToTalk.setOnCheckedChangeListener { _, on -> config.setHandsFreeDefault(!on) }
        switchSpeakerDefault.setOnCheckedChangeListener { _, on -> config.setSpeakerDefault(on) }
    }

    /** The switches as the settings have them. */
    private fun showSwitches() {
        switchTls.isChecked = config.tls()
        switchAnnouncements.isChecked = config.acceptAnnouncements()
        switchVideo.isChecked = config.video()
        switchBoot.isChecked = config.autoStart()
        switchAndroidDnd.isChecked = config.followAndroidDnd()
        switchPushToTalk.isChecked = !config.handsFreeDefault()
        switchSpeakerDefault.isChecked = config.speakerDefault()
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putBoolean("identityChanged", identityChanged)
        out.putBoolean("firstSetup", firstSetup)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(relayTick)
        if (!identityChanged || isChangingConfigurations) return
        identityChanged = false
        if (IntercomService.instance?.engine != null) IntercomControl.reload(this)
        else if (firstSetup && config.key().isNotEmpty()) {
            firstSetup = false
            IntercomControl.enable(this, permissions)
        }
    }

    override fun onResume() {
        super.onResume()
        bindRows()
        handler.post(relayTick)
    }

    private fun bindRows() {
        // Background reception and calls on the lock screen only show while they are missing.
        rowBattery.visibility = if (SetupChecklist.batteryMissing(this)) View.VISIBLE else View.GONE
        Ui.bindRow(rowBattery, R.string.row_battery, getString(R.string.state_optimized)) {
            SetupChecklist.battery(this)
        }
        Ui.bindRow(
            rowRingtone,
            R.string.row_ringtone,
            Ringtones.title(this, config.appRingtone(), R.string.ringtone_default),
        ) {
            ringtonePicker.launch(
                Ringtones.picker(this, config.appRingtone(), Settings.System.DEFAULT_RINGTONE_URI)
            )
        }
        Ui.bindRow(
            rowQuiet,
            R.string.row_quiet,
            if (config.quietEnabled()) clock(config.quietStart()) + " – " + clock(config.quietEnd())
            else getString(R.string.state_off),
        ) {
            quietDialog()
        }
        rowFullScreen.visibility =
            if (SetupChecklist.fullScreenMissing(this)) View.VISIBLE else View.GONE
        Ui.bindRow(rowFullScreen, R.string.row_fullscreen, getString(R.string.state_not_allowed)) {
            SetupChecklist.fullScreen(this)
        }
        val qualityLabels = resources.getStringArray(R.array.video_quality_options)
        Ui.bindRow(rowVideoQuality, R.string.row_video_quality, qualityLabels[videoQualityIndex()]) {
            videoQualityDialog()
        }
        val themeLabels = resources.getStringArray(R.array.theme_options)
        Ui.bindRow(rowTheme, R.string.row_theme, themeLabels[themeIndex()]) { themeDialog() }
        Ui.bindRow(rowExport, R.string.row_export, getString(R.string.row_export_hint)) {
            exportFile.launch("intercom-satellite-settings.json")
        }
        Ui.bindRow(rowImport, R.string.row_import, getString(R.string.row_import_hint)) {
            importFile.launch(arrayOf("application/json", "application/octet-stream", "text/plain"))
        }
        for ((row, icon) in
            listOf(
                rowVersion to R.drawable.ic_info,
                rowMaintainer to R.drawable.ic_person,
                rowGithub to R.drawable.ic_github,
            )) {
            row.findViewById<ImageView>(R.id.row_icon).apply {
                setImageResource(icon)
                visibility = View.VISIBLE
            }
        }
        Ui.bindRow(rowVersion, R.string.row_version, versionName(), null)
        Ui.bindRow(rowMaintainer, R.string.row_maintainer, "Peter Meiser", null)
        Ui.bindRow(rowGithub, R.string.row_github, REPOSITORY) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, "https://$REPOSITORY".toUri()))
            } catch (e: ActivityNotFoundException) {
                // No browser: the address stays on screen.
            }
        }
    }

    private fun versionName(): String? =
        try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (e: PackageManager.NameNotFoundException) {
            ""
        }

    // ---------------------------------------------------------------- export and import

    private fun exportTo(uri: Uri) {
        try {
            (contentResolver.openOutputStream(uri, "wt") ?: throw Exception("No file")).use {
                it.write(
                    SettingsTransfer.export(config.prefs, config.key(), config.relayToken())
                        .toString(2)
                        .toByteArray(Charsets.UTF_8)
                )
            }
            Ui.toast(this, R.string.toast_export_done)
        } catch (e: Exception) {
            Ui.toast(this, R.string.toast_export_failed)
        }
    }

    private fun confirmImport(uri: Uri) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.import_title)
            .setMessage(R.string.import_message)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.import_action) { _, _ -> importFrom(uri) }
            .show()
    }

    private fun importFrom(uri: Uri) {
        try {
            (contentResolver.openInputStream(uri) ?: throw Exception("No file")).use { input ->
                // A settings file is a few kilobytes; anything past a megabyte is not one.
                val data = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val n = input.read(buffer)
                    if (n <= 0) break
                    data.write(buffer, 0, n)
                    if (data.size() > 1 shl 20) throw Exception("Too large")
                }
                val secrets =
                    SettingsTransfer.apply(config.prefs, JSONObject(data.toString(Charsets.UTF_8.name())))
                config.save(config.name(), secrets.key, config.tls())
                // A file from before the token went along keeps this phone's.
                config.saveRelay(
                    config.relayEnabled(), config.relayUrl(), secrets.relayToken.ifEmpty { config.relayToken() }, config.relaySlug(),
                )
            }
        } catch (e: Exception) {
            Ui.toast(this, R.string.toast_import_failed)
            return
        }
        // The screen shows the new values; the listeners find nothing changed to save again. The
        // relay's fields change one by one, so they wait until all of them show the file's.
        fieldName.setText(config.name())
        fieldKey.setText(config.key())
        showSwitches()
        showingImport = true
        switchRelay.isChecked = config.relayEnabled()
        fieldRelayUrl.setText(config.relayUrl())
        fieldRelayToken.setText(config.relayToken())
        fieldRelaySlug.setText(config.relaySlug())
        showingImport = false
        bindRows()
        identityChanged = true
        Shortcuts.update(this)
        KioskWidget.refreshAll(this)
        Ui.toast(this, R.string.toast_import_done)
        App.applyThemeMode(this)
    }

    // ---------------------------------------------------------------- save

    /** Saves name, key and TLS while both fields are valid; otherwise the field says why. */
    private fun saveIdentity() {
        val name = fieldName.text.toString().trim()
        val key = fieldKey.text.toString().trim()
        val nameOk = name.isNotEmpty() && name.length <= 48
        val keyOk = key.isNotEmpty() && key.length <= 4096
        nameLayout.error = if (nameOk) null else getString(R.string.error_name)
        keyLayout.error = if (keyOk) null else getString(R.string.error_key)
        if (!nameOk || !keyOk) return
        val tls = switchTls.isChecked
        if (name == config.name() && key == config.key() && tls == config.tls()) return
        try {
            config.save(name, key, tls)
            identityChanged = true
        } catch (e: Exception) {
            Ui.toast(this, R.string.toast_settings_save_failed)
        }
    }

    /** Saves the relay's settings while they are valid; the intercom restarts with them. */
    private fun saveRelay() {
        if (showingImport) return
        val on = switchRelay.isChecked
        val url = fieldRelayUrl.text.toString().trim()
        val token = fieldRelayToken.text.toString().trim()
        // Empty keeps what the gateway announced meanwhile.
        val slug = fieldRelaySlug.text.toString().trim().ifEmpty { config.relaySlug() }
        val slugOk = slug.isEmpty() || slug.matches(Regex("[a-z0-9_]+"))
        relaySlugLayout.error = if (slugOk) null else getString(R.string.error_relay_slug)
        val urlOk = if (url.isEmpty()) !on else RelayClient.validUrl(url)
        val tokenOk = !on || token.isNotEmpty()
        relayUrlLayout.error = if (urlOk) null else getString(R.string.error_relay_url)
        relayTokenLayout.error = if (tokenOk) null else getString(R.string.error_relay_token)
        if (!urlOk || !tokenOk || !slugOk) return
        if (on == config.relayEnabled() &&
            url == config.relayUrl() &&
            token == config.relayToken() &&
            slug == config.relaySlug()
        ) return
        try {
            config.saveRelay(on, url, token, slug)
            identityChanged = true
        } catch (e: Exception) {
            Ui.toast(this, R.string.toast_settings_save_failed)
        }
        bindRelayStatus()
    }

    private fun bindRelayStatus() {
        // The gateway may announce its slug while the settings are open; show it unless the user
        // is typing in the field.
        val slug = config.relaySlug()
        if (slug != shownSlug) {
            if (shownSlug != null && !fieldRelaySlug.hasFocus()) fieldRelaySlug.setText(slug)
            shownSlug = slug
        }
        if (!config.relayEnabled()) {
            textRelayStatus.setText(R.string.relay_off)
            return
        }
        val engine = IntercomService.instance?.engine
        val r = engine?.relay
        if (r == null || identityChanged) {
            textRelayStatus.setText(R.string.relay_waiting)
            return
        }
        if (r.state() == RelayClient.State.PAUSED) {
            textRelayStatus.setText(R.string.relay_paused)
            return
        }
        if (r.state() == RelayClient.State.CONNECTED) {
            val kiosks = engine.relayKiosks
            val port = r.port()
            textRelayStatus.text =
                if (port == 0)
                    resources.getQuantityString(R.plurals.relay_connected_no_port, kiosks, kiosks)
                else resources.getQuantityString(R.plurals.relay_connected, kiosks, kiosks, port)
            return
        }
        textRelayStatus.text =
            when (r.problem()) {
                RelayClient.Problem.NONE -> getString(R.string.relay_connecting)
                RelayClient.Problem.TOKEN -> getString(R.string.relay_err_token)
                RelayClient.Problem.NO_SLUG -> getString(R.string.relay_err_no_slug)
                RelayClient.Problem.NO_GATEWAY -> getString(R.string.relay_err_no_gateway)
                RelayClient.Problem.KEY -> getString(R.string.relay_err_key)
                RelayClient.Problem.REFUSED -> getString(R.string.relay_err_refused)
                RelayClient.Problem.HA_UNREACHABLE -> getString(R.string.relay_err_ha_unreachable)
                RelayClient.Problem.HA_TLS -> getString(R.string.relay_err_ha_tls)
                RelayClient.Problem.HA_HTTP -> getString(R.string.relay_err_ha_http, r.detail())
                RelayClient.Problem.HA_SILENT -> getString(R.string.relay_err_ha_silent)
                RelayClient.Problem.HA_CLOSED -> getString(R.string.relay_err_ha_closed)
                RelayClient.Problem.HA_ERROR -> getString(R.string.relay_err_ha_error)
                RelayClient.Problem.GATEWAY_SILENT -> getString(R.string.relay_err_gateway_silent)
                RelayClient.Problem.GATEWAY_FAILED -> getString(R.string.relay_err_gateway_failed)
                RelayClient.Problem.OTHER -> getString(R.string.relay_err_other, r.detail())
            }
    }

    /** Settings the running intercom reads as it goes; the home screen and tiles show them. */
    private fun refreshEngine() {
        IntercomService.instance?.engine?.changed()
    }

    // ---------------------------------------------------------------- video

    private fun videoQualityIndex(): Int =
        VIDEO_QUALITY_VALUES.indexOf(config.videoQuality()).let { if (it < 0) 1 else it }

    private fun videoQualityDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.row_video_quality)
            .setSingleChoiceItems(R.array.video_quality_options, videoQualityIndex()) { d, which ->
                config.setVideoQuality(VIDEO_QUALITY_VALUES[which])
                d.dismiss()
                bindRows()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ---------------------------------------------------------------- theme

    private fun themeIndex(): Int = THEME_VALUES.indexOf(config.themeMode()).coerceAtLeast(0)

    private fun themeDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.row_theme)
            .setSingleChoiceItems(resources.getStringArray(R.array.theme_options), themeIndex()) {
                dialog,
                choice ->
                config.setThemeMode(THEME_VALUES[choice])
                dialog.dismiss()
                App.applyThemeMode(this) // recreates visible activities
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ---------------------------------------------------------------- quiet hours

    private fun quietDialog() {
        val content = LayoutInflater.from(this).inflate(R.layout.dialog_quiet_hours, null)
        val enabled = content.findViewById<MaterialSwitch>(R.id.switch_quiet)
        val from = content.findViewById<MaterialButton>(R.id.btn_quiet_start)
        val until = content.findViewById<MaterialButton>(R.id.btn_quiet_end)
        val dayGroup = content.findViewById<ChipGroup>(R.id.day_group)
        val exceptionsButton = content.findViewById<MaterialButton>(R.id.btn_quiet_exceptions)

        enabled.isChecked = config.quietEnabled()
        var start = config.quietStart()
        var end = config.quietEnd()
        from.text = getString(R.string.quiet_from, clock(start))
        until.text = getString(R.string.quiet_until, clock(end))
        from.setOnClickListener {
            pickTime(start) {
                start = it
                from.text = getString(R.string.quiet_from, clock(start))
            }
        }
        until.setOnClickListener {
            pickTime(end) {
                end = it
                until.text = getString(R.string.quiet_until, clock(end))
            }
        }

        val days = resources.getStringArray(R.array.weekdays_short)
        val mask = config.quietDays()
        for (i in days.indices) {
            val chip = LayoutInflater.from(this).inflate(R.layout.chip_choice, dayGroup, false) as Chip
            chip.text = days[i]
            chip.isChecked = mask and (1 shl i) != 0
            dayGroup.addView(chip)
        }

        val exceptions = HashSet(config.exceptions())
        exceptionsButton.setOnClickListener { chooseExceptions(exceptions) }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.row_quiet)
            .setView(content)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.save) { _, _ ->
                var daysMask = 0
                for (i in 0 until dayGroup.childCount)
                    if ((dayGroup.getChildAt(i) as Chip).isChecked) daysMask = daysMask or (1 shl i)
                config.saveQuietHours(enabled.isChecked, daysMask, start, end, exceptions)
                bindRows()
            }
            .show()
    }

    private fun pickTime(minutes: Int, changed: (Int) -> Unit) {
        val picker =
            MaterialTimePicker.Builder()
                .setTitleText(R.string.pick_time)
                .setTimeFormat(TimeFormat.CLOCK_24H)
                .setHour(minutes / 60)
                .setMinute(minutes % 60)
                .setInputMode(MaterialTimePicker.INPUT_MODE_CLOCK)
                .build()
        picker.addOnPositiveButtonClickListener { changed(picker.hour * 60 + picker.minute) }
        picker.show(supportFragmentManager, "time_picker")
    }

    private fun chooseExceptions(exceptions: MutableSet<String>) {
        val known = config.known()
        val ids = ArrayList<String>()
        val names = ArrayList<String>()
        for (i in 0 until known.length()) {
            val p = known.optJSONObject(i) ?: continue
            if (p.optString("id").isEmpty()) continue
            ids.add(p.optString("id"))
            names.add(config.display(Peer.from(p, p.optString("host"))))
        }
        if (ids.isEmpty()) {
            Ui.toast(this, R.string.toast_connect_kiosk_first)
            return
        }
        val selected = BooleanArray(ids.size) { ids[it] in exceptions }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.quiet_exceptions_title)
            .setMultiChoiceItems(names.toTypedArray(), selected) { _, i, on ->
                if (on) exceptions.add(ids[i]) else exceptions.remove(ids[i])
            }
            .setPositiveButton(R.string.done, null)
            .show()
    }

    private companion object {
        val THEME_VALUES = arrayOf("system", "light", "dark")
        val VIDEO_QUALITY_VALUES = arrayOf("low", "medium", "high")
        const val REPOSITORY = "github.com/meiser79/intercom-satellite"

        fun clock(minutes: Int): String =
            String.format(Locale.ROOT, "%02d:%02d", minutes / 60, minutes % 60)
    }
}

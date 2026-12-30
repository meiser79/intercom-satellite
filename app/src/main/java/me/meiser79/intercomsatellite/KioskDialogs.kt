package me.meiser79.intercomsatellite

import android.app.Activity
import android.content.Intent
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputLayout
import java.time.ZonedDateTime

/**
 * Dialogs of the home screen: adding, editing and explaining kiosks, snooze and announcement
 * targets.
 */
internal class KioskDialogs(
    private val activity: AppCompatActivity,
    private val config: Config,
    private val host: Host,
) {
    interface Host {
        fun engine(): Engine?

        fun startAnnouncement(members: Set<String>?, title: String)

        /** Listens to the kiosk's room as a baby monitor. */
        fun openMonitor(p: Peer)

        /** Something visible changed (alias, favorite, DND ...); re-render on the next tick. */
        fun invalidate()
    }

    /** Receives the ringtone picked for the kiosk being edited. */
    private var ringtonePicked: ((Intent) -> Unit)? = null

    private val ringtonePicker =
        activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            val data = it.data
            if (it.resultCode == Activity.RESULT_OK && data != null) ringtonePicked?.invoke(data)
        }

    fun addPeer() {
        val content = LayoutInflater.from(activity).inflate(R.layout.dialog_text_input, null)
        val layout = content.findViewById<TextInputLayout>(R.id.input_layout)
        val input = content.findViewById<EditText>(R.id.input_field)
        layout.hint = activity.getString(R.string.field_address)
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.add_kiosk)
            .setMessage(R.string.add_kiosk_message)
            .setView(content)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.add) { _, _ ->
                val e = host.engine() ?: return@setPositiveButton
                try {
                    e.add(input.text.toString().trim())
                } catch (ex: Exception) {
                    Ui.toast(activity, ex.message.toString())
                }
            }
            .show()
    }

    /** The kiosk menu while it is open, so a baby monitor announced meanwhile shows in it. */
    private class Open(val dialog: AlertDialog, val peer: Peer, val monitor: Boolean)

    private var open: Open? = null

    /** The baby monitor first, where the kiosk's plugin answers; the kiosk listened to keeps it. */
    private fun hasMonitor(e: Engine, p: Peer): Boolean =
        e.monitor.peer?.id == p.id ||
            p.babyMonitor != BabyMonitor.Probe.NONE ||
            (p.id.isNotEmpty() && e.peers.values.any { it.id == p.id && it.babyMonitor != BabyMonitor.Probe.NONE })

    private fun options(p: Peer, monitor: Boolean): List<String> =
        listOfNotNull(
            if (monitor) activity.getString(R.string.monitor_action) else null,
            activity.getString(if (config.favorite(p.id)) R.string.favorite_remove else R.string.favorite_add),
            activity.getString(R.string.edit_kiosk),
            activity.getString(R.string.remove_kiosk),
        )

    /** The engine changed: an open kiosk menu gains or loses its baby monitor entry. */
    fun refresh(e: Engine?) {
        val o = open ?: return
        if (e == null || !o.dialog.isShowing) return
        if (hasMonitor(e, o.peer) == o.monitor) return
        // Opened anew in place, in the dialog's own look, with the entry it gains or loses.
        open = null
        o.dialog.dismiss()
        roomOptions(e, o.peer)
    }

    fun roomOptions(e: Engine, p: Peer) {
        val monitor = hasMonitor(e, p)
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(config.display(p))
            .setItems(options(p, monitor).toTypedArray()) { _, chosen ->
                if (monitor && chosen == 0) {
                    host.openMonitor(p)
                    return@setItems
                }
                val which = if (monitor) chosen - 1 else chosen
                when {
                    which == 0 -> {
                        config.setFavorite(p.id, !config.favorite(p.id))
                        Shortcuts.update(activity)
                        host.invalidate()
                    }
                    which == 1 -> editRoom(p)
                    p.manual ->
                        MaterialAlertDialogBuilder(activity)
                            .setMessage(R.string.remove_kiosk_confirm)
                            .setNegativeButton(R.string.cancel, null)
                            .setPositiveButton(R.string.remove) { _, _ -> e.remove(p) }
                            .show()
                    else -> Ui.toast(activity, R.string.toast_auto_peers)
                }
            }
            .create()
        open = Open(dialog, p, monitor)
        dialog.setOnDismissListener { if (open?.dialog === dialog) open = null }
        dialog.show()
    }

    private fun editRoom(p: Peer) {
        val content = LayoutInflater.from(activity).inflate(R.layout.dialog_edit_room, null)
        val name = content.findViewById<EditText>(R.id.input_field)
        name.setText(config.alias(p.id))
        val group = content.findViewById<ChipGroup>(R.id.glyph_group)
        val current = config.icon(p.id)
        for (glyph in RoomIcons.NAMES) {
            val chip =
                LayoutInflater.from(activity).inflate(R.layout.chip_icon_choice, group, false)
                    as Chip
            chip.id = View.generateViewId()
            chip.setChipIconResource(RoomIcons.drawable(glyph))
            chip.contentDescription = activity.getString(RoomIcons.label(glyph))
            chip.tooltipText = chip.contentDescription
            chip.tag = glyph
            group.addView(chip)
            if (glyph == current) group.check(chip.id)
        }
        var ringtone: String? = config.ringtone(p.id)
        val ringtoneButton = content.findViewById<MaterialButton>(R.id.ringtone_button)
        ringtoneButton.text = ringtoneTitle(ringtone)
        ringtonePicked = { data ->
            ringtone = Ringtones.picked(data, Ringtones.appFallback(config))
            ringtoneButton.text = ringtoneTitle(ringtone)
        }
        ringtoneButton.setOnClickListener {
            ringtonePicker.launch(Ringtones.picker(activity, ringtone, Ringtones.appFallback(config)))
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.edit_kiosk)
            .setView(content)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.save) { _, _ ->
                val alias = name.text.toString().trim()
                if (alias.length > 40) {
                    Ui.toast(activity, R.string.toast_name_too_long)
                    return@setPositiveButton
                }
                val checked = group.findViewById<Chip>(group.checkedChipId)
                val glyph = if (checked == null) current else checked.tag as String
                config.setAliasAndIcon(p.id, alias, glyph)
                config.setRingtone(p.id, ringtone)
                KioskWidget.refreshAll(activity)
                host.invalidate()
            }
            .show()
    }

    private fun ringtoneTitle(choice: String?): String {
        if (choice != null) return Ringtones.title(activity, choice, R.string.ringtone_app)
        // The kiosk follows the app's ringtone; name it, so a change there shows here too.
        return activity.getString(
            R.string.ringtone_app_named,
            Ringtones.title(activity, config.appRingtone(), R.string.ringtone_default),
        )
    }

    fun snooze() {
        val labels = activity.resources.getStringArray(R.array.snooze_options)
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.dnd_snooze)
            .setItems(labels) { _, choice ->
                if (choice == 3) {
                    config.setDnd(true)
                } else {
                    val until =
                        if (choice == 2)
                            ZonedDateTime.now()
                                .plusDays(1)
                                .withHour(7)
                                .withMinute(0)
                                .withSecond(0)
                                .withNano(0)
                                .toInstant()
                                .toEpochMilli()
                        else System.currentTimeMillis() + (if (choice == 0) 30 else 120) * 60_000L
                    config.snoozeUntil(until)
                }
                host.engine()?.changed()
                host.invalidate()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    fun chooseAnnouncement() {
        val groups = RoomGroups(config.prefs).list()
        val labels =
            listOf(
                activity.getString(R.string.announce_all),
                activity.getString(R.string.announce_select),
            ) +
                groups.map {
                    activity.resources.getQuantityString(
                        R.plurals.announce_group_label,
                        it.members.size,
                        it.name,
                        it.members.size,
                    )
                }
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.announce_to)
            .setItems(labels.toTypedArray()) { _, choice ->
                when (choice) {
                    0 -> host.startAnnouncement(null, activity.getString(R.string.announce_title_all))
                    1 -> selectAnnouncementPeers()
                    else -> {
                        val group = groups[choice - 2]
                        host.startAnnouncement(group.members, group.name)
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun selectAnnouncementPeers() {
        val e = host.engine() ?: return
        val peers =
            Peers.sorted(e, config).filter { it.ready && it.id.isNotEmpty() }.distinctBy { it.id }
        if (peers.isEmpty()) {
            Ui.toast(activity, R.string.toast_no_peer_ready)
            return
        }
        val labels = peers.map { config.display(it) }.toTypedArray()
        val selected = LinkedHashSet<String>()
        val dialog =
            MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.announce_select)
                .setMultiChoiceItems(labels, BooleanArray(labels.size)) { _, i, on ->
                    if (on) selected.add(peers[i].id) else selected.remove(peers[i].id)
                }
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.start_announcement, null)
                .create()
        // Own click listener so an invalid selection keeps the dialog open.
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (selected.isEmpty() || selected.size > RoomGroups.MAX_MEMBERS) {
                    Ui.toast(activity, R.string.toast_select_1_32)
                    return@setOnClickListener
                }
                dialog.dismiss()
                host.startAnnouncement(
                    selected,
                    activity.getString(R.string.announce_title_selected),
                )
            }
        }
        dialog.show()
    }

    fun explain(p: Peer) {
        val hint =
            when (p.status) {
                Peer.Status.KEY_MISMATCH -> R.string.explain_key
                Peer.Status.TLS_MISMATCH -> R.string.explain_tls
                else -> R.string.explain_default
            }
        MaterialAlertDialogBuilder(activity)
            .setTitle(config.display(p))
            .setMessage(activity.getString(p.status.label) + "\n\n" + activity.getString(hint))
            .setPositiveButton(R.string.ok, null)
            .show()
    }
}

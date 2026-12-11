package me.meiser79.intercomsatellite

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton

/** Room groups: named sets of kiosks that can be addressed together by an announcement. */
class GroupsActivity : AppCompatActivity() {
    private lateinit var config: Config
    private lateinit var list: LinearLayout
    private lateinit var emptyHint: View

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        config = Config(this)
        setContentView(R.layout.activity_groups)
        Ui.setupSubScreen(this, R.string.groups_title)
        Ui.applyBottomInsets(findViewById(R.id.scroll))
        list = findViewById(R.id.group_list)
        emptyHint = findViewById(R.id.groups_empty)
        val fab = findViewById<ExtendedFloatingActionButton>(R.id.fab_add_group)
        Ui.applyFabInsets(fab)
        fab.setOnClickListener { editGroup(null) }
        render()
    }

    private fun render() {
        list.removeAllViews()
        val groups = RoomGroups(config.prefs).list()
        emptyHint.visibility = if (groups.isEmpty()) View.VISIBLE else View.GONE
        for (group in groups) {
            val row = LayoutInflater.from(this).inflate(R.layout.item_group, list, false)
            row.findViewById<TextView>(R.id.group_name).text = group.name
            row.findViewById<TextView>(R.id.group_members).text =
                group.members.joinToString(", ") { config.peerName(it) }
            row.findViewById<View>(R.id.group_edit).setOnClickListener { editGroup(group) }
            row.findViewById<View>(R.id.group_delete).setOnClickListener { confirmDelete(group) }
            list.addView(row)
        }
    }

    private fun confirmDelete(group: RoomGroups.Group) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.group_delete_title)
            .setMessage(getString(R.string.group_delete_message, group.name))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                RoomGroups(config.prefs).remove(group.id)
                AnnounceWidget.refreshAll(this)
                render()
            }
            .show()
    }

    private fun editGroup(group: RoomGroups.Group?) {
        val known = LinkedHashMap<String, String>()
        val saved = config.known()
        for (i in 0 until saved.length()) {
            val id = saved.optJSONObject(i)?.optString("id") ?: continue
            if (id.isNotEmpty()) known[id] = config.peerName(id)
        }
        group?.members?.forEach { known.putIfAbsent(it, config.peerName(it)) }
        if (known.isEmpty()) {
            Ui.toast(this, R.string.toast_connect_kiosk_first)
            return
        }
        val ids = known.keys.sortedBy { known[it] }

        val content = LayoutInflater.from(this).inflate(R.layout.dialog_edit_group, null)
        val name = content.findViewById<EditText>(R.id.input_field)
        if (group != null) name.setText(group.name)
        val chips = content.findViewById<ChipGroup>(R.id.member_group)
        val preselected = group?.members ?: emptySet()
        for (id in ids) {
            val chip = LayoutInflater.from(this).inflate(R.layout.chip_choice, chips, false) as Chip
            chip.text = known[id]
            chip.tag = id
            chip.isChecked = id in preselected
            chips.addView(chip)
        }

        val dialog =
            MaterialAlertDialogBuilder(this)
                .setTitle(if (group == null) R.string.group_create_title else R.string.group_edit_title)
                .setView(content)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.save, null)
                .create()
        // Own click listener so validation errors keep the dialog open.
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val selected = LinkedHashSet<String>()
                for (i in 0 until chips.childCount) {
                    val chip = chips.getChildAt(i) as Chip
                    if (chip.isChecked) selected.add(chip.tag as String)
                }
                try {
                    RoomGroups(config.prefs).save(group?.id, name.text.toString(), selected)
                    dialog.dismiss()
                    AnnounceWidget.refreshAll(this)
                    render()
                } catch (ex: RoomGroups.Invalid) {
                    Ui.toast(this, ex.messageRes)
                }
            }
        }
        dialog.show()
    }
}

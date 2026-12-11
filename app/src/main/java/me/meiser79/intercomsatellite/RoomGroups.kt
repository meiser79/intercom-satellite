package me.meiser79.intercomsatellite

import android.content.SharedPreferences
import androidx.core.content.edit
import java.util.Locale
import java.util.UUID
import org.json.JSONArray

/** Local groups refer to kiosk identities, so IP and room-name changes keep membership. */
class RoomGroups(private val prefs: SharedPreferences) {
    /** Invalid group input; carries a user-facing message resource. */
    class Invalid(val messageRes: Int) :
        IllegalArgumentException("Invalid group (string resource $messageRes)")

    class Group(val id: String, val name: String, members: Collection<String>) {
        val members: Set<String> = java.util.Collections.unmodifiableSet(LinkedHashSet(members))
    }

    fun list(): MutableList<Group> {
        val groups = ArrayList<Group>()
        try {
            val data = JSONArray(prefs.getString("roomGroups", "[]"))
            for (i in 0 until data.length()) {
                val item = data.optJSONObject(i) ?: continue
                val id = item.optString("id")
                val name = item.optString("name")
                val saved = item.optJSONArray("members")
                val members = LinkedHashSet<String>()
                if (saved != null)
                    for (n in 0 until saved.length()) {
                        val member = saved.optString(n)
                        if (member.isNotEmpty()) members.add(member)
                    }
                if (id.isNotEmpty() && name.isNotEmpty()) groups.add(Group(id, name, members))
            }
        } catch (ignored: Exception) {
        }
        groups.sortBy { it.name.lowercase(Locale.ROOT) }
        return groups
    }

    fun save(id: String?, name: String, members: Collection<String?>): Group {
        val trimmed = name.trim()
        if (trimmed.isEmpty() || trimmed.length > 40) throw Invalid(R.string.error_group_name)
        val unique = members.filterNotNullTo(LinkedHashSet()).apply { remove("") }
        if (unique.isEmpty() || unique.size > MAX_MEMBERS) throw Invalid(R.string.toast_select_1_32)
        val groups = list()
        if (groups.any { it.id != id && it.name.equals(trimmed, ignoreCase = true) })
            throw Invalid(R.string.error_group_exists)
        val groupId = id ?: UUID.randomUUID().toString()
        groups.removeAll { it.id == groupId }
        val group = Group(groupId, trimmed, unique)
        groups.add(group)
        write(groups)
        return group
    }

    fun remove(id: String) {
        val groups = list()
        groups.removeAll { it.id == id }
        write(groups)
    }

    private fun write(groups: List<Group>) {
        val data = JSONArray()
        for (group in groups)
            data.put(
                Wire.obj("id", group.id, "name", group.name, "members", JSONArray(group.members))
            )
        prefs.edit { putString("roomGroups", data.toString()) }
    }

    companion object {
        const val MAX_MEMBERS = 32
    }
}

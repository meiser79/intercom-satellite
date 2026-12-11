package me.meiser79.intercomsatellite

/**
 * The symbols a kiosk can be given, stored by name. Versions before 2.0.3 stored a character
 * instead; those map onto the nearest symbol.
 */
internal object RoomIcons {
    val NAMES =
        arrayOf(
            "home", "living", "kitchen", "dining", "bedroom", "kids",
            "office", "bath", "entrance", "garage", "garden", "stairs",
            "phone", "tablet", "computer",
        )
    private val DRAWABLES =
        intArrayOf(
            R.drawable.ic_room_home,
            R.drawable.ic_room_living,
            R.drawable.ic_room_kitchen,
            R.drawable.ic_room_dining,
            R.drawable.ic_room_bedroom,
            R.drawable.ic_room_kids,
            R.drawable.ic_room_office,
            R.drawable.ic_room_bath,
            R.drawable.ic_room_entrance,
            R.drawable.ic_room_garage,
            R.drawable.ic_room_garden,
            R.drawable.ic_room_stairs,
            R.drawable.ic_room_phone,
            R.drawable.ic_room_tablet,
            R.drawable.ic_room_computer,
        )
    private val LABELS =
        intArrayOf(
            R.string.room_icon_home,
            R.string.room_icon_living,
            R.string.room_icon_kitchen,
            R.string.room_icon_dining,
            R.string.room_icon_bedroom,
            R.string.room_icon_kids,
            R.string.room_icon_office,
            R.string.room_icon_bath,
            R.string.room_icon_entrance,
            R.string.room_icon_garage,
            R.string.room_icon_garden,
            R.string.room_icon_stairs,
            R.string.room_icon_phone,
            R.string.room_icon_tablet,
            R.string.room_icon_computer,
        )

    /** The symbol's name for a stored value, old characters included; unknown ones are home. */
    fun name(stored: String?): String =
        when (stored) {
            "♪", "✦" -> "living"
            "☼" -> "garden"
            in NAMES -> stored!!
            else -> NAMES[0]
        }

    fun drawable(stored: String?): Int = DRAWABLES[index(stored)]

    fun label(stored: String?): Int = LABELS[index(stored)]

    private fun index(stored: String?): Int = NAMES.indexOf(name(stored)).coerceAtLeast(0)
}

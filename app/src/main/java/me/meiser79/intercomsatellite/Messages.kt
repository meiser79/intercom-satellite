package me.meiser79.intercomsatellite

import android.content.Context
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes

/**
 * Localized texts for code that has no Activity (engine, services, telecom callbacks). Unit tests
 * subclass it to supply texts without an Android Context.
 */
internal open class Messages(private val context: Context?) {
    open fun get(@StringRes id: Int, vararg args: Any?): String =
        if (args.isEmpty()) context!!.getString(id) else context!!.getString(id, *args)

    open fun plural(@PluralsRes id: Int, count: Int, vararg args: Any?): String =
        context!!.resources.getQuantityString(id, count, *args)
}

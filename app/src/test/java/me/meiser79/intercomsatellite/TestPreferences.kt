package me.meiser79.intercomsatellite

import android.content.SharedPreferences
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.ArgumentMatchers.nullable
import org.mockito.Mockito.RETURNS_DEFAULTS
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

/** In-memory persisted values shared by fresh Config/RoomGroups instances. */
internal object TestPreferences {
    fun create(): SharedPreferences {
        val values = HashMap<String, Any?>()
        val prefs = mock(SharedPreferences::class.java)
        `when`(prefs.contains(anyString())).thenAnswer { values.containsKey(it.getArgument(0)) }
        `when`(prefs.all).thenAnswer { HashMap(values) }
        `when`(prefs.getString(anyString(), nullable(String::class.java))).thenAnswer {
            values.getOrDefault(it.getArgument(0), it.getArgument(1))
        }
        `when`(prefs.getBoolean(anyString(), anyBoolean())).thenAnswer {
            values.getOrDefault(it.getArgument(0), it.getArgument(1))
        }
        `when`(prefs.getLong(anyString(), anyLong())).thenAnswer {
            values.getOrDefault(it.getArgument(0), it.getArgument(1))
        }
        `when`(prefs.getInt(anyString(), anyInt())).thenAnswer {
            values.getOrDefault(it.getArgument(0), it.getArgument(1))
        }
        `when`(prefs.getStringSet(anyString(), nullable(Set::class.java) as Set<String>?)).thenAnswer {
            values.getOrDefault(it.getArgument(0), it.getArgument(1))
        }
        `when`(prefs.edit()).thenAnswer {
            val pending = HashMap<String, Any?>()
            mock(SharedPreferences.Editor::class.java) { invocation ->
                val method = invocation.method.name
                when {
                    method.startsWith("put") -> {
                        pending[invocation.getArgument(0)] = invocation.getArgument(1)
                        invocation.mock
                    }
                    method == "remove" -> {
                        pending[invocation.getArgument(0)] = null
                        invocation.mock
                    }
                    method == "apply" || method == "commit" -> {
                        pending.forEach { (key, value) ->
                            if (value == null) values.remove(key) else values[key] = value
                        }
                        if (method == "commit") true else null
                    }
                    else -> RETURNS_DEFAULTS.answer(invocation)
                }
            }
        }
        return prefs
    }
}

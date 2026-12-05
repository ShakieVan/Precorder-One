package com.precorderone

import androidx.preference.PreferenceManager
import androidx.test.platform.app.InstrumentationRegistry

/**
 * Tests run in the app somebody uses on that phone. What they change in its settings is put back when they are
 * done, so the app is found the way it was left.
 */
internal object KeptSettings {
    fun <T> restoringAfter(block: () -> T): T {
        val preferences = PreferenceManager.getDefaultSharedPreferences(InstrumentationRegistry.getInstrumentation().targetContext)
        val before = HashMap(preferences.all)
        try {
            return block()
        } finally {
            val editor = preferences.edit().clear()
            before.forEach { (key, value) ->
                when (value) {
                    is Boolean -> editor.putBoolean(key, value)
                    is String -> editor.putString(key, value)
                    is Int -> editor.putInt(key, value)
                    is Long -> editor.putLong(key, value)
                    is Float -> editor.putFloat(key, value)
                    is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
                }
            }
            editor.commit()
        }
    }
}

package com.dualcampip.app.teleprompter

import android.content.Context

/** Persists the teleprompter script locally. No upload, same as the rest of the app. */
class ScriptStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(): String = prefs.getString(KEY_SCRIPT, "").orEmpty()

    fun save(script: String) {
        prefs.edit().putString(KEY_SCRIPT, script).apply()
    }

    private companion object {
        const val PREFS = "teleprompter"
        const val KEY_SCRIPT = "script"
    }
}

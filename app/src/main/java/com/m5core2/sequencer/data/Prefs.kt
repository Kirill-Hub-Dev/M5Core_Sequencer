package com.m5core2.sequencer.data

import android.content.Context

class Prefs(context: Context) {
    private val prefs = context.getSharedPreferences("m5_sequencer_prefs", Context.MODE_PRIVATE)

    var controllerHost: String
        get() = prefs.getString(KEY_HOST, DEFAULT_HOST).orEmpty().trim()
        set(value) = prefs.edit().putString(KEY_HOST, value.trim()).apply()

    var controllerPort: Int
        get() = prefs.getInt(KEY_PORT, DEFAULT_PORT)
        set(value) = prefs.edit().putInt(KEY_PORT, value.coerceIn(1, 65535)).apply()

    var firebaseBucket: String
        get() = prefs.getString(KEY_BUCKET, DEFAULT_BUCKET).orEmpty().trim()
            .ifEmpty { DEFAULT_BUCKET }
        set(value) {
            val clean = value.trim()
                .removePrefix("gs://")
                .trimEnd('/')
                .ifEmpty { DEFAULT_BUCKET }
            prefs.edit().putString(KEY_BUCKET, clean).apply()
        }

    var controllerDownloadsSelf: Boolean
        get() = prefs.getBoolean(KEY_CONTROLLER_DOWNLOADS_SELF, false)
        set(value) = prefs.edit().putBoolean(KEY_CONTROLLER_DOWNLOADS_SELF, value).apply()

    companion object {
        const val DEFAULT_HOST = "m5sequencer.local"
        const val DEFAULT_PORT = 80
        const val DEFAULT_BUCKET = "sequencer-69e14.firebasestorage.app"

        private const val KEY_HOST = "controller_host"
        private const val KEY_PORT = "controller_port"
        private const val KEY_BUCKET = "firebase_bucket"
        private const val KEY_CONTROLLER_DOWNLOADS_SELF = "controller_downloads_self"
    }
}

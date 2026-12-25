package com.airplay.streamer.util

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import androidx.core.content.ContextCompat

// Before Android 13, AppCompat localizes activities but not services or receivers.
object AppLanguage {
    @Volatile private var localized: Context? = null

    @Synchronized
    fun onSelection(context: Context, tag: String) {
        val app = context.applicationContext
        localized = if (tag.isEmpty()) app else app.createConfigurationContext(
            Configuration().apply { setLocales(LocaleList.forLanguageTags(tag)) }
        )
    }

    fun context(base: Context): Context {
        if (Build.VERSION.SDK_INT >= 33) return base
        return localized ?: synchronized(this) {
            localized ?: ContextCompat.getContextForLanguage(base.applicationContext).also { localized = it }
        }
    }
}

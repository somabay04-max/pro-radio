package com.pro.radio

import android.content.Context
import android.content.SharedPreferences

/** Session + settings. Login is remembered; toggles default ON (Ahmed). */
class Prefs(context: Context) {
    private val sp: SharedPreferences =
        context.getSharedPreferences("pro_radio", Context.MODE_PRIVATE)

    var server: String
        get() = sp.getString("server", "") ?: ""
        set(v) = sp.edit().putString("server", v).apply()
    var token: String
        get() = sp.getString("token", "") ?: ""
        set(v) = sp.edit().putString("token", v).apply()
    var name: String
        get() = sp.getString("name", "") ?: ""
        set(v) = sp.edit().putString("name", v).apply()
    var role: String
        get() = sp.getString("role", "worker") ?: "worker"
        set(v) = sp.edit().putString("role", v).apply()
    var phone: String
        get() = sp.getString("phone", "") ?: ""
        set(v) = sp.edit().putString("phone", v).apply()
    /** Last channel (incl. private team / DM) — reconnect returns here. */
    var lastChannel: String
        get() = sp.getString("lastChannel", "general") ?: "general"
        set(v) = sp.edit().putString("lastChannel", v).apply()
    var lastChannelLabel: String
        get() = sp.getString("lastChannelLabel", "العامة") ?: "العامة"
        set(v) = sp.edit().putString("lastChannelLabel", v).apply()

    var beepsOn: Boolean // «بيب اللاسلكي»
        get() = sp.getBoolean("beepsOn", true)
        set(v) = sp.edit().putBoolean("beepsOn", v).apply()
    var fxOn: Boolean // «تأثير صوت اللاسلكي»
        get() = sp.getBoolean("fxOn", true)
        set(v) = sp.edit().putBoolean("fxOn", v).apply()

    var batteryPromptShown: Boolean
        get() = sp.getBoolean("batteryPromptShown", false)
        set(v) = sp.edit().putBoolean("batteryPromptShown", v).apply()

    fun clearSession() = sp.edit().remove("token").apply()
}

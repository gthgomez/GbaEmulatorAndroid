package com.gba.emulator.shell.ui

import android.content.SharedPreferences
import com.gba.emulator.shell.ControllerProfile

internal class PlayPreferences(private val store: SharedPreferences) {
    private fun prefix(wide: Boolean) = if (wide) "wide." else "tall."

    fun profile(wide: Boolean): TouchProfile {
        val p = prefix(wide)
        val defaults = TouchProfile(opacity = if (wide) 0.75f else 1f)
        fun setting(name: String, default: Float, range: ClosedFloatingPointRange<Float>) =
            store.getFloat(p + name, default).takeIf { it in range } ?: default
        return TouchProfile(
            size = setting("size", defaults.size, 0.9f..1.4f),
            inset = setting("inset", defaults.inset, 0f..1f),
            height = setting("height", defaults.height, 0f..1f),
            opacity = setting("opacity", defaults.opacity, 0.35f..1f),
            feedback = Feedback.entries.firstOrNull { it.name == store.getString(p + "feedback", null) }
                ?: defaults.feedback,
            visible = store.getBoolean(p + "visible", true),
        )
    }

    fun save(wide: Boolean, profile: TouchProfile) {
        val p = prefix(wide)
        store.edit()
            .putFloat(p + "size", profile.size)
            .putFloat(p + "inset", profile.inset)
            .putFloat(p + "height", profile.height)
            .putFloat(p + "opacity", profile.opacity)
            .putString(p + "feedback", profile.feedback.name)
            .putBoolean(p + "visible", profile.visible)
            .apply()
    }

    fun gamepad() = ControllerProfile.restore(store.getString("keys", null), store.getFloat("deadZone", 0.5f))

    fun save(profile: ControllerProfile) {
        store.edit().putString("keys", profile.bindings.joinToString(","))
            .putFloat("deadZone", profile.deadZone).apply()
    }
}

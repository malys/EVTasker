package com.evsuite.tasker.vehicle

import android.content.pm.PackageManager

/** Radio Dash (MG4Radio) as an installed app: the one package the radio action may switch. */
object RadioDashApp {
    const val PACKAGE = "com.saicmotor.radio"

    fun state(enabled: Boolean): Int =
        if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        else PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER

    fun word(enabled: Boolean) = if (enabled) "enabled" else "disabled"
}

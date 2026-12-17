package com.evsuite.tasker.vehicle

import android.content.pm.PackageManager

/** Enabled state and wording for the Radio Dash action; the package is [com.evsuite.hardware.saic.Mg4Radio.PACKAGE]. */
object RadioDashApp {
    fun state(enabled: Boolean): Int =
        if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        else PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER

    fun word(enabled: Boolean) = if (enabled) "enabled" else "disabled"
}

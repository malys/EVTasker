package com.evsuite.tasker.vehicle

import android.content.pm.PackageManager

/** Enabled state and wording for the Radio Dash action; the package is [com.evsuite.hardware.saic.Mg4Radio.PACKAGE]. */
object RadioDashApp {
    /** The stock tuner service of SWI68/SWI133. MG4Radio's bridge installs over it, under this name. */
    const val STOCK_SERVICE = "com.saicmotor.service.radio"

    /** MG4Radio's bridge rather than the stock service, told by the versionName it documents. */
    fun isBridge(stockServiceVersion: String?): Boolean =
        stockServiceVersion?.startsWith("radiodash-bridge-") == true

    fun state(enabled: Boolean): Int =
        if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        else PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER

    fun word(enabled: Boolean) = if (enabled) "enabled" else "disabled"
}

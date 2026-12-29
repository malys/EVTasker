package com.evsuite.tasker.vehicle

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Bundle
import com.evsuite.hardware.saic.Mg4Radio
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RadioDashAppTest {
    private fun app(meta: Bundle?) = ApplicationInfo().apply {
        packageName = Mg4Radio.PACKAGE
        metaData = meta
    }

    @Test
    fun `the stock radio under the same package is not Radio Dash`() {
        assertFalse(Mg4Radio.isRadioDash(app(null)))
        assertFalse(Mg4Radio.isRadioDash(app(Bundle().apply { putString("other", "x") })))
    }

    @Test
    fun `Radio Dash is recognised by its own meta-data`() {
        assertTrue(Mg4Radio.isRadioDash(app(Bundle().apply { putString("radiodash.version", "1.0") })))
    }

    @Test
    fun `the bridge is told from the stock radio service it replaces`() {
        assertTrue(RadioDashApp.isBridge("radiodash-bridge-2"))
        assertFalse(RadioDashApp.isBridge("1.0.0"))
        assertFalse(RadioDashApp.isBridge(null))
    }

    @Test
    fun `on enables and off disables as a user choice`() {
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, RadioDashApp.state(true))
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER, RadioDashApp.state(false))
    }
}

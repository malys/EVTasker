package com.evsuite.tasker.vehicle

import android.content.pm.PackageManager
import org.junit.Assert.assertEquals
import org.junit.Test

class RadioDashAppTest {
    @Test
    fun `only the Radio Dash package is ever switched`() {
        assertEquals("com.saicmotor.radio", RadioDashApp.PACKAGE)
    }

    @Test
    fun `on enables and off disables as a user choice`() {
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, RadioDashApp.state(true))
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER, RadioDashApp.state(false))
    }
}

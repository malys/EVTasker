package com.evsuite.tasker.service

import org.junit.Assert.assertEquals
import org.junit.Test

/** The Bluetooth link log keeps the maker's half of an address only. */
class BtLinkLogTest {

    @Test fun `an address loses its device half`() {
        assertEquals("A4:E2:87:XX:XX:XX", TaskerVehicleService.maskMac("A4:E2:87:CF:72:3B"))
        assertEquals("?", TaskerVehicleService.maskMac("garbage"))
    }
}

package com.evsuite.tasker.service

import org.junit.Assert.assertEquals
import org.junit.Test

/** The Bluetooth link log keeps the maker's half of an address only. */
class BtLinkLogTest {

    @Test fun `an address loses its device half`() {
        assertEquals("00:11:22:XX:XX:XX", TaskerVehicleService.maskMac("00:11:22:33:44:55"))
        assertEquals("?", TaskerVehicleService.maskMac("garbage"))
    }
}

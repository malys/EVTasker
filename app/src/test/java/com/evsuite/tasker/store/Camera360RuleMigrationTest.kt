package com.evsuite.tasker.store

import com.evsuite.hardware.catalog.Camera360Command
import com.evsuite.tasker.vehicle.Camera360Broadcast
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** Rules saved by 2.26.0, when the MG4-360 action was the takeover switch alone. */
class Camera360RuleMigrationTest {

    private fun migrate(action: String): JsonObject =
        JsonParser.parseString(LegacyRuleJson.migrate("""[{"actions":[$action]}]"""))
            .asJsonArray[0].asJsonObject
            .getAsJsonArray("actions")[0].asJsonObject

    @Test fun `an on switch becomes the takeover`() {
        val a = migrate("""{"type":"SET_360_OEM_EXCLUSIVE","number":0,"flag":true}""")
        assertEquals(Camera360Command.TAKE_OVER, a.get("number").asInt)
    }

    @Test fun `an off switch gives the cameras back`() {
        val a = migrate("""{"type":"SET_360_OEM_EXCLUSIVE","number":0,"flag":false}""")
        assertEquals(Camera360Command.GIVE_BACK, a.get("number").asInt)
    }

    @Test fun `a chosen command is left alone`() {
        val a = migrate("""{"type":"SET_360_OEM_EXCLUSIVE","number":${Camera360Command.REARVIEW_OFF},"flag":true}""")
        assertEquals(Camera360Command.REARVIEW_OFF, a.get("number").asInt)
    }

    @Test fun `every offered command has a broadcast, nothing else does`() {
        Camera360Command.OPTIONS.forEach { assertNotNull("${it.value}", Camera360Broadcast.of(it.value)) }
        assertNull(Camera360Broadcast.of(0))
    }

    @Test fun `the takeover keeps the 2_26_0 broadcast`() {
        assertEquals(
            Camera360Broadcast("com.drivehub.kamera.action.SET_OEM_EXCLUSIVE", "enabled", false),
            Camera360Broadcast.of(Camera360Command.GIVE_BACK)
        )
    }
}

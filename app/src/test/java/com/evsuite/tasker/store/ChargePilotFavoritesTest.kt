package com.evsuite.tasker.store

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** EVChargePilot's destinations join EVTasker's places without ever replacing one. */
class ChargePilotFavoritesTest {

    @Test fun `a shared destination becomes a point in the rules' form`() {
        assertEquals(
            PlaceStore.Place("Bureau", "43.544009,1.567408", shared = true),
            ChargePilotFavorites.point(" Bureau ", 43.544009, 1.567408),
        )
        assertNull(ChargePilotFavorites.point("", 43.5, 1.5))
        assertNull(ChargePilotFavorites.point("Nowhere", 95.0, 1.5))
    }

    @Test fun `a name both apps use stays EVTasker's own`() {
        val own = listOf(PlaceStore.Place("Maison", "48.8,2.3"))
        val shared = listOf(
            PlaceStore.Place("maison", "1.0,1.0", shared = true),
            PlaceStore.Place("Bureau", "43.5,1.5", shared = true),
        )
        assertEquals(own + shared[1], PlaceStore.merged(own, shared))
    }
}

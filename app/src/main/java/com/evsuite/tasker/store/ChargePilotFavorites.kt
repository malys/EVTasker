package com.evsuite.tasker.store

import android.content.Context
import android.net.Uri
import com.evsuite.hardware.AppLogger
import java.util.Locale

/**
 * EVChargePilot's saved destinations, read through its FavoritesProvider (owner choice
 * 2026-11-29): one list to manage, there, and every one of its places pickable here as a rule's
 * point or destination. Read-only; nothing is copied into [PlaceStore].
 *
 * Both channels are asked, stable first, since either may be the one installed. An absent app,
 * a refusal or a malformed row is simply no place: this list adds to EVTasker's, never replaces it.
 */
object ChargePilotFavorites {

    private val AUTHORITIES = listOf("com.evsuite.chargepilot.favorites", "com.evsuite.chargepilot.unstable.favorites")
    private const val TAG = "EVTasker.Places"

    fun read(context: Context): List<PlaceStore.Place> {
        val places = LinkedHashMap<String, PlaceStore.Place>()
        for (authority in AUTHORITIES) {
            val rows = runCatching {
                context.contentResolver.query(Uri.parse("content://$authority/places"), null, null, null, null)?.use { c ->
                    val name = c.getColumnIndex("name")
                    val lat = c.getColumnIndex("latitude")
                    val lon = c.getColumnIndex("longitude")
                    if (name < 0 || lat < 0 || lon < 0) return@use emptyList()
                    buildList {
                        while (c.moveToNext()) point(c.getString(name), c.getDouble(lat), c.getDouble(lon))?.let(::add)
                    }
                }
            }.onFailure { AppLogger.w(TAG, "$authority unreadable: ${it.javaClass.simpleName}") }.getOrNull().orEmpty()
            rows.forEach { places.putIfAbsent(it.name.lowercase(), it) }
        }
        return places.values.toList()
    }

    /** The row as a place, or null for a blank name or a point not on Earth. */
    internal fun point(name: String?, latitude: Double, longitude: Double): PlaceStore.Place? {
        val label = name?.trim().orEmpty()
        if (label.isEmpty() || !latitude.isFinite() || !longitude.isFinite()) return null
        if (latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return null
        return PlaceStore.Place(label, String.format(Locale.US, "%.6f,%.6f", latitude, longitude), shared = true)
    }
}

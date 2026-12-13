package com.evsuite.tasker.vehicle

import com.evsuite.hardware.catalog.Camera360Command as C

/**
 * The MG4-360 broadcast behind each [C] command: action, and the boolean extra it carries.
 * Action names and extras are the app's public receivers (AndroidManifest, `*TriggerReceiver`).
 */
data class Camera360Broadcast(val action: String, val extra: String? = null, val value: Boolean = false) {
    fun describe(): String = action.substringAfterLast('.') + (extra?.let { " $it=$value" } ?: "")

    companion object {
        const val PACKAGE = "com.drivehub.kamera"
        private const val P = "$PACKAGE.action."

        fun of(command: Int): Camera360Broadcast? = when (command) {
            C.TAKE_OVER           -> Camera360Broadcast(P + "SET_OEM_EXCLUSIVE", "enabled", true)
            C.GIVE_BACK           -> Camera360Broadcast(P + "SET_OEM_EXCLUSIVE", "enabled", false)
            C.REARVIEW_ON         -> Camera360Broadcast(P + "SET_DIGITAL_REARVIEW", "enabled", true)
            C.REARVIEW_OFF        -> Camera360Broadcast(P + "SET_DIGITAL_REARVIEW", "enabled", false)
            C.CLUSTER_VIEW_NORMAL -> Camera360Broadcast(P + "SET_DIGITAL_REARVIEW_IPK_VIEW", "normal", true)
            C.CLUSTER_VIEW_WIDE   -> Camera360Broadcast(P + "SET_DIGITAL_REARVIEW_IPK_VIEW", "normal", false)
            C.DASHCAM_START       -> Camera360Broadcast(P + "START_CONTINUOUS")
            C.DASHCAM_STOP        -> Camera360Broadcast(P + "STOP_CONTINUOUS")
            C.RELEASE_CAMERAS     -> Camera360Broadcast(P + "RELEASE_CAMERAS")
            C.RESUME_CAMERAS      -> Camera360Broadcast(P + "RESUME_CAMERAS")
            C.SAVE_DASHCAM_EVENT  -> Camera360Broadcast(P + "TRIGGER_DASHCAM_EVENT")
            C.PARKING_SNAPSHOT    -> Camera360Broadcast(P + "TRIGGER_PARKING_SNAPSHOT")
            else -> null
        }
    }
}

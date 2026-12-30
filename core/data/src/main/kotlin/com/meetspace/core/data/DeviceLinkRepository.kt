package com.meetspace.core.data

import kotlinx.serialization.json.*

/** Only display fields cross the UI boundary. Login response and session credentials stay in the repository. */
class DeviceLinkState internal constructor(data: JsonObject) {
    private fun text(data: JsonObject, key: String) = (data[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
    val connected = data.flag("connected")
    val canApprove = data.flag("canApprove")
    val imported = text(data, "imported").toIntOrNull() ?: 0
    val expires = text(data, "expires").toLongOrNull() ?: 0
    val qr = text(data, "qr")
    val fingerprint = text(data, "fingerprint")
    val pending = data.flag("pending")
    val label = text(data, "label")
    val email = text(data, "email")
    val code = text(data, "code")
}
enum class DeviceAction(val wire: String) {
    BOOTSTRAP("bootstrap"), INVITE("invite"), REQUEST("request"), APPROVE("approve"),
    BEGIN("begin"), PREVIEW("preview"), FINISH("finish"), CANCEL("cancel"), RECOVER("recover"), RECOVERY_KEY("recoveryKey")
}
interface DeviceLinkRepository {
    suspend fun deviceAction(action: DeviceAction, origin: String, userId: String = "",
        qr: String = "", fingerprint: String = "", code: String = ""): DeviceLinkState
}

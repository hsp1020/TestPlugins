package com.SyncCS

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/** Account-shared, encrypted device metadata, independent of restorable user data. */
internal data class SyncDevice(
    val id: String, val name: String, val lastUpload: Long = 0L,
    val revoked: Boolean = false, val registered: Boolean = true
)

internal class SyncDeviceRevoked : IOException(
    "This device was disconnected in SyncCS. Re-link explicitly in GitHub Login."
)

internal class SyncDeviceRegistry(private val entries: Map<String, SyncDevice> = emptyMap()) {
    companion object {
        const val PATH = "synccs/devices.enc"
        const val CIPHER_KEY = "synccs/device-registry-v1"
        private const val MAX_DEVICES = 10000

        fun tracked(id: String): Boolean = id.isNotBlank() && id != "unknown" && id.length <= 128
        fun displayName(name: String): String = name.trim().take(200).ifBlank { "Unnamed device" }

        fun decode(raw: String): SyncDeviceRegistry {
            val root = JSONObject(raw)
            check(root.getInt("format") == 1) { "Unsupported SyncCS device registry" }
            val items = root.getJSONArray("devices")
            check(items.length() <= MAX_DEVICES)
            val result = linkedMapOf<String, SyncDevice>()
            for (i in 0 until items.length()) {
                val row = items.getJSONObject(i)
                val id = row.getString("id")
                val name = row.getString("name")
                val lastUpload = row.getLong("lastUpload")
                check(tracked(id) && name.isNotBlank() && name.length <= 200 && lastUpload >= 0)
                check(result.put(id, SyncDevice(id, name, lastUpload,
                    row.getBoolean("revoked"))) == null) { "Duplicate SyncCS device ID" }
            }
            return SyncDeviceRegistry(result)
        }
    }

    fun isRevoked(id: String): Boolean = entries[id]?.revoked == true

    fun requireActive(id: String) {
        if (isRevoked(id)) throw SyncDeviceRevoked()
    }

    fun needsRegistration(id: String, name: String): Boolean =
        tracked(id) && entries[id]?.name != displayName(name)

    fun registered(id: String): Boolean = entries.containsKey(id)

    fun withUploadOrRegistration(id: String, name: String, uploadedAt: Long?): SyncDeviceRegistry {
        if (!tracked(id)) return this
        requireActive(id)
        val old = entries[id]
        val updated = SyncDevice(id, displayName(name),
            maxOf(old?.lastUpload ?: 0L, uploadedAt ?: 0L))
        if (old == updated) return this
        val next = entries + (id to updated)
        check(next.size <= MAX_DEVICES)
        return SyncDeviceRegistry(next)
    }

    /** Existing revocations are sticky. An old client/recovery must not revive IDs. */
    fun revoke(target: SyncDevice): SyncDeviceRegistry {
        check(tracked(target.id))
        val old = entries[target.id]
        if (old?.revoked == true) return this
        val next = entries + (target.id to (old ?: target).copy(
            lastUpload = maxOf(old?.lastUpload ?: 0L, target.lastUpload),
            revoked = true, registered = true))
        check(next.size <= MAX_DEVICES)
        return SyncDeviceRegistry(next)
    }

    fun encode(): String {
        val array = JSONArray()
        entries.toSortedMap().values.forEach { d ->
            array.put(JSONObject().put("id", d.id).put("name", d.name)
                .put("lastUpload", d.lastUpload).put("revoked", d.revoked))
        }
        return JSONObject().put("format", 1).put("devices", array).toString()
    }

    /** Display legacy uploads if present in the existing bounded encrypted audit log. */
    fun list(audit: JSONObject?): List<SyncDevice> {
        val result = entries.toMutableMap()
        val events = audit?.optJSONArray("recentEvents") ?: JSONArray()
        for (i in 0 until events.length()) {
            val event = events.optJSONObject(i) ?: continue
            if (event.optInt("changed") <= 0 && event.optInt("deleted") <= 0) continue
            val id = event.optString("deviceId")
            val time = event.optLong("time")
            if (!tracked(id) || time <= 0L) continue
            val old = result[id]
            if (old == null) {
                result[id] = SyncDevice(id, displayName(event.optString("deviceName")),
                    time, registered = false)
            } else if (time > old.lastUpload) {
                result[id] = old.copy(lastUpload = time,
                    name = if (old.registered) old.name else displayName(event.optString("deviceName")))
            }
        }
        return result.values.sortedWith(compareBy<SyncDevice> { it.revoked }
            .thenByDescending { it.lastUpload }.thenBy { it.name })
    }
}

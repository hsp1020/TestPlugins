package com.SyncCS

import android.util.Log
import org.json.JSONObject

/**
 * Functional post-apply integrity verification. This is not diagnostic
 * logging; never remove it when cleaning temporary trace output.
 */
internal object SyncApplyVerification {
    internal fun equivalent(left: String?, right: String?): Boolean {
        if (left == right) return true
        if (left == null || right == null) return false
        return runCatching {
            val a = JSONObject(left)
            val b = JSONObject(right)
            val type = a.getString("type")
            if (type != b.getString("type")) return@runCatching false
            if (type == "set") {
                val x = a.getJSONArray("value")
                val y = b.getJSONArray("value")
                (0 until x.length()).map(x::getString).toSet() ==
                    (0 until y.length()).map(y::getString).toSet()
            } else a.get("value").toString() == b.get("value").toString()
        }.getOrDefault(false)
    }

    fun applied(phase: String, expected: Map<String, String?>,
                actual: Map<String, String>, syncId: String? = null, attempt: Int = 0): Boolean {
        var mismatches = 0
        for ((key, value) in expected) {
            val found = actual[key]
            if (equivalent(value, found)) continue
            mismatches++
            if (syncId != null && mismatches <= 48) runCatching {
                // Do not expose preference paths or raw values (tokens, URLs, account IDs).
                fun type(raw: String?, missing: String): String = if (raw == null) missing
                    else runCatching { JSONObject(raw).getString("type") }.getOrDefault("invalid")
                        .takeIf { it in setOf("bool", "int", "long", "float", "string", "set") } ?: "invalid"
                val expectedType = type(value, "deleted")
                val actualType = type(found, "absent")
                val reason = when {
                    value == null -> "deletion_not_applied"
                    found == null -> "missing_after_apply"
                    expectedType != actualType -> "type_mismatch"
                    else -> "value_mismatch"
                }
                val scope = when {
                    key.startsWith("p/") -> {
                        val file = key.removePrefix("p/").substringBefore('/')
                        when (file) {
                            "ElevateFeatures", "StremioC", "StreamPlay", "ultima_evo_settings" -> file
                            else -> "plugin:" + SyncBackend.digest(file).take(16)
                        }
                    }
                    key.startsWith("d/") -> "core_data"
                    key.startsWith("s/") -> "default_prefs"
                    else -> "unknown"
                }
                Log.w("SyncCS", "VERIFY_MISMATCH syncId=$syncId attempt=$attempt phase=$phase" +
                    " scope=$scope id=" + SyncBackend.digest(key).take(16) +
                    " reason=$reason expectedType=$expectedType actualType=$actualType" +
                    " expectedLen=" + (value?.length ?: 0) + " actualLen=" + (found?.length ?: 0) +
                    " expectedSha=" + (value?.let { SyncBackend.digest(it).take(16) } ?: "-") +
                    " actualSha=" + (found?.let { SyncBackend.digest(it).take(16) } ?: "-"))
            }
        }
        if (syncId != null && mismatches > 0) runCatching {
            Log.w("SyncCS", "VERIFY_FAILED syncId=$syncId attempt=$attempt phase=$phase" +
                " mismatches=$mismatches expected=" + expected.size +
                " observed=" + actual.size + " logged=" + mismatches.coerceAtMost(48))
        }
        return mismatches == 0
    }
}

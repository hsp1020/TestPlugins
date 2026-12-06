package com.hsp1020.elevate

import java.util.Locale

/** Prefer the API's localized name, using the original only when missing. */
internal fun creditPersonName(localized: String?, original: String?): String? {
    fun clean(value: String?) = value?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", true) }
    return clean(localized) ?: clean(original)
}

internal fun creditPersonName(person: org.json.JSONObject): String? =
    creditPersonName(person.optString("name"), person.optString("original_name")
        .takeUnless { it.isBlank() || it.equals("null", true) } ?: person.optString("originalName"))

internal fun creditRoleKey(role: String?) = role.orEmpty().trim().lowercase(Locale.ROOT)

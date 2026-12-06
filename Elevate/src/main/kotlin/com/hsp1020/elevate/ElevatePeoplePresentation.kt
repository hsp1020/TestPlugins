package com.hsp1020.elevate

import android.content.res.Resources
import java.util.Locale

/** Reuse only names already present in the credit response. */
internal fun creditPersonName(localized: String?, original: String?, locale: String): String? {
    fun clean(value: String?) = value?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", true) }
    fun cjk(value: String) = value.any {
        it in '\u3040'..'\u30FF' || it in '\u4E00'..'\u9FFF' ||
            it in '\u3400'..'\u4DBF' || it in '\uAC00'..'\uD7AF' ||
            it in '\u1100'..'\u11FF' || it in '\u3130'..'\u318F'
    }
    val name = clean(localized)
    val native = clean(original)
    if (name == null) return native
    when (locale.substringBefore('-').lowercase(Locale.ROOT)) {
        "ko", "ja", "zh" -> return name
    }
    return if (cjk(name)) native ?: name else name
}

/** Read the plugin's role labels using the app locale, not the device locale. */
internal fun creditRoleLabels(resources: Resources?, locale: String): Map<String, String> {
    val res = resources ?: return emptyMap()
    val lang = Locale.forLanguageTag(locale)
    val suffix = when (lang.language) {
        "zh" -> if (lang.script == "Hant" || lang.country in setOf("TW", "HK", "MO")) "zh_hant" else "zh"
        "pt" -> if (lang.country == "BR") "pt_br" else "pt"
        "iw" -> "he"
        "in" -> "id"
        "no" -> "nb"
        else -> lang.language
    }
    return runCatching {
        val id = res.getIdentifier("crew_roles_$suffix", "array", "com.example")
        if (id == 0) return emptyMap()
        val labels = res.getStringArray(id)
        if (labels.size != 3) emptyMap()
        else mapOf("Creator" to labels[0], "Director" to labels[1], "Writer" to labels[2])
    }.getOrDefault(emptyMap())
}

internal fun creditPersonName(person: org.json.JSONObject, locale: String): String? =
    creditPersonName(person.optString("name"), person.optString("original_name")
        .takeUnless { it.isBlank() || it.equals("null", true) } ?: person.optString("originalName"), locale)

internal fun creditRoleKey(role: String?) = role.orEmpty().trim().lowercase(Locale.ROOT)

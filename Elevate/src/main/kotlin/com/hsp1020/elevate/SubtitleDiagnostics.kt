package com.hsp1020.elevate

internal object SubtitleDiagnostics {
    fun key(url: String?): String = url?.let { Integer.toHexString(it.hashCode()) } ?: "-"
}

package com.hsp1020.elevate

import java.text.Normalizer
import java.util.Locale

/** TMDB default episode-name data, extracted from YAML files in locales: episode_number_name.
 * Source: https://github.com/travisbell/tmdb-web-translations/tree/3d653a752f03b84d54c26330cb73c4de8b29c460
 * Nonempty templates only, exact duplicates removed. No runtime resource download.
 */
internal object TmdbEpisodeName {
    private const val NUMBER = "%{episode_number}"
    private val digits = Regex("\\p{Nd}+")
    private val templates by lazy {
        """
        Episode %{episode_number}
        에피소드 %{episode_number}
        第%{episode_number}話
        第 %{episode_number} 集
        Épisode %{episode_number}
        Folge %{episode_number}
        Episodio %{episode_number}
        Episódio %{episode_number}
        Эпизод %{episode_number}
        الحلقة %{episode_number}
        %{episode_number}. Bölüm
        Aflevering %{episode_number}
        Odcinek %{episode_number}
        Епизод %{episode_number}
        Episodi %{episode_number}
        %{episode_number}. epizoda
        Afsnit %{episode_number}
        Επεισόδιο %{episode_number}
        Epizodo %{episode_number}
        %{episode_number}. Atala
        ‫قسمت %{episode_number}
        Jakso %{episode_number}
        פרק %{episode_number}
        Epizoda %{episode_number}
        %{episode_number}. epizód
        Epızod %{episode_number}
        Epizodas %{episode_number}
        %{episode_number}. sērija
        Episodul %{episode_number}
        Epizóda %{episode_number}
        Xalqada %{episode_number}
        Епизода %{episode_number}
        Avsnitt %{episode_number}
        Серія %{episode_number}
        """.trimIndent().lineSequence().map(::normalize).toSet()
    }

    private fun normalize(value: String): String =
        Normalizer.normalize(value, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
            .filterNot { it.isWhitespace() || Character.isSpaceChar(it) ||
                Character.getType(it) == Character.FORMAT.toInt() }

    fun defaultNumber(name: String): Int? {
        if (name.none { it.isDigit() }) return null
        val value = normalize(name)
        val match = digits.find(value) ?: return null
        if (match.next() != null || value.replaceRange(match.range, NUMBER) !in templates) return null
        return match.value.toIntOrNull()?.takeIf { it > 0 }
    }

    fun isDefault(name: String, number: Int): Boolean =
        number > 0 && defaultNumber(name) == number
}

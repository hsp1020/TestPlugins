package com.hsp1020.elevate

import org.junit.Assert.*
import org.junit.Test

class AnissiaTitleTest {
    @Test fun duplicateSeasonIsRemovedOnlyFromSearchVariants() {
        val title = "약사의 혼잣말 3기 시즌 3"
        val parts = AnissiaTitle.split(title)
        assertEquals("약사의 혼잣말", parts.base)
        assertEquals(3, parts.season)
        assertEquals(2, parts.seasonCount)
        assertFalse(parts.conflict)
        val variants = AnissiaTitle.queries(title, 3)
        assertEquals("약사의 혼잣말 3기", variants.first())
        assertFalse(variants.contains(title))
        assertTrue(AnissiaTitle.rank(title, "약사의 혼잣말 3기", 3, null, null) > 0)
        assertEquals(0, AnissiaTitle.rank(title, "약사의 혼잣말 2기", 3, null, null))
    }

    @Test fun numericWorkTitlesAndCourRemainDistinct() {
        assertEquals("86", AnissiaTitle.split("86").base)
        assertNull(AnissiaTitle.split("86").season)
        assertEquals(2, AnissiaTitle.split("작품 2기 2쿨").cour)
        assertEquals(0, AnissiaTitle.rank("작품 2기 2쿨", "작품 2기 1쿨", 2, null, null))
        assertTrue(AnissiaTitle.split("작품 2기 시즌 3").conflict)
    }

    @Test fun laterSeasonNeedsExplicitSeasonOrMatchingYear() {
        assertEquals(0, AnissiaTitle.rank("작품", "작품", 2, null, 2020))
        assertEquals(0, AnissiaTitle.rank("작품", "작품", 2, 2022, 2020))
        assertTrue(AnissiaTitle.rank("작품", "작품", 2, 2022, 2022) > 0)
    }

    @Test fun bundledPostsAndReleaseFilesUseDifferentEpisodeEvidence() {
        val post = "[자막] 로멜리아 전기 (01~07화) : 네이버 블로그"
        assertEquals(1..7, AnissiaTitle.episodeRange(post))
        assertNull(AnissiaTitle.explicitEpisode(post))
        assertTrue(AnissiaTitle.episodeMatch(post, 1))
        assertTrue(AnissiaTitle.episodeMatch(post, 7))
        assertFalse(AnissiaTitle.episodeMatch(post, 8))
        for (ep in 1..7) {
            val file = "[SubsPlease] Romelia Senki - %02d (1080p).ass".format(ep)
            assertEquals(ep, AnissiaTitle.explicitEpisode(file))
            assertEquals(ep == 1, AnissiaTitle.episodeMatch(file, 1))
        }
        assertEquals(1..8, AnissiaTitle.episodeRange("ロメリア戦記_01-08.zip"))
        assertNull(AnissiaTitle.explicitEpisode("ロメリア戦記_01-08.zip"))
    }

    @Test fun filenamesMatchSpecificEpisode() {
        assertEquals(1, AnissiaTitle.explicitEpisode("치트부여 (1)"))
        assertEquals(1, AnissiaTitle.explicitEpisode("Title - s01e01.zip"))
        assertTrue(AnissiaTitle.episodeMatch("[Group] Title - 01 (1080p).ass", 1))
        assertFalse(AnissiaTitle.episodeMatch("Title - S01E11.zip", 1))
    }
    @Test fun seasonAliasesAndPartVariantsUseSameIdentity() {
        listOf("Season 3", "S03", "3rd Season", "Third Season", "Season III", "3기", "第三期", "시즌3")
            .forEach { assertEquals(it, 3, AnissiaTitle.split("Title $it").season) }
        assertNull(AnissiaTitle.split("Title 3nd Season").season)
        listOf("Part 2", "Pt2", "P2", "Cour 2", "파트2", "2쿨", "2부")
            .forEach { assertEquals(it, 2, AnissiaTitle.split("Title Season 3 $it").cour) }
        assertEquals(0, AnissiaTitle.rankWork("Title Season 3", "Title Season 3", "Title Season 2", 3, null, null))
        assertTrue(AnissiaTitle.rankWork("Title Season 3", "제목 3기", "Title", 3, null, null) > 0)
    }
}

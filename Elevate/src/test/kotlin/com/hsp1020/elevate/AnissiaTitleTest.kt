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

    @Test fun filenamesMatchSpecificEpisode() {
        assertEquals(1, AnissiaTitle.explicitEpisode("치트부여 (1)"))
        assertEquals(1, AnissiaTitle.explicitEpisode("Title - s01e01.zip"))
        assertTrue(AnissiaTitle.episodeMatch("[Group] Title - 01 (1080p).ass", 1))
        assertFalse(AnissiaTitle.episodeMatch("Title - S01E11.zip", 1))
    }
}

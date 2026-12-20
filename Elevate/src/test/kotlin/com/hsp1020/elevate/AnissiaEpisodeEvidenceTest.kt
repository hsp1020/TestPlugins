package com.hsp1020.elevate

import org.junit.Assert.*
import org.junit.Test

class AnissiaEpisodeEvidenceTest {
    private fun bounds(name: String) = AnissiaEpisodeEvidence.spans(name).map { it.first to it.last }

    @Test fun completeLocalizedAndBareRangeVariants() {
        val variants = listOf(
            "로멜리아 전기 (01~07화) : 네이버 블로그",
            "01화~07화", "01 ~ 07 회", "제01화 ~ 제07화", "01~07부",
            "第1集-第7集", "第1話～第7話", "第01至07集",
            "(01~07)", "01-07", "01—07", "01〜07", "01 to 07",
            "０１～０７話", "EP01v2~EP07v3", "S02E01-E07"
        )
        variants.forEach { label ->
            assertEquals(label, listOf(1 to 7), bounds(label))
            for (n in 1..7) assertTrue(label, AnissiaTitle.episodeMatch(label, n))
            assertFalse(label, AnissiaTitle.episodeMatch(label, 8))
        }
        assertEquals(listOf(1 to 12), bounds("총 12부작"))
        assertEquals(listOf(1 to 12), bounds("全12集"))
        assertEquals(listOf(1 to 12), bounds("全12話"))
        assertEquals(listOf(1 to 9999), bounds("E01-E9999"))
        assertEquals(listOf(700 to 720), bounds("[700-720]"))
    }

    @Test fun sparseListsAndMixedSpansDoNotFillMissingEpisodes() {
        assertEquals(listOf(1 to 3, 5 to 5, 7 to 7), bounds("[01-03,05,07]"))
        assertEquals(listOf(1 to 3, 5 to 5, 7 to 7), bounds("(01~03,05,07화)"))
        assertEquals(listOf(1 to 1, 3 to 3, 5 to 5), bounds("1화,3화,5화"))
        assertEquals(listOf(1 to 1, 3 to 3, 7 to 7), bounds("E01,E03,E07"))
        assertEquals(listOf(1 to 7, 9 to 11), bounds("S02E01-E07, E09-E11"))
        assertEquals(listOf(1 to 1, 2 to 2), bounds("S02E01E02"))
        assertFalse(AnissiaTitle.episodeMatch("[01-03,05,07]", 4))
        assertFalse(AnissiaTitle.episodeMatch("S02E01-E07, E09-E11", 8, 2))
    }

    @Test fun explicitSeasonScopesAreNotInterchanged() {
        val s = AnissiaEpisodeEvidence.spans("S02E01-E07")
        assertTrue(AnissiaEpisodeEvidence.match(s, 4, 2))
        assertFalse(AnissiaEpisodeEvidence.match(s, 4, 1))
        assertFalse(AnissiaEpisodeEvidence.single(s, 4, 2))
        assertEquals(listOf(AnissiaEpisodeEvidence.Span(1, 1), AnissiaEpisodeEvidence.Span(2, 7)),
            AnissiaEpisodeEvidence.spans("S01E01-S02E07"))
        assertFalse(AnissiaTitle.episodeMatch("S01E01-S02E07", 4, 2))
        assertFalse(AnissiaTitle.episodeMatch("작품 2기 01~07화", 4, 1))
    }

    @Test fun technicalNumbersAndMalformedSpansAreNotEpisodes() {
        assertTrue(bounds("2025-2026 1080p H264 x265 10bit").isEmpty())
        assertTrue(bounds("Title 2026-01-07 1080p").isEmpty())
        assertTrue(bounds("Title [1080] [2026]").isEmpty())
        assertTrue(bounds("Title 07~01화").isEmpty())
        assertTrue(bounds("Title E07-E01").isEmpty())
        assertEquals(listOf(5 to 5), bounds("Title E05 1080p 10bit"))
        assertEquals(listOf(4 to 4), bounds("Title [01-07] 제04화"))
    }

    @Test fun archiveFilesUseOwnEpisodeNotPackageRange() {
        val file = AnissiaEpisodeEvidence.fileSpans("S02/01-07/[SubsPlease] Title - 03 (1080p).ass")
        assertEquals(listOf(AnissiaEpisodeEvidence.Span(2, 3)), file)
        assertTrue(AnissiaEpisodeEvidence.single(file, 3, 2))
        assertFalse(AnissiaEpisodeEvidence.single(file, 1, 2))
        assertFalse(AnissiaEpisodeEvidence.single(file, 3, 1))
        assertFalse(AnissiaEpisodeEvidence.single(
            AnissiaEpisodeEvidence.fileSpans("S02/Title 01~07.ass"), 3, 2))
        assertTrue(AnissiaEpisodeEvidence.bundled(AnissiaEpisodeEvidence.spans("01~07")))
    }
    @Test fun spacedAndUnspacedEpisodeAndSeasonForms() {
        listOf("에피소드7", "에피소드 7", "episode7", "Episode 7", "EP07", "7화", "7회", "7부",
            "S03-07", "3x07", "7 of 12", "시즌 3 에피소드 7").forEach {
            assertEquals(it, listOf(7 to 7), bounds(it))
        }
        listOf("01~07화", "01~07회", "01~07부", "01 ~ 07 화", "에피소드01~에피소드07")
            .forEach { assertEquals(it, listOf(1 to 7), bounds(it)) }
        assertTrue(bounds("Title Season III").isEmpty())
        assertTrue(bounds("Title S03 Part 2").isEmpty())
        assertEquals(setOf(1, 2, 3), AnissiaEpisodeEvidence.seasons("Title S01-S03"))
        assertEquals(setOf(1, 2), AnissiaEpisodeEvidence.parts("Title Pt1-Pt2"))
    }
}

package com.livecaption.app

import com.livecaption.app.NllbTranslator.Candidate
import org.junit.Assert.assertEquals
import org.junit.Test

/** One step of the search behind offline Khmer; the whole search runs in NllbModelTest. */
class BeamSearchTest {

    private val eos = 2
    private val finished = mutableListOf<Pair<List<Int>, Double>>()

    private fun advance(rows: List<List<Int>>, width: Int, vararg candidates: Candidate) =
        NllbTranslator.advance(rows, candidates.toList(), width, eos, finished)

    @Test
    fun keepsTheBestContinuationsOfAllRows() {
        val next = advance(
            listOf(listOf(10), listOf(20)), width = 2,
            Candidate(0, 11, -1.0), Candidate(0, 12, -3.0), Candidate(1, 21, -2.0), Candidate(1, 22, -2.5),
        )
        assertEquals(listOf(Candidate(0, 11, -1.0), Candidate(1, 21, -2.0)), next)
        assertEquals(0, finished.size)
    }

    @Test
    fun endingsAreRankedByTheirAverageScore() {
        val next = advance(
            listOf(listOf(10, 11, 12), listOf(20, 21, 22)), width = 2,
            Candidate(0, eos, -2.0), Candidate(1, 23, -2.2), Candidate(1, 24, -4.0),
        )
        assertEquals(listOf(listOf(10, 11, 12) to -0.5), finished) // Three words and the ending.
        assertEquals(listOf(23, 24), next.map { it.token })
    }

    @Test
    fun anEndingBelowTheBestCandidatesDoesNotCount() {
        advance(listOf(listOf(10)), width = 2, Candidate(0, 11, -1.0), Candidate(0, 12, -2.0), Candidate(0, eos, -3.0))
        assertEquals(0, finished.size)
    }

    @Test
    fun emptyTranslationsAreNotAccepted() {
        val next = advance(listOf(emptyList()), width = 2, Candidate(0, eos, -0.1), Candidate(0, 5, -2.0))
        assertEquals(0, finished.size)
        assertEquals(listOf(5), next.map { it.token })
    }

    @Test
    fun aRepeatingCandidateMakesRoomForOthers() {
        val next = advance(listOf(listOf(7, 7)), width = 2, Candidate(0, 7, -0.1), Candidate(0, 8, -1.0), Candidate(0, 9, -2.0))
        assertEquals(listOf(8, 9), next.map { it.token })
    }

    @Test
    fun greedySearchEndsWhenItRepeatsItself() {
        val next = advance(listOf(listOf(7, 7)), width = 1, Candidate(0, 7, -0.3), Candidate(0, 8, -1.0))
        assertEquals(0, next.size)
        assertEquals(listOf(listOf(7)), finished.map { it.first })
    }
}

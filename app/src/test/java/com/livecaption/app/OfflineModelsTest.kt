package com.livecaption.app

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class OfflineModelsTest {

    /** A model of [sizeMb] whose download is cut off whenever it reaches one of the [cuts] (in percent). */
    private class FakeModel(val sizeMb: Int, var installed: Boolean = false, cuts: List<Int> = emptyList()) {
        private val cuts = ArrayDeque(cuts)
        private var percent = 0
        var starts = 0
        val model = OfflineModels.Model(sizeMb, { installed }) { onProgress ->
            starts++
            while (percent < 100) {
                delay(10)
                if (cuts.isNotEmpty() && percent == this.cuts.firstOrNull()) {
                    this.cuts.removeFirst()
                    throw IOException("cut off")
                }
                onProgress(++percent)
            }
            onProgress(-1) // unpacking
            installed = true
        }
    }

    private suspend fun TestScope.download(vararg models: FakeModel): List<Int> {
        val progress = mutableListOf<Int>()
        OfflineModels.download(models.map { it.model }) { progress += it }
        return progress
    }

    @Test
    fun progressCountsAllThatIsMissing() = runTest {
        val speech = FakeModel(100)
        val there = FakeModel(500, installed = true)
        val translation = FakeModel(300)
        val progress = download(speech, there, translation)
        assertEquals((1..100).toList(), progress.distinct())
        assertEquals("only ever forward", progress.sorted(), progress)
        // The first quarter takes as long as the rest here: the sizes count.
        assertEquals(0, there.starts)
        assertTrue(OfflineModels.areInstalled(listOf(speech, there, translation).map { it.model }))

        assertEquals("nothing left to do", emptyList<Int>(), download(speech, there, translation))
        assertFalse("this phone can't", OfflineModels.areInstalled(null))
    }

    @Test
    fun aCutDownloadGoesOnWhereItStopped() = runTest {
        // More often than it would try without getting any further.
        val model = FakeModel(650, cuts = listOf(3, 20, 21, 40, 41, 60, 61, 80, 99))
        assertEquals((1..100).toList(), download(model).distinct())
        assertEquals(10, model.starts)
        assertEquals("a short pause each time", 9 * 2_000L + 109 * 10, currentTime)
    }

    @Test
    fun itGivesUpWhenItGetsNoFurther() = runTest {
        val model = FakeModel(650, cuts = List(20) { 50 })
        assertEquals("cut off", runCatching { download(model) }.exceptionOrNull()?.message)
        assertEquals(6, model.starts)
        assertEquals((2 + 4 + 6 + 8 + 10) * 1_000L, currentTime / 1_000 * 1_000)
        // The next attempt goes on from there, too.
        assertFalse(model.installed)
    }

    @Test
    fun aDamagedFileIsNotFetchedAgainAndAgain() = runTest {
        var starts = 0
        val model = OfflineModels.Model(650, { false }) {
            starts++
            throw DamagedDownloadException("encoder.onnx")
        }
        val problem = runCatching { OfflineModels.download(listOf(model)) {} }.exceptionOrNull()
        assertEquals("encoder.onnx arrived damaged, please try again", problem?.message)
        assertEquals(1, starts)
    }
}

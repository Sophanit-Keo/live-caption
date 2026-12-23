package com.livecaption.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/** The Khmer model is too big to be in memory twice, also while captions change to it or from it. */
@OptIn(ExperimentalCoroutinesApi::class)
class SharedModelTest {

    private class Model : AutoCloseable {
        var isClosed = false

        override fun close() {
            check(!isClosed)
            isClosed = true
        }
    }

    private val loaded = mutableListOf<Model>()
    private var problem: IOException? = null

    private fun load(): Model {
        problem?.let { throw it }
        return Model().also { loaded += it }
    }

    private fun test(block: suspend TestScope.(SharedModel<Model>) -> Unit) = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        block(SharedModel(keepMs = 15_000, scope))
        scope.cancel()
    }

    @Test
    fun everybodyUsesTheSameModel() = test { shared ->
        val first = async { shared.open("first", ::load) }
        val second = async { shared.open("second", ::load) }
        assertTrue("it is new", first.await())
        assertFalse(second.await())
        assertEquals(1, loaded.size)
        assertSame(shared.use("first") { it }, shared.use("second") { it })

        shared.close("first")
        advanceTimeBy(60_000)
        assertNull("closed is closed", shared.use("first") { it })
        assertSame("the other one still needs it", loaded.single(), shared.use("second") { it })
    }

    @Test
    fun itStaysForAMomentAndIsFreedThen() = test { shared ->
        shared.open("Khmer captions", ::load)
        shared.close("Khmer captions")
        advanceTimeBy(14_000)
        assertFalse(loaded.single().isClosed)
        assertFalse("still there for the next ones", shared.open("next captions", ::load))
        advanceTimeBy(60_000)
        assertFalse(loaded.single().isClosed)

        shared.close("next captions")
        shared.close("next captions") // Once is enough, but twice does no harm.
        advanceTimeBy(15_001)
        assertTrue(loaded.single().isClosed)
        assertTrue(shared.open("later captions", ::load))
        assertNotSame(loaded[0], loaded[1])
        assertFalse(loaded[1].isClosed)
    }

    @Test
    fun itIsNotFreedWhileItIsWorking() = test { shared ->
        shared.open("captions", ::load)
        val work = launch {
            shared.use("captions") {
                delay(30_000)
                assertFalse(it.isClosed)
            }
        }
        runCurrent()
        shared.close("captions")
        advanceTimeBy(29_000)
        assertFalse(loaded.single().isClosed)
        work.join()
        advanceTimeBy(15_001)
        assertTrue(loaded.single().isClosed)
    }

    @Test
    fun aFailureCanBeTriedAgain() = test { shared ->
        problem = IOException("not enough memory")
        repeat(2) {
            try {
                shared.open("captions", ::load)
                fail("it can't be loaded")
            } catch (e: IOException) {
                assertEquals("not enough memory", e.message)
            }
        }
        problem = null
        assertTrue(shared.open("captions", ::load))
        assertSame(loaded.single(), shared.use("captions") { it })
    }

    @Test
    fun nothingIsLeftOfALanguageThatNobodyWantsAnyMore() = test { shared ->
        val opening = launch { shared.open("captions", ::load) }
        opening.cancel()
        shared.close("captions")
        advanceTimeBy(15_001)
        assertTrue(loaded.all { it.isClosed })
        assertNull(shared.use("captions") { it })
    }
}

package com.livecaption.app

import com.livecaption.app.Connection.State.UNSURE
import com.livecaption.app.Connection.State.WORKING
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionTest {

    private val connection = MutableStateFlow(Connection(WORKING, network = 1))
    private var interrupted = false

    /** Something that waits for a connection as long as it takes, and then needs it for [seconds]. */
    private suspend fun download(seconds: Int): String =
        connection.whileWorking("no internet") {
            try {
                var left = seconds
                while (left > 0) {
                    delay(1_000)
                    if (connection.value.state == WORKING) left--
                }
                "done"
            } finally {
                if (connection.value.state != WORKING) interrupted = true
            }
        }

    private suspend fun TestScope.givesUpAfter(seconds: Int): Int {
        val message = try {
            download(seconds)
        } catch (e: IOException) {
            e.message
        }
        assertEquals("no internet", message)
        assertTrue("nobody goes on waiting", interrupted)
        return (currentTime / 1_000).toInt()
    }

    @Test
    fun itTakesAsLongAsItTakesWithAConnection() = runTest {
        assertEquals("done", download(600))
        assertEquals(600_000, currentTime)
    }

    @Test
    fun withoutAnyConnectionItDoesNotEvenBegin() = runTest {
        connection.value = Connection.NONE
        val message = try {
            connection.whileWorking<Unit>("no internet") { throw AssertionError("has begun") }
            null
        } catch (e: IOException) {
            e.message
        }
        assertEquals("no internet", message)
        assertEquals(0, currentTime)
    }

    @Test
    fun aNetworkWithoutInternetIsNotWaitedForForever() = runTest {
        connection.value = Connection(UNSURE, network = 1)
        assertEquals(15, givesUpAfter(5))
    }

    @Test
    fun aNewNetworkGetsTheTimeToBeChecked() = runTest {
        connection.value = Connection(UNSURE, network = 1)
        launch {
            delay(8_500)
            connection.value = Connection(WORKING, network = 1)
        }
        assertEquals("done", download(5))
        assertEquals(13_000, currentTime)
    }

    @Test
    fun aShortOutageDoesNotEndIt() = runTest {
        launch {
            repeat(3) {
                delay(10_500)
                connection.value = Connection.NONE
                delay(10_000)
                connection.value = Connection(WORKING, network = 2L + it)
            }
        }
        assertEquals("done", download(40))
        assertEquals(70_000, currentTime)
    }

    @Test
    fun aLongOneDoes() = runTest {
        launch {
            delay(10_500)
            connection.value = Connection.NONE
        }
        assertEquals(25, givesUpAfter(40))
    }

    @Test
    fun itsOwnProblemsArePassedOn() = runTest {
        val message = try {
            connection.whileWorking<Unit>("no internet") { throw IOException("server is full") }
            null
        } catch (e: IOException) {
            e.message
        }
        assertEquals("server is full", message)
    }

    @Test
    fun whoeverIsNoLongerInterestedEndsItAll() = runTest {
        connection.value = Connection(UNSURE, network = 1)
        val job = launch { connection.whileWorking<Unit>("no internet") { awaitCancellation() } }
        delay(5_000)
        job.cancel()
        delay(60_000)
        assertTrue(job.isCancelled)
    }
}

package dev.edde746.trackers

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class ServiceChannelTest {
    private val service = TrackerService.TRAKT

    @Test
    fun anUnconfinedChannelKeepsTakingWritesAfterOneThatSentNothing() = runTest {
        val channel = ServiceChannel(CoroutineScope(Dispatchers.Unconfined), service)
        val sent = mutableListOf<Int>()
        assertTrue(channel.submit(null, 1.seconds) { SendResult.NOT_SENT }.await())
        assertTrue(channel.submit(null, 1.seconds) { sent += 2; SendResult.NOT_SENT }.await())
        assertTrue(channel.submit(null, Duration.ZERO) { sent += 3; SendResult.SENT }.await())
        assertEquals(listOf(2, 3), sent)
    }

    @Test
    fun aChannelWhoseScopeIsAlreadyCancelledAnswersFalseAndSendsNothing() = runTest {
        for (dispatcher in listOf(Dispatchers.Unconfined, Dispatchers.Default)) {
            val scope = CoroutineScope(Job() + dispatcher).also { it.cancel() }
            val channel = ServiceChannel(scope, service)
            var sent = false
            assertFalse(channel.submit(null, 1.seconds) { sent = true; SendResult.SENT }.await(), "$dispatcher")
            assertFalse(channel.submit(ScrobbleState.STOP, 1.seconds) { sent = true; SendResult.SENT }.await(), "$dispatcher")
            assertFalse(sent, "$dispatcher")
        }
    }

    @Test
    fun cancellingTheScopeAnswersWhatWaitsFalse() = runTest {
        val scope = CoroutineScope(Job() + coroutineContext[kotlin.coroutines.ContinuationInterceptor]!!)
        val channel = ServiceChannel(scope, service)
        val hold = CompletableDeferred<Unit>()
        val running = channel.submit(null, 1.seconds) { hold.await(); SendResult.SENT }
        val waiting = channel.submit(null, 1.seconds) { SendResult.SENT }
        runCurrent()
        scope.cancel()
        assertFalse(running.await())
        assertFalse(waiting.await())
    }

    @Test
    fun writesGoInOrderWithTheirSpacingAndAServiceWaitHoldsTheNext() = runTest {
        val channel = ServiceChannel(backgroundScope, service)
        val at = mutableListOf<Long>()
        channel.submit(null, 1.seconds) { at += testScheduler.currentTime; SendResult.SENT }
        channel.submit(null, 1.seconds) { at += testScheduler.currentTime; SendResult.retryAfter(30.seconds) }
        channel.submit(null, 1.seconds) { at += testScheduler.currentTime; SendResult.NOT_SENT }
        channel.submit(null, 1.seconds) { at += testScheduler.currentTime; SendResult.SENT }.await()
        assertEquals(listOf(0L, 1_000L, 31_000L, 31_000L), at)
    }

    @Test
    fun settleWaitsOutTheSpacingAfterTheLastWrite() = runTest {
        val channel = ServiceChannel(backgroundScope, service)
        channel.submit(null, 2.seconds) { SendResult.SENT }
        channel.submit(null, 2.seconds) { SendResult.SENT }
        channel.settle()
        assertEquals(4_000L, testScheduler.currentTime)
        channel.settle()
        assertEquals(4_000L, testScheduler.currentTime, "nothing left to wait for")
    }

    @Test
    fun clearDropsWhatWaitsAndTheRunningWriteFinishes() = runTest {
        val channel = ServiceChannel(backgroundScope, service)
        val hold = CompletableDeferred<Unit>()
        val running = channel.submit(null, 1.seconds) { hold.await(); SendResult.SENT }
        var later = false
        val waiting = channel.submit(null, 1.seconds) { later = true; SendResult.SENT }
        runCurrent()
        channel.clear()
        hold.complete(Unit)
        assertTrue(running.await())
        assertFalse(waiting.await())
        advanceTimeBy(5.seconds)
        assertFalse(later)
        assertTrue(channel.submit(null, 1.seconds) { SendResult.SENT }.await(), "the channel goes on")
    }

    @Test
    fun aBurstOfReportsShedsTheOldestNonStopOne() = runTest {
        val channel = ServiceChannel(backgroundScope, service)
        val hold = CompletableDeferred<Unit>()
        channel.submit(null, Duration.ZERO) { hold.await(); SendResult.SENT }
        runCurrent()
        val reports = listOf(ScrobbleState.STOP, ScrobbleState.START, ScrobbleState.PAUSE, ScrobbleState.START, ScrobbleState.STOP)
            .map { state -> channel.submit(state, Duration.ZERO) { SendResult.SENT } }
        hold.complete(Unit)
        assertEquals(listOf(true, false, true, true, true), reports.map { it.await() })
    }

    @Test
    fun aWriteThatThrowsIsLoggedByItsClassAndTheChannelGoesOn() = runTest {
        val lines = mutableListOf<String>()
        val channel = ServiceChannel(backgroundScope, service) { _, message -> lines += message }
        assertTrue(channel.submit(null, 1.seconds) { throw IllegalStateException("token=secret-Q7w9") }.await())
        assertTrue(channel.submit(null, 1.seconds) { SendResult.SENT }.await())
        assertEquals(listOf("trakt: write failed unexpectedly (IllegalStateException)"), lines)
    }

    @Test
    fun aLoggerThatThrowsNeitherFailsAWriteNorStopsTheChannel() = runTest {
        var calls = 0
        val channel = ServiceChannel(backgroundScope, service) { _, _ -> calls++; error("logger broke") }
        assertTrue(channel.submit(null, 1.seconds) { throw IllegalStateException("write") }.await())
        assertTrue(channel.submit(null, 1.seconds) { throw IllegalStateException("write") }.await())
        assertTrue(channel.submit(null, 1.seconds) { SendResult.SENT }.await())
        assertEquals(1, calls, "a broken logger isn't called again")
    }

    @Test
    fun submitsFromManyThreadsEachRunOnce() = runTest {
        val channel = ServiceChannel(CoroutineScope(Dispatchers.Default), service)
        val ran = mutableListOf<Int>()
        val answers = withContext(Dispatchers.Default) {
            (0 until 200).map { n ->
                async { channel.submit(null, 1.milliseconds) { ran += n; SendResult.NOT_SENT }.await() }
            }.awaitAll()
        }
        channel.settle()
        assertTrue(answers.all { it })
        assertEquals((0 until 200).toSet(), ran.toSet())
        assertEquals(200, ran.size)
    }
}

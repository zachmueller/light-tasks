package com.zachmueller.tasks

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Opening Tasks or coming back to Upcoming doesn't refetch within a minute of the last fetch. */
class RefreshThrottleTest {
    private val last = 1_000_000L
    private val minute = REFRESH_THROTTLE.inWholeMilliseconds

    @Test
    fun underAMinuteSinceTheLastFetchDoesNotFetch() {
        assertFalse(refreshDueOnShow(last, last, mustCheck = false))
        assertFalse(refreshDueOnShow(last + minute - 1, last, mustCheck = false))
    }

    @Test
    fun aMinuteOrMoreFetches() {
        assertTrue(refreshDueOnShow(last + minute, last, mustCheck = false))
        assertTrue(refreshDueOnShow(last + 10 * minute, last, mustCheck = false))
    }

    @Test
    fun noRecordedFetchFetches() {
        assertTrue(refreshDueOnShow(last, lastFetchMillis = null, mustCheck = false))
    }

    @Test
    fun somethingToSendOrCheckAlwaysFetches() {
        assertTrue(refreshDueOnShow(last + 1, last, mustCheck = true))
    }

    @Test
    fun aClockSetBackFetches() {
        assertTrue(refreshDueOnShow(last - 1, last, mustCheck = false))
    }
}

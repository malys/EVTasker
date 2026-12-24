package com.evsuite.tasker.util

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The clock behind the "drive duration" condition.
 *
 * What is worth guarding is the null: the whole condition rests on "not knowing when the
 * drive started" being different from "it started now".
 */
class DriveClockTest {

    @After
    fun tearDown() = DriveClock.reset()

    @Test
    fun `no ignition seen yet means unknown, not zero`() {
        DriveClock.reset()
        assertNull(DriveClock.minutes(nowMs = 10_000L))
    }

    @Test
    fun `minutes count from the ignition transition`() {
        DriveClock.start(nowMs = 0L)
        assertEquals(0, DriveClock.minutes(nowMs = 59_999L))
        assertEquals(1, DriveClock.minutes(nowMs = 60_000L))
        assertEquals(90, DriveClock.minutes(nowMs = 90 * 60_000L))
    }

    @Test
    fun `a clock that jumps backwards reports zero rather than a negative drive`() {
        // The head unit sets its clock from the network once it wakes; a drive that started
        // "in the future" must not make every duration comparison come out true.
        DriveClock.start(nowMs = 10 * 60_000L)
        assertEquals(0, DriveClock.minutes(nowMs = 0L))
    }

    @Test
    fun `a new drive restarts the count`() {
        DriveClock.start(nowMs = 0L)
        DriveClock.start(nowMs = 60 * 60_000L)
        assertEquals(0, DriveClock.minutes(nowMs = 60 * 60_000L))
    }

    // ---------- Resume after a service restart ----------

    private val open = DriveClock.Saved(bootCount = 7, startedAtMs = 1_000L, ended = false)

    @Test
    fun `a restart within the same boot resumes the open drive`() {
        assertEquals(1_000L, DriveClock.resumable(open, bootCount = 7, nowMs = 60 * 60_000L))
    }

    @Test
    fun `a drive from another boot is never resumed`() {
        assertNull(DriveClock.resumable(open, bootCount = 8, nowMs = 60 * 60_000L))
    }

    @Test
    fun `a drive already switched off is never resumed`() {
        assertNull(DriveClock.resumable(open.copy(ended = true), bootCount = 7, nowMs = 60 * 60_000L))
    }

    @Test
    fun `no boot count or no record means a new drive`() {
        assertNull(DriveClock.resumable(open, bootCount = null, nowMs = 60 * 60_000L))
        assertNull(DriveClock.resumable(null, bootCount = 7, nowMs = 60 * 60_000L))
    }

    @Test
    fun `a start later than the boot clock now is not this boot's`() {
        assertNull(DriveClock.resumable(open, bootCount = 7, nowMs = 500L))
    }
}

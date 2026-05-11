// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 The Official Mesh Admin

package org.officialmesh.remote

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-function tests for [hookMatchesPending], the gate the schedule dialog
 * uses to decide whether a list-refresh confirms the user's edit.  Strict
 * matching on the field the user actually set is what defends the
 * dismiss-on-stale-late-ack race that the comment in HooksFragment.kt
 * documents — a regression here would silently re-open it.
 */
class HookMatchesPendingTest {

    private fun item(
        cron: List<String> = emptyList(),
        every: String? = null,
    ): HookItem = HookItem(name = "h", type = "shell", enabled = true, cron = cron, every = every)

    @Test fun every_matchesWhenIntervalEqualAndCronEmpty() {
        assertTrue(hookMatchesPending(item(every = "5m"), expectedCron = null, expectedEvery = "5m"))
    }

    @Test fun every_rejectsWhenIntervalDiffers() {
        assertFalse(hookMatchesPending(item(every = "10m"), expectedCron = null, expectedEvery = "5m"))
    }

    @Test fun every_rejectsWhenStaleCronStillPresent() {
        // Stale opposite-mode field on the device — should not confirm a
        // newly-sent EVERY schedule.
        assertFalse(hookMatchesPending(
            item(cron = listOf("* * * * *"), every = "5m"),
            expectedCron = null,
            expectedEvery = "5m",
        ))
    }

    @Test fun cron_matchesWhenLinesEqualAndEveryNull() {
        val lines = listOf("0 9 * * *", "0 18 * * *")
        assertTrue(hookMatchesPending(item(cron = lines), expectedCron = lines, expectedEvery = null))
    }

    @Test fun cron_rejectsWhenLineOrderDiffers() {
        assertFalse(hookMatchesPending(
            item(cron = listOf("0 18 * * *", "0 9 * * *")),
            expectedCron = listOf("0 9 * * *", "0 18 * * *"),
            expectedEvery = null,
        ))
    }

    @Test fun cron_rejectsWhenLineCountDiffers() {
        assertFalse(hookMatchesPending(
            item(cron = listOf("0 9 * * *")),
            expectedCron = listOf("0 9 * * *", "0 18 * * *"),
            expectedEvery = null,
        ))
    }

    @Test fun cron_rejectsWhenStaleEveryStillPresent() {
        assertFalse(hookMatchesPending(
            item(cron = listOf("* * * * *"), every = "5m"),
            expectedCron = listOf("* * * * *"),
            expectedEvery = null,
        ))
    }

    @Test fun lateAckRaceScenario_dismissDoesNotFireUntilDeviceReflectsLatestAttempt() {
        // The race the helper exists to defend: user submits attempt 1
        // (schedule A), times out, retries with attempt 2 (schedule B).
        // A late attempt-1 ack triggers a list refresh while attempt 2 is
        // still in flight; the device still reports schedule A.  The pending
        // edit is for B, so the dialog must NOT dismiss.
        val attempt1 = listOf("0 9 * * *")
        val attempt2 = listOf("0 18 * * *")
        val deviceStillShowsAttempt1 = item(cron = attempt1)
        assertFalse(hookMatchesPending(
            deviceStillShowsAttempt1,
            expectedCron = attempt2,
            expectedEvery = null,
        ))
        // Once attempt 2 lands and a later list refresh reports schedule B,
        // the dialog dismisses correctly.
        val deviceNowShowsAttempt2 = item(cron = attempt2)
        assertTrue(hookMatchesPending(
            deviceNowShowsAttempt2,
            expectedCron = attempt2,
            expectedEvery = null,
        ))
    }
}

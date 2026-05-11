// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 The Official Mesh Admin

package org.officialmesh.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-function tests for the hook schedule client-side validators
 * defined alongside HooksFragment.  These are the gates the dialog uses
 * before sending a `set_schedule` op, so a regression here would surface
 * as a confusing user-facing error from meshbot instead of a clear
 * inline TextInputLayout error.
 */
class ScheduleValidationTest {

    @Test fun every_acceptsCanonicalUnits() {
        listOf("30s", "5m", "2h", "1d", "2w", "1s", "999w").forEach {
            assertTrue("expected '$it' to be valid", isValidEvery(it))
        }
    }

    @Test fun every_trimsWhitespace() {
        assertTrue(isValidEvery("  30m  "))
    }

    @Test fun every_rejectsZero() {
        listOf("0s", "0m", "0h", "0d", "0w").forEach {
            assertFalse("expected '$it' to be rejected", isValidEvery(it))
        }
    }

    @Test fun every_rejectsBadUnit() {
        listOf("5", "5x", "5min", "h5", "5 m", "-5m", "5.5m", "").forEach {
            assertFalse("expected '$it' to be rejected", isValidEvery(it))
        }
    }

    @Test fun cronLine_acceptsFiveFields() {
        listOf(
            "* * * * *",
            "0 9 * * 1-5",
            "*/15 * * * *",
            "45 7 * * *",
            "0,30 * * * *",
        ).forEach {
            assertTrue("expected '$it' to pass", isValidCronLine(it))
        }
    }

    @Test fun cronLine_collapsesRepeatedWhitespace() {
        // Multiple spaces / tabs between fields should still parse to 5 fields.
        assertTrue(isValidCronLine("0   9 * \t* 1"))
    }

    @Test fun cronLine_rejectsWrongFieldCount() {
        listOf("", "* * * *", "* * * * * *", "0 9").forEach {
            assertFalse("expected '$it' to be rejected", isValidCronLine(it))
        }
    }

    @Test fun scheduleSubtitle_formatsByMode() {
        val cron = HookItem("daily", "scheduled", true, cron = listOf("0 9 * * *"))
        val multi = HookItem("twice", "scheduled", true, cron = listOf("0 9 * * *", "0 17 * * *"))
        val every = HookItem("ping", "scheduled", true, every = "30m")
        val none = HookItem("react", "keyword", true)

        assertEquals("scheduled · 0 9 * * *", scheduleSubtitle(cron))
        assertEquals("scheduled · 0 9 * * *, 0 17 * * *", scheduleSubtitle(multi))
        assertEquals("scheduled · every 30m", scheduleSubtitle(every))
        assertEquals("keyword", scheduleSubtitle(none))
    }
}

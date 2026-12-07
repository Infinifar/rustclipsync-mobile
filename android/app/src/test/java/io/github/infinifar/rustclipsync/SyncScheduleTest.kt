package io.github.infinifar.rustclipsync

import org.junit.Assert.*
import org.junit.Test

class SyncScheduleTest {
    @Test fun aSendOnlyForegroundHasAChanceToServiceDurableUploads() {
        assertEquals(SyncSchedule.Tick.FOREGROUND_PENDING,
            SyncSchedule.tick(false, false, true, false, true, true, false, pending = true))
        assertEquals(SyncSchedule.Tick.FOREGROUND_PENDING,
            SyncSchedule.tick(true, true, true, false, true, true, true, pending = true))
        assertEquals(SyncSchedule.Tick.NONE,
            SyncSchedule.tick(false, false, true, false, true, true, false, pending = true, paused = true))
    }

    @Test fun anEnabledSessionReceivesWhileTheAppIsOpen() {
        assertEquals(SyncSchedule.Tick.FOREGROUND_RECEIVE,
            SyncSchedule.tick(true, true, true, false, true, true, true))
        assertEquals(SyncSchedule.Tick.BACKGROUND,
            SyncSchedule.tick(true, true, true, false, false, false, true))
    }
    @Test fun dialogsSendOnlyAndInactiveSessionsDoNotGrantForegroundClipboardAccess() {
        assertEquals(SyncSchedule.Tick.NONE, SyncSchedule.tick(true, true, true, false, true, false, true))
        assertEquals(SyncSchedule.Tick.NONE, SyncSchedule.tick(true, true, true, false, true, true, false))
        for ((enabled, running, connected, busy) in listOf(
            listOf(false, true, true, false), listOf(true, true, false, false), listOf(true, true, true, true))) {
            for (foreground in listOf(true, false)) {
                assertEquals(SyncSchedule.Tick.NONE,
                    SyncSchedule.tick(enabled, running, connected, busy, foreground, true, true))
            }
        }
    }

    @Test fun foregroundReceiveKeepsItsExistingOptInEvenIfServiceCannotRun() {
        assertEquals(SyncSchedule.Tick.FOREGROUND_RECEIVE,
            SyncSchedule.tick(true, false, true, false, true, true, true))
        assertEquals(SyncSchedule.Tick.NONE,
            SyncSchedule.tick(true, false, true, false, false, false, true))
    }

    @Test fun onlyOptedInCredentialsCanStartAConnectionOnForegroundReturn() {
        assertTrue(SyncSchedule.canReconnect(true, true, false, true, true, false, false, false))
        assertFalse(SyncSchedule.canReconnect(false, true, false, true, true, false, false, false))
        assertFalse(SyncSchedule.canReconnect(true, false, false, true, true, false, false, false))
        assertFalse(SyncSchedule.canReconnect(true, true, true, true, true, false, false, false))
        assertFalse(SyncSchedule.canReconnect(true, true, false, true, true, false, false, true))
        assertFalse(SyncSchedule.canReconnect(true, true, false, true, false, false, false, false))
    }

    @Test fun backgroundRecoveryRequiresAnAlreadyRunningServiceAndNativeSession() {
        assertTrue(SyncSchedule.canReconnect(true, true, false, false, false, true, true, false))
        assertFalse(SyncSchedule.canReconnect(true, true, false, false, false, true, false, false))
        assertFalse(SyncSchedule.canReconnect(true, true, false, false, false, false, true, false))
    }
    @Test fun removingTheTaskRetainsAnExplicitlyEnabledConnectedService() {
        assertTrue(SyncSchedule.keepServiceOnTaskRemoval(true, true))
        assertFalse(SyncSchedule.keepServiceOnTaskRemoval(false, true))
        assertFalse(SyncSchedule.keepServiceOnTaskRemoval(true, false))
    }
}

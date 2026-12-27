package ru.fcensor.android.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import ru.fcensor.android.data.DownloadUiPhase.*

class DownloadAggregateUiTest {
    @Test fun emptyOrPartlySavedBatchDoesNotLookComplete() {
        assertEquals(IDLE, aggregateDownloadPhase(emptyList(), 0, 0))
        assertEquals(IDLE, aggregateDownloadPhase(listOf(COMPLETE, IDLE), 1, 2))
        assertEquals(COMPLETE, aggregateDownloadPhase(listOf(COMPLETE, COMPLETE), 2, 2))
    }
    @Test fun activeTransfersTakePriorityOverPausedOrFailedEntries() {
        assertEquals(DOWNLOADING, aggregateDownloadPhase(listOf(ERROR, PAUSED, DOWNLOADING), 0, 3))
        assertEquals(SAVING, aggregateDownloadPhase(listOf(SAVING, COMPLETE, DOWNLOADING), 1, 3))
        assertEquals(PAUSED, aggregateDownloadPhase(listOf(COMPLETE, PAUSED), 1, 2))
    }
}

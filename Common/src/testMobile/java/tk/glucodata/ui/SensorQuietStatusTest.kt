package tk.glucodata.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class SensorQuietStatusTest {
    @Test fun onlyAnExplicitReasonReplacesWaitingWhileQuiet() {
        val reason = "No reading (data quality)"
        val waiting = "Waiting for a reading"
        assertEquals(reason, sensorCardStatus(reason, true, true, waiting))
        assertEquals(waiting, sensorCardStatus("Connected", true, false, waiting))
        assertEquals(waiting, sensorCardStatus(null, true, true, waiting))
        assertEquals(reason, sensorCardStatus(reason, false, false, waiting))
    }
}

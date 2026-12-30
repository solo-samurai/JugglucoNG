package tk.glucodata

import java.util.Calendar
import org.junit.Assert.assertEquals
import org.junit.Test

class ReadingPipelineTraceTest {
    private fun localTime(year: Int, monthZeroBased: Int, day: Int, hour: Int, minute: Int, second: Int, ms: Int): Long =
        Calendar.getInstance().apply {
            set(year, monthZeroBased, day, hour, minute, second)
            set(Calendar.MILLISECOND, ms)
        }.timeInMillis

    @Test
    fun formatSampleClockOmitsDateOnSameLocalDay() {
        val reference = localTime(2026, Calendar.DECEMBER, 27, 15, 38, 52, 775)
        val sameDay = localTime(2026, Calendar.DECEMBER, 27, 15, 38, 24, 0)
        assertEquals("15:38:24.000", ReadingPipelineTrace.formatSampleClock(sameDay, reference))
    }

    @Test
    fun formatSampleClockIncludesDateWhenSampleIsFromAnotherDay() {
        val reference = localTime(2026, Calendar.DECEMBER, 27, 15, 38, 52, 775)
        val fourDaysEarlier = localTime(2026, Calendar.DECEMBER, 23, 16, 18, 24, 0)
        assertEquals("2026-12-23 16:18:24.000", ReadingPipelineTrace.formatSampleClock(fourDaysEarlier, reference))
    }

    @Test
    fun formatSampleClockReturnsDashForNonPositiveTimestamp() {
        val reference = localTime(2026, Calendar.DECEMBER, 27, 15, 38, 52, 775)
        assertEquals("-", ReadingPipelineTrace.formatSampleClock(0L, reference))
    }
}

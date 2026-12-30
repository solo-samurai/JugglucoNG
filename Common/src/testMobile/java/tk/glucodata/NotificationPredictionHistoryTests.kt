package tk.glucodata

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.data.prediction.WearForecast
import tk.glucodata.data.prediction.WearForecastAnchor
import tk.glucodata.data.prediction.WearForecastLines
import tk.glucodata.data.prediction.GlucosePredictionSeriesKind
import tk.glucodata.data.prediction.PredictiveSimulationSettings
import tk.glucodata.ui.buildPredictionSeriesForChart

class NotificationPredictionHistoryTests {
    @Test
    fun wearForecastStartsAtFilteredChartWhileIdentityUsesTheMeasurement() {
        for (mmol in listOf(false, true)) {
            val unit = if (mmol) 18.0182f else 1f
            val sensor = "X-222227KUFY"
            val measured = (0..15).map { i ->
                val spike = if (i == 15) 50f else 0f
                GlucosePoint(1_800_000_000_000L + i * 60_000L, (100f + spike) / unit, (90f + spike) / unit)
                    .also { it.sensorSerial = sensor }
            }
            val latest = measured.last()
            val shown = DataSmoothing.smoothNativePointsCausal(measured, 3, false, unit).last()
            fun tenths(value: Float) = WearForecastAnchor.tenthsMgdl(value, mmol)
            val anchor = WearForecastAnchor(sensor, latest.timestamp / 1000, tenths(latest.value), 2,
                mmol, 0, 0, tenths(shown.value), tenths(shown.rawValue))
            assertTrue(anchor.matchesReading(latest.timestamp, tenths(latest.value)))
            assertTrue(!anchor.matchesLane(latest.timestamp, latest.value, false))
            val off = buildNotificationPredictionHistory(measured, sensor, mmol, minutes = 0, causal = true)
            assertEquals(latest.value, off.last().value, 0f)
            val series = buildPredictionSeriesForChart(
                points = buildNotificationPredictionHistory(measured, sensor, mmol, minutes = 3, causal = true),
                viewMode = 2,
                journalEntries = emptyList(),
                insulinPresetsById = emptyMap(),
                unit = if (mmol) "mmol/L" else "mg/dL",
                targetLow = 70f / unit,
                targetHigh = 180f / unit,
                settings = PredictiveSimulationSettings(enabled = true, trendMomentumEnabled = false)
            ).associateBy { it.kind }
            val lines = WearForecastLines(series.getValue(GlucosePredictionSeriesKind.AUTO).points,
                series.getValue(GlucosePredictionSeriesKind.RAW).points)
            val reply = requireNotNull(WearForecast.decodeReply(WearForecast.encodeReply(anchor, lines), anchor))
            assertTrue(reply.auto.isNotEmpty())
            assertTrue(reply.raw.isNotEmpty())
        }
    }

    @Test
    fun notificationForecastStartsFromTheRecordAfterSwitchingLanes() {
        for (isMmol in listOf(false, true)) {
            val auto = if (isMmol) 5f else 90f
            val raw = if (isMmol) 4f else 72f
            val recorded = if (isMmol) 7f else 126f
            for (mode in 0..3) {
                val source = (0 until 12).map { i ->
                    GlucosePoint(1_800_000_000_000L + i * 60_000L, auto, raw).also {
                        it.sensorSerial = "X-222227KUFY"
                        it.sealedDisplayValue = recorded
                        it.sealedDisplayViewMode = if (mode % 2 == 0) 1 else 0
                    }
                }
                val history = buildNotificationPredictionHistory(source, "fallback-sensor")
                val series = buildPredictionSeriesForChart(
                    points = history,
                    viewMode = mode,
                    journalEntries = emptyList(),
                    insulinPresetsById = emptyMap(),
                    unit = if (isMmol) "mmol/L" else "mg/dL",
                    targetLow = if (isMmol) 3.9f else 70f,
                    targetHigh = if (isMmol) 10f else 180f,
                    settings = PredictiveSimulationSettings(enabled = true, trendMomentumEnabled = false)
                ).associateBy { it.kind }
                val primaryKind = if (mode % 2 == 0) GlucosePredictionSeriesKind.AUTO else GlucosePredictionSeriesKind.RAW
                assertEquals(recorded, series.getValue(primaryKind).points.first().value, 0.05f)
                assertEquals("X-222227KUFY", history.last().sensorSerial)
                assertEquals(source.last().sealedDisplayViewMode, history.last().sealedDisplayViewMode)
                if (mode == 2) {
                    assertEquals(raw, series.getValue(GlucosePredictionSeriesKind.RAW).points.first().value, 0.05f)
                } else if (mode == 3) {
                    assertEquals(auto, series.getValue(GlucosePredictionSeriesKind.AUTO).points.first().value, 0.05f)
                }
            }
        }
    }

    @Test
    fun historyWithoutARecordUsesTheFallbackSensorAndKeepsTheSourceValues() {
        val point = GlucosePoint(1_800_000_000_000L, 5f, 4f)
        val history = buildNotificationPredictionHistory(listOf(point), "fallback-sensor").single()
        assertEquals("fallback-sensor", history.sensorSerial)
        assertEquals(5f, history.value, 0.001f)
        assertEquals(4f, history.rawValue, 0.001f)
        assertNull(history.sealedDisplayValue)
        assertNull(history.sealedDisplayViewMode)
    }
}

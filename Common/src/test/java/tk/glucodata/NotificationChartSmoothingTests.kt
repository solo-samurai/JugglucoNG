package tk.glucodata

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import tk.glucodata.chart.HistoryChartModelBuilder
import tk.glucodata.chart.MainSensorOwnership

class NotificationChartSmoothingTests {
    @Test fun smoothsTheSignalButPreservesRecordedValuesAndTheirOwners() {
        val points = listOf(100f, 100f, 220f, 100f, 100f).mapIndexed { i, value ->
            GlucosePoint(i*60_000L, value, value).also {
                it.sensorSerial = "A"
                it.sealedDisplayValue = 125f
                it.sealedDisplayViewMode = 0
                it.uncertainty = GlucoseUncertainty(value - 20f, value + 10f)
            }
        }
        val smoothed = NotificationChartModelSource.smoothPoints(points, 3, false)
        assertNotEquals(points[2].value, smoothed[2].value)
        smoothed.forEach {
            assertEquals("A", it.sensorSerial)
            assertEquals(125f, it.sealedDisplayValue, 0.001f)
            assertEquals(0, it.sealedDisplayViewMode)
        }
        val model = HistoryChartModelBuilder.build(
            listOf(HistoryChartModelBuilder.SeriesInput("A", true, 0, 0, smoothed)),
            MainSensorOwnership.NONE, HistoryChartModelBuilder.Calibration { _, _, _, _ -> null },
        )
        assertEquals(125f, model.primary!!.valueAt(points[2].timestamp)!!, 0.001f)
        val interval = model.primary!!.runs.first().points[2].uncertainty!!
        assertEquals(105f, interval.lower, 0.001f)
        assertEquals(135f, interval.upper, 0.001f)
    }

    @Test fun neverSmoothsAcrossSensorReplacement() {
        val points = (0..5).map { i ->
            GlucosePoint(i*60_000L, if (i < 3) 100f else 250f, 0f).also {
                it.sensorSerial = if (i < 3) "A" else "B"
            }
        }
        val smoothed = NotificationChartModelSource.smoothPoints(points, 5, false)
        assertEquals(points.map { it.value }, smoothed.map { it.value })
    }

    @Test fun kalmanMatchesLiveOnBothLanesBeforeThinningAndRestartsAtReplacement() {
        for (mmol in listOf(false, true)) {
            val scale = if (mmol) 18.0182f else 1f
            val points = listOf(110f, 110f, 170f, 95f, 240f).mapIndexed { i, value ->
                GlucosePoint(i * 60_000L, value / scale, if (i == 1) 0f else (value - 15f) / scale).also {
                    it.sensorSerial = if (i < 4) "first" else "second"
                    it.sealedDisplayValue = 120f / scale
                }
            }
            val live = DataSmoothing.smoothNativePointsCausal(points, 3, false, scale)
            val curve = NotificationChartModelSource.smoothPoints(points, 13, 0, true, mmol)
            assertEquals(live.map { it.value }, curve.map { it.value })
            assertEquals(live.map { it.rawValue }, curve.map { it.rawValue })
            assertEquals(0f, curve[1].rawValue, 0f)
            assertEquals(240f / scale, curve.last().value, 0.001f)
            assertEquals(120f / scale, curve[2].sealedDisplayValue, 0f)
            val thinner = NotificationChartModelSource.smoothPoints(points, 2, 3, true, mmol)
            assertEquals(curve[2].timestamp, thinner.first().timestamp)
            assertEquals(curve[2].value, thinner.first().value, 0f)
            assertEquals(points, NotificationChartModelSource.smoothPoints(points, 0, 0, true, mmol))
        }
    }
}

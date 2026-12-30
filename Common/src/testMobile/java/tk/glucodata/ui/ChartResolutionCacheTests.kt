package tk.glucodata.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import tk.glucodata.chart.HistoryChartModel
import tk.glucodata.chart.MainSensorOwnership
import tk.glucodata.data.prediction.PredictiveSimulationSettings

class ChartResolutionCacheTests {
    private fun inputs(
        data: List<GlucosePoint> = emptyList(),
        multiSensorDisplay: MultiSensorDisplayData = MultiSensorDisplayData.EMPTY,
        calibrationRevision: Long = 0L,
        selectionRevision: Long = 0L,
        smoothing: Int = 0,
        causal: Boolean = false,
        viewMode: Int = 0,
        ownership: MainSensorOwnership = MainSensorOwnership.NONE,
    ) = ChartResolutionInputs(
        data, multiSensorDisplay, smoothing, 0, ownership,
        calibrationRevision, viewMode, false, false, "A", 0, selectionRevision = selectionRevision, causalSmoothing = causal,
    )

    private fun resolution() = ChartResolution(emptyList(), emptyList(), HistoryChartModel.EMPTY)

    @Test fun returningWithSameInputsReusesTheCompletedChart() {
        val cache = ChartResolutionCache()
        val result = resolution()
        cache.put(inputs(), result)
        assertSame(result, cache.get(inputs()))
    }

    @Test fun returningWithCopiedPreviousSeriesWrapperReusesTheCompletedChart() {
        val cache = ChartResolutionCache()
        val prev = PeerSensorSeries("P1", 0, 1, listOf(GlucosePoint(5.5f, "00:01", 1000L, rawValue = 5.5f)))
        val previous = PreviousChart(series = listOf(prev), unit = "mmol/L")
        assertSame(previous, previous.excluding(listOf("ACTIVE")))

        val firstDisplay = MultiSensorDisplayData.EMPTY.copy(previousSeries = previous.series)
        val secondDisplay = MultiSensorDisplayData.EMPTY.copy(previousSeries = previous.series)
        assertNotSame(firstDisplay, secondDisplay)

        val result = resolution()
        cache.put(inputs(multiSensorDisplay = firstDisplay), result)
        assertSame(result, cache.get(inputs(multiSensorDisplay = secondDisplay)))

        val differentPrev = PeerSensorSeries("P2", 0, 2, listOf(GlucosePoint(6.0f, "00:02", 2000L, rawValue = 6.0f)))
        assertNull(cache.get(inputs(multiSensorDisplay = MultiSensorDisplayData.EMPTY.copy(previousSeries = listOf(differentPrev)))))
    }

    @Test fun derivedCachePreservesIdentityAcrossTabReturnAndRecomputesOnChange() {
        val cache = DashboardDerivedCache()
        val points = listOf(
            GlucosePoint(5.5f, "00:01", 1000L, rawValue = 5.5f, sensorSerial = "A"),
            GlucosePoint(6.0f, "00:02", 2000L, rawValue = 6.0f, sensorSerial = "HIDDEN"),
        )
        val hiddenChart = PreviousChart(hidden = listOf("HIDDEN"), unit = "mmol/L")
        val firstVisible = cache.visibleHistory(points, hiddenChart)
        val secondVisible = cache.visibleHistory(points, hiddenChart)
        assertSame(firstVisible, secondVisible)
        assertEquals(1, firstVisible.size)

        var smoothCalls = 0
        val bucketMs = 5 * 60_000L
        val s1 = cache.smoothedConsumerHistory(points, 5, 5, nowMillis = bucketMs + 10_000L) { smoothCalls++; points.take(1) }
        val s2 = cache.smoothedConsumerHistory(points, 5, 5, nowMillis = bucketMs + 20_000L) { smoothCalls++; points.take(1) }
        assertSame(s1, s2)
        assertEquals(1, smoothCalls)
        // Crossing into the next collapse bucket invalidates the cache so newly closed readings appear.
        cache.smoothedConsumerHistory(points, 5, 5, nowMillis = bucketMs * 2 + 1_000L) { smoothCalls++; points }
        assertEquals(2, smoothCalls)
        cache.smoothedConsumerHistory(points, 10, 0) { smoothCalls++; points.take(1) }
        assertEquals(3, smoothCalls)
        cache.smoothedConsumerHistory(points, 10, 0, causal = true) { smoothCalls++; points.take(1) }
        assertEquals(4, smoothCalls)
        cache.smoothedConsumerHistory(points, 10, 0, causal = true, isMmol = false) { smoothCalls++; points.take(1) }
        assertEquals(5, smoothCalls)

        var predCalls = 0
        val settings = PredictiveSimulationSettings(enabled = true, trendMomentumEnabled = true)
        val p1 = cache.primaryPredictionSeries(points, emptyList(), emptyList(), "mmol/L", 3.9f, 10f, 0, settings, 1L, false) {
            predCalls++
            emptyList()
        }
        val p2 = cache.primaryPredictionSeries(points, emptyList(), emptyList(), "mmol/L", 3.9f, 10f, 0, settings, 1L, false) {
            predCalls++
            emptyList()
        }
        assertSame(p1, p2)
        assertEquals(1, predCalls)
        cache.primaryPredictionSeries(points, emptyList(), emptyList(), "mmol/L", 3.9f, 10f, 0, settings, 2L, false) {
            predCalls++
            emptyList()
        }
        assertEquals(2, predCalls)
        val adaptiveSettings = settings.copy(adaptive = true)
        cache.primaryPredictionSeries(points, emptyList(), emptyList(), "mmol/L", 3.9f, 10f, 0, adaptiveSettings, 2L, false) {
            predCalls++
            emptyList()
        }
        cache.primaryPredictionSeries(points, emptyList(), emptyList(), "mmol/L", 3.9f, 10f, 0, adaptiveSettings, 2L, false) {
            predCalls++
            emptyList()
        }
        assertEquals(4, predCalls)
    }

    @Test fun changedRenderInputsCannotReuseAnOldChart() {
        val cache = ChartResolutionCache()
        cache.put(inputs(), resolution())
        assertNull(cache.get(inputs(calibrationRevision = 1)))
        assertNull(cache.get(inputs(selectionRevision = 1)))
        assertNull(cache.get(inputs(smoothing = 5)))
        assertNull(cache.get(inputs(causal = true)))
        assertNull(cache.get(inputs(viewMode = 1)))
        assertNull(cache.get(inputs(ownership = MainSensorOwnership(mapOf(0L to "B"), 100_000_000L))))
        // A fresh data snapshot is distinct even if it compares equal.
        assertNull(cache.get(inputs(data = ArrayList())))
    }

    @Test fun settlingRevisionCannotReturnACachedChartOrStartAReplacement() {
        val cache = ChartResolutionCache()
        val inputs = inputs()
        assertNull(cache.resolveCurrent(inputs, { false }) { error("unexpected resolution") })
        cache.put(inputs, resolution())
        assertNull(cache.resolveCurrent(inputs, { false }) { error("unexpected resolution") })
    }

    @Test fun calibrationChangingDuringSynchronousBuildCannotCacheOrPublishThatChart() {
        val cache = ChartResolutionCache()
        val inputs = inputs()
        var settled = true
        assertNull(cache.resolveCurrent(inputs, { settled }) {
            settled = false
            resolution()
        })
        assertNull(cache.get(inputs))
        settled = true
        val current = resolution()
        assertSame(current, cache.resolveCurrent(inputs, { settled }) { current })
        assertSame(current, cache.get(inputs))
    }

    @Test fun cacheRetainsOnlyTwoRecentCharts() {
        val cache = ChartResolutionCache()
        val first = resolution()
        val second = resolution()
        cache.put(inputs(viewMode = 0), first)
        cache.put(inputs(viewMode = 1), second)
        assertSame(first, cache.get(inputs(viewMode = 0)))
        cache.put(inputs(viewMode = 2), resolution())
        assertNull(cache.get(inputs(viewMode = 0)))
        assertSame(second, cache.get(inputs(viewMode = 1)))
    }
}

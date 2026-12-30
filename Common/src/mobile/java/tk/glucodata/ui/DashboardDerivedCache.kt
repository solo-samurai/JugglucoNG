package tk.glucodata.ui

import tk.glucodata.data.journal.JournalChartMarker
import tk.glucodata.data.journal.JournalEntry
import tk.glucodata.data.journal.JournalFood
import tk.glucodata.data.journal.JournalInsulinPreset
import tk.glucodata.data.prediction.GlucosePredictionSeries
import tk.glucodata.data.prediction.PredictiveSimulationSettings

/**
 * Single-entry caches scoped to [tk.glucodata.ui.viewmodel.DashboardViewModel] so switching back
 * to the Dashboard tab reuses already-derived series, markers, and predictions instead of
 * recomputing them synchronously on the main thread during composition frame 1.
 *
 * Every entry checks exact input identity (reference identity for large collections, value
 * equality for scalars/settings) so any real data or settings change computes immediately.
 */
internal class DashboardDerivedCache {
    private var visiblePoints: List<GlucosePoint>? = null
    private var visibleHidden: List<String>? = null
    private var visibleResult: List<GlucosePoint>? = null

    fun visibleHistory(
        points: List<GlucosePoint>,
        previous: PreviousChart,
    ): List<GlucosePoint> {
        if (previous.hidden.isEmpty()) return points
        if (visiblePoints === points && visibleHidden == previous.hidden) {
            visibleResult?.let { return it }
        }
        val computed = previous.visible(points)
        visiblePoints = points
        visibleHidden = previous.hidden
        visibleResult = computed
        return computed
    }

    private var smoothedPoints: List<GlucosePoint>? = null
    private var smoothedWindow: Int = Int.MIN_VALUE
    private var smoothedCollapse: Int = Int.MIN_VALUE
    private var smoothedCollapseBucket: Long = Long.MIN_VALUE
    private var smoothedCausal: Boolean = false
    private var smoothedIsMmol: Boolean = true
    private var smoothedResult: List<GlucosePoint>? = null

    fun smoothedConsumerHistory(
        points: List<GlucosePoint>,
        evaluationSmoothingMinutes: Int,
        evaluationCollapseMinutes: Int,
        nowMillis: Long = System.currentTimeMillis(),
        causal: Boolean = false,
        isMmol: Boolean = true,
        compute: () -> List<GlucosePoint>,
    ): List<GlucosePoint> {
        val collapseBucket = if (evaluationCollapseMinutes > 0) {
            nowMillis / (evaluationCollapseMinutes * 60_000L)
        } else {
            Long.MIN_VALUE
        }
        if (smoothedPoints === points &&
            smoothedWindow == evaluationSmoothingMinutes &&
            smoothedCollapse == evaluationCollapseMinutes &&
            smoothedCollapseBucket == collapseBucket &&
            smoothedCausal == causal &&
            smoothedIsMmol == isMmol
        ) {
            smoothedResult?.let { return it }
        }
        val computed = compute()
        smoothedPoints = points
        smoothedWindow = evaluationSmoothingMinutes
        smoothedCollapse = evaluationCollapseMinutes
        smoothedCollapseBucket = collapseBucket
        smoothedCausal = causal
        smoothedIsMmol = isMmol
        smoothedResult = computed
        return computed
    }

    private var peerDisplayInput: MultiSensorDisplayData? = null
    private var peerDisplaySmoothing: Int = Int.MIN_VALUE
    private var peerDisplayCausal: Boolean = false
    private var peerDisplayIsMmol: Boolean = true
    private var peerDisplayResult: MultiSensorDisplayData? = null

    fun smoothedPeerReadings(
        display: MultiSensorDisplayData,
        evaluationSmoothingMinutes: Int,
        causal: Boolean = false,
        isMmol: Boolean = true,
        compute: () -> MultiSensorDisplayData,
    ): MultiSensorDisplayData {
        if (peerDisplayInput === display &&
            peerDisplaySmoothing == evaluationSmoothingMinutes &&
            peerDisplayCausal == causal &&
            peerDisplayIsMmol == isMmol
        ) {
            peerDisplayResult?.let { return it }
        }
        val computed = compute()
        peerDisplayInput = display
        peerDisplaySmoothing = evaluationSmoothingMinutes
        peerDisplayCausal = causal
        peerDisplayIsMmol = isMmol
        peerDisplayResult = computed
        return computed
    }

    private var baseJournalSource: List<JournalEntry>? = null
    private var baseJournalHidden: Set<tk.glucodata.data.journal.JournalEntryType>? = null
    private var baseJournalResult: List<JournalEntry>? = null

    fun baseDashboardJournalEntries(
        scopedEntries: List<JournalEntry>,
        hiddenTypes: Set<tk.glucodata.data.journal.JournalEntryType>,
        compute: () -> List<JournalEntry>,
    ): List<JournalEntry> {
        if (baseJournalSource === scopedEntries && baseJournalHidden == hiddenTypes) {
            baseJournalResult?.let { return it }
        }
        val computed = compute()
        baseJournalSource = scopedEntries
        baseJournalHidden = hiddenTypes
        baseJournalResult = computed
        return computed
    }

    private var markerEntries: List<JournalEntry>? = null
    private var markerPresets: List<JournalInsulinPreset>? = null
    private var markerFoods: List<JournalFood>? = null
    private var markerUnit: String? = null
    private var markerLocaleTag: String? = null
    private var markerResult: List<JournalChartMarker>? = null

    fun journalRowMarkers(
        entries: List<JournalEntry>,
        presets: List<JournalInsulinPreset>,
        foods: List<JournalFood>,
        unit: String,
        localeTag: String,
        compute: () -> List<JournalChartMarker>,
    ): List<JournalChartMarker> {
        if (sameElementIdentity(markerEntries, entries) &&
            markerPresets === presets &&
            markerFoods === foods &&
            markerUnit == unit &&
            markerLocaleTag == localeTag
        ) {
            markerResult?.let { return it }
        }
        val computed = compute()
        markerEntries = entries
        markerPresets = presets
        markerFoods = foods
        markerUnit = unit
        markerLocaleTag = localeTag
        markerResult = computed
        return computed
    }

    private var primaryPredHistorySource: List<GlucosePoint>? = null
    private var primaryPredHistorySensor: String? = null
    private var primaryPredHistoryResult: List<GlucosePoint>? = null

    fun primaryPredictionHistory(
        consumerHistory: List<GlucosePoint>,
        primarySeries: PeerSensorSeries?,
        sensorName: String,
        filter: () -> List<GlucosePoint>,
    ): List<GlucosePoint> {
        if (primarySeries != null) return primarySeries.points
        if (primaryPredHistorySource === consumerHistory && primaryPredHistorySensor == sensorName) {
            primaryPredHistoryResult?.let { return it }
        }
        val computed = filter()
        primaryPredHistorySource = consumerHistory
        primaryPredHistorySensor = sensorName
        primaryPredHistoryResult = computed
        return computed
    }

    private var predHistory: List<GlucosePoint>? = null
    private var predJournal: List<JournalEntry>? = null
    private var predPresets: List<JournalInsulinPreset>? = null
    private var predUnit: String? = null
    private var predTargetLow: Float = Float.NaN
    private var predTargetHigh: Float = Float.NaN
    private var predViewMode: Int = Int.MIN_VALUE
    private var predSettings: PredictiveSimulationSettings? = null
    private var predCalibrationRevision: Long = Long.MIN_VALUE
    private var predHideInitial: Boolean = false
    private var predResult: List<GlucosePredictionSeries>? = null

    fun primaryPredictionSeries(
        history: List<GlucosePoint>,
        journalEntries: List<JournalEntry>,
        presets: List<JournalInsulinPreset>,
        unit: String,
        targetLow: Float,
        targetHigh: Float,
        viewMode: Int,
        settings: PredictiveSimulationSettings,
        calibrationRevision: Long,
        hideInitial: Boolean,
        compute: () -> List<GlucosePredictionSeries>,
    ): List<GlucosePredictionSeries> {
        if (settings.adaptive) return compute()
        if (predHistory === history &&
            predJournal === journalEntries &&
            predPresets === presets &&
            predUnit == unit &&
            predTargetLow == targetLow &&
            predTargetHigh == targetHigh &&
            predViewMode == viewMode &&
            predSettings == settings &&
            predCalibrationRevision == calibrationRevision &&
            predHideInitial == hideInitial
        ) {
            predResult?.let { return it }
        }
        val computed = compute()
        predHistory = history
        predJournal = journalEntries
        predPresets = presets
        predUnit = unit
        predTargetLow = targetLow
        predTargetHigh = targetHigh
        predViewMode = viewMode
        predSettings = settings
        predCalibrationRevision = calibrationRevision
        predHideInitial = hideInitial
        predResult = computed
        return computed
    }

    private var peerPredPeers: List<PeerSensorSeries>? = null
    private var peerPredJournal: List<JournalEntry>? = null
    private var peerPredPresets: List<JournalInsulinPreset>? = null
    private var peerPredUnit: String? = null
    private var peerPredTargetLow: Float = Float.NaN
    private var peerPredTargetHigh: Float = Float.NaN
    private var peerPredSettings: PredictiveSimulationSettings? = null
    private var peerPredCalibrationRevision: Long = Long.MIN_VALUE
    private var peerPredHideInitial: Boolean = false
    private var peerPredResult: Map<String, List<GlucosePredictionSeries>>? = null

    fun peerPredictionSeries(
        peers: List<PeerSensorSeries>,
        journalEntries: List<JournalEntry>,
        presets: List<JournalInsulinPreset>,
        unit: String,
        targetLow: Float,
        targetHigh: Float,
        settings: PredictiveSimulationSettings,
        calibrationRevision: Long,
        hideInitial: Boolean,
        compute: () -> Map<String, List<GlucosePredictionSeries>>,
    ): Map<String, List<GlucosePredictionSeries>> {
        if (settings.adaptive) return compute()
        if (sameElementIdentity(peerPredPeers, peers) &&
            peerPredJournal === journalEntries &&
            peerPredPresets === presets &&
            peerPredUnit == unit &&
            peerPredTargetLow == targetLow &&
            peerPredTargetHigh == targetHigh &&
            peerPredSettings == settings &&
            peerPredCalibrationRevision == calibrationRevision &&
            peerPredHideInitial == hideInitial
        ) {
            peerPredResult?.let { return it }
        }
        val computed = compute()
        peerPredPeers = peers
        peerPredJournal = journalEntries
        peerPredPresets = presets
        peerPredUnit = unit
        peerPredTargetLow = targetLow
        peerPredTargetHigh = targetHigh
        peerPredSettings = settings
        peerPredCalibrationRevision = calibrationRevision
        peerPredHideInitial = hideInitial
        peerPredResult = computed
        return computed
    }

    private var tempBasalInput: List<JournalEntry>? = null
    private var tempBasalUnit: String? = null
    private var tempBasalLocaleTag: String? = null
    private var tempBasalResult: List<JournalChartMarker> = emptyList()

    fun cachedTempBasalMarkers(
        entries: List<JournalEntry>,
        unit: String,
        localeTag: String,
    ): List<JournalChartMarker>? =
        if (tempBasalInput === entries && tempBasalUnit == unit && tempBasalLocaleTag == localeTag) {
            tempBasalResult
        } else {
            null
        }

    fun storeTempBasalMarkers(
        entries: List<JournalEntry>,
        unit: String,
        localeTag: String,
        markers: List<JournalChartMarker>,
    ) {
        tempBasalInput = entries
        tempBasalUnit = unit
        tempBasalLocaleTag = localeTag
        tempBasalResult = markers
    }

    private fun <T> sameElementIdentity(a: List<T>?, b: List<T>): Boolean {
        if (a === b) return true
        if (a == null || a.size != b.size) return false
        for (i in a.indices) {
            if (a[i] !== b[i]) return false
        }
        return true
    }
}

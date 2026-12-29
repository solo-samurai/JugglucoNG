package tk.glucodata.ui

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.data.journal.JournalChartMarker
import tk.glucodata.data.journal.JournalEntryType
import tk.glucodata.data.journal.JournalMealMacros

class JournalChipDensityTests {
    private val hour = 3_600_000L
    private fun entry(minute: Long, key: Any? = "carbs", width: Float = 80f) =
        JournalChipDensity.Entry(minute * 60_000L, width, key, isMeal = key == "carbs")

    private fun leaders(
        entries: List<JournalChipDensity.Entry>,
        hours: Long = 24,
        width: Float = 360f,
        chipHeight: Float = 26f
    ) = JournalChipDensity.leaders(entries, hours * hour, width, chipHeight, 4f)

    @Test fun sparseThreeDayViewKeepsIndividualLabels() {
        assertArrayEquals(intArrayOf(0, 1, 2), leaders(listOf(entry(0), entry(1440), entry(2880)), hours = 72))
    }

    @Test fun crowdedSixHourViewCompactsLocally() {
        assertArrayEquals(intArrayOf(0, 0, 0, 0), leaders((0L..3L).map { entry(it * 5) }, hours = 6))
    }

    @Test fun largerScreenRetainsLabelsAtTheSameZoom() {
        val entries = listOf(entry(0), entry(120))
        assertArrayEquals(intArrayOf(0, 0), leaders(entries))
        assertArrayEquals(intArrayOf(0, 1), leaders(entries, width = 1200f))
    }

    @Test fun measuredTextSizeAndPreferredHeightAffectOverlap() {
        val entries = listOf(entry(0), entry(240))
        assertArrayEquals(intArrayOf(0, 1), leaders(entries))
        assertArrayEquals(intArrayOf(0, 0), leaders(entries.map { it.copy(width = 120f) }))
        val separateHeights = listOf(entry(0), entry(30).copy(top = 36f))
        assertArrayEquals(intArrayOf(0, 1), leaders(separateHeights))
        assertArrayEquals(intArrayOf(0, 0), leaders(separateHeights, chipHeight = 40f))
    }

    @Test fun mealDensityUsesTheReservedSecondLineEvenForCarbOnlyEntries() {
        val first = entry(0)
        val later = entry(5).copy(top = 30f)
        assertArrayEquals(intArrayOf(0, 1), leaders(listOf(first, later)))
        assertArrayEquals(intArrayOf(0, 0), leaders(listOf(first.copy(height = 38f), later)))
    }

    @Test fun insulinKeepsTheOriginalHorizontalAndVerticalGapThresholds() {
        // At this zoom, 328 minutes is 82 px: beyond the width but within width + gap.
        val first = entry(0, "rapid")
        val later = entry(328, "rapid").copy(top = 29f)
        val meal = entry(2).copy(height = 38f)
        assertArrayEquals(intArrayOf(0, 1, 0), leaders(listOf(first, meal, later)))
        assertArrayEquals(intArrayOf(0, 1), leaders(listOf(first, later.copy(top = 30f))))
        assertArrayEquals(intArrayOf(0, 1), leaders(listOf(first, entry(336, "rapid"))))
    }

    @Test fun onlyAdditiveEntriesOfTheSameIdentityShareTotals() {
        val entries = listOf(
            entry(0, "carbs"), entry(1, "rapid"), entry(2, "basal"), entry(3, null),
            entry(4, "rapid"), entry(5, "carbs"), entry(6, null)
        )
        assertArrayEquals(intArrayOf(0, 1, 2, 3, 1, 0, 6), leaders(entries))
    }

    @Test fun continuousDosesCannotChainIntoOneHugePile() {
        val entries = (0L..47L).map { entry(it * 30, "rapid") }
        val result = leaders(entries)
        assertTrue(result.toSet().size > 1)
        result.indices.groupBy { result[it] }.values.forEach { members ->
            val spanPx = (entries[members.last()].timestamp - entries[members.first()].timestamp) * 360.0 / (24 * hour)
            assertTrue(spanPx < 84.0)
        }
    }

    @Test fun distantDenseHistoryDoesNotCompactASparseNeighbourhood() {
        val entries = (0L..5L).map { entry(it) } + listOf(entry(600), entry(1200))
        val result = leaders(entries)
        assertEquals(6, result[6])
        assertEquals(7, result[7])
    }

    @Test fun emptySpaceAboveTheInsulinBandDoesNotPreventCompaction() {
        val entries = (0L..5L).map { entry(it * 30, "rapid") }
        assertArrayEquals(leaders(entries), leaders(entries.map { it.copy(top = 900f) }))
        assertEquals(1, leaders(entries).toSet().size)
    }

    @Test fun densePilesCanCrossAnUnrelatedEntryWithoutChangingIdentity() {
        val entries = listOf(entry(0, "rapid"), entry(60, "basal"), entry(120, "rapid"))
        assertArrayEquals(intArrayOf(0, 1, 0), leaders(entries))
    }

    @Test fun panDoesNotRegroupTheJournal() {
        val entries = (0L..10L).map { entry(it * 30) }
        // Translating time (equivalent to moving the chart origin) leaves the layout intact.
        assertArrayEquals(leaders(entries), leaders(entries.map { it.copy(timestamp = it.timestamp + 123 * hour) }))
    }

    @Test fun densityFoldsWorkWithExistingPileCountsAndSpread() {
        val entries = (0L..3L).map { entry(it * 5) }
        val result = leaders(entries, hours = 6)
        val placements = JournalChipLayout.place(entries.mapIndexed { index, entry ->
            JournalChipRequest(
                anchorX = 80f + index * 5f, baseTop = 100f, width = entry.width,
                previous = null, foldInto = result[index].takeIf { it != index }, kind = "carbs"
            )
        }, JournalChipLayout.Spec(26f, 10f, 30f, 12f, 4f, 0f, 360f, 8f, 210f))
        val pile = JournalChipLayout.piles(placements, 12f, 8f).single()
        assertEquals(4, pile.size)
        assertEquals(3, placements.count { it.folded })
        val spread = JournalChipLayout.spread(
            placements.map { it.box }, pile, 0f, 360f, 8f, 210f, 4f, 4f, 160f
        )
        assertEquals(0, spread.stuckCount)
    }

    @Test fun visiblePileLeaderNeverFoldsBehindAnOffscreenChip() {
        val folds = arrayOf<Int?>(null, 0, 0, null, null)
        JournalChipDensity.foldInViewport(
            listOf(10L, 10L, 10L, 20L, 20L), listOf(-20f, 2f, 20f, 100f, 110f), folds
        )
        assertEquals(listOf(null, null, 1, null, 3), folds.toList())
    }

    @Test fun pileKeepsWorkingAfterOriginalLeaderLeavesTheComposition() {
        val folds = arrayOfNulls<Int>(3)
        JournalChipDensity.foldInViewport(listOf(10L, 10L, 10L), listOf(2f, 20f, 25f), folds)
        assertEquals(listOf(null, 0, 0), folds.toList())
    }

    @Test fun collapsedMealKeepsCarbAndMacroTotalsWithoutClaimingAMixedPreset() {
        val fast = JournalChartMarker(
            1L, 0L, JournalEntryType.CARBS, "Meal", 1, "", "15 g",
            amount = 15f, durationMinutes = 45,
            mealMacros = JournalMealMacros.from(protein = 8f, fat = null)
        )
        val extended = fast.copy(
            entryId = 2L, amount = 25f, durationMinutes = 240,
            mealMacros = JournalMealMacros.from(protein = 7f, fat = 15f)
        )
        val plain = fast.copy(entryId = 3L, amount = 5f, mealMacros = null)
        assertEquals(
            JournalChipTotal(45f, JournalMealMacros(15f, 15f), null),
            journalChipTotal(listOf(fast, extended, plain))
        )
        assertEquals(45, journalChipTotal(listOf(fast, plain))?.mealDuration)
        assertNull(JournalMealMacros.from(Float.NaN, 0f))
        assertNull(journalChipTotal(listOf(fast, fast.copy(type = JournalEntryType.INSULIN))))
    }

    @Test fun equalDoseAmountsDoNotEraseInsulinIdentity() {
        val rapid = JournalChartMarker(1L, 0L, JournalEntryType.INSULIN, "Rapid", 1, "", "2 U", amount = 2f)
        assertEquals(journalChipKind(rapid), journalChipKind(rapid.copy(entryId = 2L, amount = 4f)))
        assertNotEquals(journalChipKind(rapid), journalChipKind(rapid.copy(title = "Basal")))
        assertNotEquals(journalChipKind(rapid), journalChipKind(rapid.copy(accentColor = 2)))
        val kinds = listOf(rapid, rapid.copy(title = "Basal"), rapid.copy(accentColor = 2)).map(::journalChipKind)
        val placed = JournalChipLayout.place(kinds.map { kind ->
            JournalChipRequest(100f, 100f, 80f, null, stackKey = kind to "2 U", kind = kind)
        }, JournalChipLayout.Spec(26f, 10f, 30f, 12f, 4f, 0f, 360f, 8f, 210f, repeatReach = 100f))
        assertTrue(placed.all { it.tuck == null })
    }

    @Test fun windowSliceRangeMatchesFullHistoryLeadersAcrossBoundariesAndGaps() {
        val durationMillis = 3L * hour
        val chartWidth = 360f
        val chipHeight = 26f
        val gap = 4f
        val maxChipWidth = 100f
        val maxFoldMillis = kotlin.math.ceil(
            (maxChipWidth + gap).toDouble() * durationMillis / chartWidth
        ).toLong().coerceAtLeast(1L)

        // 200 days x 10 entries/day (2,000 entries) with dense meal/bolus clusters separated by gaps.
        val entries = ArrayList<JournalChipDensity.Entry>(2000)
        val ids = LongArray(2000)
        var nextId = 1L
        for (day in 0 until 200) {
            val baseMin = day * 24L * 60L
            val offsets = longArrayOf(480, 485, 495, 510, 750, 755, 1080, 1090, 1105, 1120)
            offsets.forEachIndexed { idx, offsetMin ->
                val isMeal = idx % 2 == 0
                val key = if (isMeal) "carbs" else if (idx % 4 == 1) "rapid" else "basal"
                val w = if (isMeal) 88f else 72f
                entries.add(
                    JournalChipDensity.Entry(
                        timestamp = (baseMin + offsetMin) * 60_000L,
                        width = w,
                        mergeKey = key,
                        top = if (isMeal) 100f else 220f,
                        height = if (isMeal) 38f else 26f,
                        isMeal = isMeal,
                    )
                )
                ids[entries.lastIndex] = nextId++
            }
        }
        val timestamps = LongArray(entries.size) { entries[it].timestamp }
        val fullLeaders = JournalChipDensity.leaders(entries, durationMillis, chartWidth, chipHeight, gap)

        // Check 20 windows cutting directly through dense clusters across the whole history.
        for (probeDay in listOf(0, 1, 17, 50, 99, 145, 199)) {
            for (startMin in listOf(486L, 496L, 752L, 1092L)) {
                val winStart = (probeDay * 24L * 60L + startMin) * 60_000L
                val winEnd = winStart + durationMillis
                val range = JournalChipDensity.windowSliceRange(timestamps, winStart, winEnd, maxFoldMillis)
                assertTrue("slice should stay bounded (${range.count()})", range.count() < 40)
                val slice = entries.subList(range.first, range.last + 1)
                val sliceLeaders = JournalChipDensity.leaders(slice, durationMillis, chartWidth, chipHeight, gap)
                for (localIdx in slice.indices) {
                    val globalIdx = range.first + localIdx
                    if (timestamps[globalIdx] in winStart..winEnd) {
                        assertEquals(
                            "mismatch at day=$probeDay globalIdx=$globalIdx",
                            ids[fullLeaders[globalIdx]],
                            ids[range.first + sliceLeaders[localIdx]],
                        )
                    }
                }
            }
        }
    }

    @Test fun windowSliceRangeNeverSplitsContinuousRunsAndHandlesEmptyWindows() {
        // Wide 14-day zoom over 1,000 daily entries (24h spacing < maxFoldMillis): no independent gap
        // exists, so sliceStart must walk all the way to index 0 rather than cutting mid-chain.
        val durationMillis = 14L * 24L * hour
        val chartWidth = 360f
        val chipHeight = 26f
        val gap = 4f
        val maxChipWidth = 100f
        val maxFoldMillis = kotlin.math.ceil(
            (maxChipWidth + gap).toDouble() * durationMillis / chartWidth
        ).toLong().coerceAtLeast(1L) + 1L

        val entries = List(1000) { idx ->
            JournalChipDensity.Entry(
                timestamp = idx * 24L * hour,
                width = 90f,
                mergeKey = "rapid",
                top = 120f,
                height = chipHeight,
                isMeal = false,
            )
        }
        val timestamps = LongArray(entries.size) { entries[it].timestamp }
        val fullLeaders = JournalChipDensity.leaders(entries, durationMillis, chartWidth, chipHeight, gap)

        // Panning across the tail (> 512 entries in) must keep every entry in the exact same pile.
        for (startIdx in listOf(600, 601, 602, 750, 950)) {
            val winStart = timestamps[startIdx]
            val winEnd = timestamps[(startIdx + 14).coerceAtMost(entries.lastIndex)]
            val range = JournalChipDensity.windowSliceRange(timestamps, winStart, winEnd, maxFoldMillis)
            assertEquals(0, range.first)
            val slice = entries.subList(range.first, range.last + 1)
            val sliceLeaders = JournalChipDensity.leaders(slice, durationMillis, chartWidth, chipHeight, gap)
            for (globalIdx in startIdx..((startIdx + 14).coerceAtMost(entries.lastIndex))) {
                assertEquals(fullLeaders[globalIdx], range.first + sliceLeaders[globalIdx - range.first])
            }
        }

        assertTrue(
            JournalChipDensity.windowSliceRange(timestamps, 2000L * 24L * hour, 2010L * 24L * hour, maxFoldMillis).isEmpty()
        )
        assertTrue(
            JournalChipDensity.windowSliceRange(LongArray(0), 0L, hour, hour).isEmpty()
        )
    }

    @Test fun leaderCacheMatchesFullHistoryAcrossPansAndJumps() {
        val durationMillis = 14L * 24L * hour
        val chartWidth = 360f
        val chipHeight = 26f
        val gap = 4f
        val maxChipWidth = 100f
        val maxFoldMillis = kotlin.math.ceil(
            (maxChipWidth + gap).toDouble() * durationMillis / chartWidth
        ).toLong().coerceAtLeast(1L) + 1L

        // Two long continuous runs (700 daily entries each) separated by a 10-day gap (> maxFoldMillis).
        val entries = ArrayList<JournalChipDensity.Entry>(1400)
        val ids = LongArray(1400)
        for (i in 0 until 700) {
            entries.add(
                JournalChipDensity.Entry(
                    timestamp = i * 24L * hour,
                    width = if (i % 3 == 0) 88f else 76f,
                    mergeKey = if (i % 2 == 0) "carbs" else "rapid",
                    top = if (i % 2 == 0) 100f else 220f,
                    height = if (i % 2 == 0) 38f else 26f,
                    isMeal = i % 2 == 0,
                )
            )
            ids[i] = 10_000L + i
        }
        val secondRunBase = 700L * 24L * hour + 10L * 24L * hour
        for (i in 0 until 700) {
            entries.add(
                JournalChipDensity.Entry(
                    timestamp = secondRunBase + i * 24L * hour,
                    width = if (i % 3 == 0) 88f else 76f,
                    mergeKey = if (i % 2 == 0) "carbs" else "rapid",
                    top = if (i % 2 == 0) 100f else 220f,
                    height = if (i % 2 == 0) 38f else 26f,
                    isMeal = i % 2 == 0,
                )
            )
            ids[700 + i] = 20_000L + i
        }
        val timestamps = LongArray(entries.size) { entries[it].timestamp }
        val fullLeaders = JournalChipDensity.leaders(entries, durationMillis, chartWidth, chipHeight, gap)

        val cache = JournalChipDensity.LeaderCache(durationMillis, chartWidth, chipHeight, gap)
        var evaluatedCount = 0
        fun resolveWindow(firstIdx: Int, lastIdx: Int): Map<Long, Long> {
            val range = JournalChipDensity.windowSliceRange(
                timestamps, timestamps[firstIdx], timestamps[lastIdx], maxFoldMillis
            )
            return cache.resolve(
                sliceRange = range,
                idAt = { ids[it] },
                entryAt = {
                    evaluatedCount++
                    entries[it]
                }
            )
        }
        fun assertWindowMatches(firstIdx: Int, lastIdx: Int, map: Map<Long, Long>) {
            for (i in firstIdx..lastIdx) {
                assertEquals("mismatch at index $i", ids[fullLeaders[i]], map[ids[i]])
            }
        }

        // 1. Initial window in run 1 computes 0..610.
        assertWindowMatches(600, 610, resolveWindow(600, 610))
        assertEquals(611, evaluatedCount)

        // 2. Panning right extends incrementally by only 5 entries (611..615).
        assertWindowMatches(605, 615, resolveWindow(605, 615))
        assertEquals(616, evaluatedCount)

        // 3. Panning left within the same run is an O(1) cache hit (0 new evaluations).
        assertWindowMatches(580, 595, resolveWindow(580, 595))
        assertEquals(616, evaluatedCount)

        // 4. Jumping forward across the 10-day gap into run 2 resets cleanly at index 700.
        val beforeJump = evaluatedCount
        assertWindowMatches(720, 730, resolveWindow(720, 730))
        assertEquals(beforeJump + 31, evaluatedCount)

        // 5. Panning back into run 1 resets to 0 and matches full history again.
        assertWindowMatches(10, 25, resolveWindow(10, 25))
    }
}

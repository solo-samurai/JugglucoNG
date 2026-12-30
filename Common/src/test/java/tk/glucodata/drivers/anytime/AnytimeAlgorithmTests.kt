package tk.glucodata.drivers.anytime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AnytimeAlgorithmTests {

    @Test
    fun fromComputedRecordKeepsRawLinearSeparateFromNativeGlucose() {
        val qr = AnytimeQr.parse("a61061B")
        val result = AnytimeAlgorithm.fromComputedRecord(
            AnytimeComputedRecord(
                glucoseId = 42,
                hypoEarlyWarnMinutes = 0,
                hyperEarlyWarnMinutes = 0,
                ibNa = 0.5f,
                iwNa = 5.0f,
                temperatureC = 32.5f,
                gluMmol = 15.0f,
                referenceBgMmol = 0f,
                errorCode = 0,
                trend = 6,
                warnCode = 0,
            ),
            qr,
        )

        assertEquals(AnytimeAlgorithm.Source.NATIVE, result.source)
        assertEquals(270.0f, result.mgdl, 0.001f)
        assertEquals(95.58f, result.rawMgdl, 0.01f)
        assertNotEquals(result.mgdl, result.rawMgdl, 0.001f)
    }

    @Test
    fun fromComputedRecordRawLaneUsesUnclampedLinearValue() {
        val qr = AnytimeQr.parse("a61061B")
        val family = AnytimeConstants.resolveFamily("SN8760000835")
        val result = AnytimeAlgorithm.fromComputedRecord(
            AnytimeComputedRecord(
                glucoseId = 216,
                hypoEarlyWarnMinutes = 0,
                hyperEarlyWarnMinutes = 0,
                ibNa = 0.22f,
                iwNa = 2.16f,
                temperatureC = 32.8f,
                gluMmol = 3.5f,
                referenceBgMmol = 0f,
                errorCode = 0,
                trend = 0,
                warnCode = 0,
            ),
            qr,
            family,
        )

        assertEquals(63.0f, result.mgdl, 0.001f)
        assertEquals(20.8f, result.rawMgdl, 0.1f)
        assertNotEquals(result.mgdl, result.rawMgdl, 0.001f)
    }

    @Test
    fun fromComputedRecordDoesNotClampNativeLowGlucoseToThreeMmol() {
        val qr = AnytimeQr.parse("a61061B")
        val family = AnytimeConstants.resolveFamily("SN8760000835")
        val result = AnytimeAlgorithm.fromComputedRecord(
            AnytimeComputedRecord(
                glucoseId = 3126,
                hypoEarlyWarnMinutes = 0,
                hyperEarlyWarnMinutes = 0,
                ibNa = 1.71f,
                iwNa = 4.04f,
                temperatureC = 35.4f,
                gluMmol = 2.61f,
                referenceBgMmol = 0f,
                errorCode = 0,
                trend = 0,
                warnCode = 0,
            ),
            qr,
            family,
        )

        assertEquals(AnytimeAlgorithm.Source.NATIVE, result.source)
        assertEquals(2.61f, result.mmol, 0.001f)
        assertEquals(47.0f, result.mgdl, 0.001f)
        assertTrue(result.mmol < 3.0f)
    }

    @Test
    fun ct4VoltageOneRawLinearNormalizesWorkingCurrentWithoutTouchingParsedFields() {
        val qr = AnytimeQr.parse("a61061B")!!
        val family = AnytimeConstants.resolveFamily("SN8760000835")
        val result = AnytimeAlgorithm.computeLinear(
            AnytimeRawRecord(
                indexInPacket = 0,
                glucoseId = 147,
                ibNa = 4.39f,
                iwNa = 13.74f,
                temperatureC = 33.10f,
                recordBytes = byteArrayOf(0x93.toByte(), 0x00, 0x01, 0xB7.toByte(), 0x05, 0x5E, 0x49, 0x0A, 0x04, 0x1B),
            ),
            qr.k,
            qr.r,
            family,
            qr.voltageFlag,
        )

        assertEquals(13.74f, result.iwNa, 0.001f)
        assertEquals(7.29f, result.mmol, 0.01f)
        assertEquals(131.3f, result.rawMgdl, 0.1f)
    }

    @Test
    fun rawLinearLaneIsNotClampedToAutoDisplayFloor() {
        val qr = AnytimeQr.parse("a61061B")!!
        val family = AnytimeConstants.resolveFamily("SN8760000835")
        val result = AnytimeAlgorithm.computeLinear(
            AnytimeRawRecord(
                indexInPacket = 0,
                glucoseId = 216,
                ibNa = 0.22f,
                iwNa = 2.16f,
                temperatureC = 32.8f,
                recordBytes = ByteArray(0),
            ),
            qr.k,
            qr.r,
            family,
            qr.voltageFlag,
        )

        assertEquals(AnytimeConstants.ALGO_MMOL_FLOOR.toFloat(), result.mmol, 0.001f)
        assertEquals(20.8f, result.rawMgdl, 0.1f)
    }

    @Test
    fun referenceBgStaysAttachedAfterTargetGlucoseId() {
        assertFalse(AnytimeAlgorithm.shouldAttachReferenceBg(3724, 3725, 1080))
        assertTrue(AnytimeAlgorithm.shouldAttachReferenceBg(3725, 3725, 1080))
        assertTrue(AnytimeAlgorithm.shouldAttachReferenceBg(3727, 3725, 1080))
        assertFalse(AnytimeAlgorithm.shouldAttachReferenceBg(3727, 3725, 0))
    }

    private fun ct3Record(id: Int, iw: Float) = AnytimeRawRecord(
        indexInPacket = 0, glucoseId = id, ibNa = iw, iwNa = iw, temperatureC = 33f, recordBytes = ByteArray(0),
    )

    @Test
    fun onlyACt3ReadingPinnedAtTheLinearFloorIsMarkedAsFloor() {
        val ct3 = AnytimeConstants.resolveFamily("SN9900000001")
        fun atFloor(iw: Float, family: AnytimeConstants.FamilyEntry?) =
            AnytimeAlgorithm.computeLinear(ct3Record(200, iw), 0f, 0f, family).atFloor

        // 0.30 * Iw + 0.5 reaches the 2.2 mmol/L floor at 5.67 nA.
        assertTrue(atFloor(5.66f, ct3))
        assertFalse(atFloor(5.67f, ct3))
        assertFalse(atFloor(1.95f, AnytimeConstants.resolveFamily("SN8760000835")))
        assertFalse(atFloor(1.95f, null))
    }

    @Test
    fun ct3NativePortMarksItsOwnFloor() {
        val family = AnytimeConstants.resolveFamily("SN9900000001")
        val qr = AnytimeQr.parse("B120900000000128070X9")
        // Starts at a normal level: the port scales its first readings to the signal it starts on.
        fun last(iw: Float, sensor: String) = (0..140).map { id ->
            AnytimeAlgorithm.compute(
                ct3Record(id, if (id <= 100) 12f else iw), qr, family, "SN9900000001", sampleTimeMs = 0L,
                persistentSensorId = sensor, advanceModelFallback = true,
            )
        }.last()

        val low = last(1.95f, "ct3-floor-low")
        assertEquals(AnytimeAlgorithm.Source.NATIVE_PORT, low.source)
        assertEquals(31f, low.mgdl, 0.001f)
        assertTrue(low.atFloor)
        assertFalse(last(12f, "ct3-floor-normal").atFloor)
    }

    private val ct3Family = AnytimeConstants.resolveFamily("SN9900000001")
    private val ct3Qr = AnytimeQr.parse("B120900000000128070X9")!!
    private val ct3Session = (0..900).map { ct3Record(it, 12f + 4f * kotlin.math.sin(it / 50f)) }

    private fun ct3Live(sensor: String, record: AnytimeRawRecord, referenceTimes10: Int = 0, referenceId: Int = 0) =
        AnytimeAlgorithm.compute(
            record, ct3Qr, ct3Family, "SN9900000001", sampleTimeMs = 0L,
            lastReferenceBgMgdlTimes10 = referenceTimes10, lastReferenceBgGlucoseId = referenceId,
            persistentSensorId = sensor, advanceModelFallback = true,
        )

    private fun ct3CatchUp(sensor: String, before: Int) =
        AnytimeAlgorithm.catchUpCt3(sensor, ct3Session.filter { it.glucoseId < before }, ct3Qr, ct3Family, emptyList())

    @Test
    fun aCt3JoinedMidSessionReadsLikeOneFollowedFromTheStart() {
        val followed = ct3Session.map { ct3Live("ct3-followed", it).mgdl }

        val cold = ct3Live("ct3-cold", ct3Session[700]).mgdl
        assertTrue("cold $cold vs ${followed[700]}", cold > followed[700] * 1.3f)

        ct3CatchUp("ct3-joined", 700)
        for (id in 700..900) assertEquals(followed[id], ct3Live("ct3-joined", ct3Session[id]).mgdl, 0f)
    }

    @Test
    fun aCt3GapFilledLaterIsWorkedIn() {
        val followed = ct3Session.map { ct3Live("ct3-no-gap", it).mgdl }
        ct3Session.filter { it.glucoseId !in 300..399 && it.glucoseId < 600 }.forEach { ct3Live("ct3-gap", it) }

        ct3CatchUp("ct3-gap", 600)

        assertEquals(followed[600], ct3Live("ct3-gap", ct3Session[600]).mgdl, 0f)
    }

    @Test
    fun aCt3ValueSaysWhetherMissingRecordsCouldChangeIt() {
        fun after(sensor: String, missing: IntRange, id: Int, iw: Float): AnytimeAlgorithm.Result {
            ct3Session.filter { it.glucoseId < id && it.glucoseId !in missing }.forEach { ct3Live(sensor, it) }
            return ct3Live(sensor, ct3Record(id, iw))
        }
        assertFalse(after("ct3-miss-none", IntRange.EMPTY, 700, 12f).needsMissing)
        assertFalse(after("ct3-miss-one", 699..699, 710, ct3Session[710].iwNa).needsMissing)
        assertTrue("a meal started meanwhile", after("ct3-miss-rise", 670..699, 700, 26f).needsMissing)
        assertTrue("half a day", after("ct3-miss-long", 400..639, 640, ct3Session[640].iwNa).needsMissing)

        // Nothing in the records around the gap tells of a dip in it.
        assertTrue("steady before and after", after("ct3-miss-steady", 692..699, 701, ct3Session[701].iwNa).needsMissing)

        // Joined late. The value settles, but on a level that nothing here can check.
        val joined = ct3Session.filter { it.glucoseId >= 20 }.map { ct3Live("ct3-miss-start", it) }
        assertTrue(joined.all { it.needsMissing })
        // Loading the start clears it.
        ct3CatchUp("ct3-miss-start", 900)
        assertFalse(ct3Live("ct3-miss-start", ct3Session[900]).needsMissing)
    }

    /** A value counts as reliable only if no gap could have put it on the other side of a limit. */
    @Test
    fun whateverWasInACt3GapDoesNotMoveAReliableValueAcrossALimit() {
        val random = java.util.Random(1330)
        var reliable = 0
        for (size in listOf(1, 3, 8, 20)) repeat(60) { run ->
            val level = 7.4f + 1.4f * random.nextFloat() // 70 to 83 mg/dL
            val gap = 200 until 200 + size
            val centre = random.nextFloat() * size
            val depth = 0.1f + 0.6f * random.nextFloat()
            val width = 1f + 4f * random.nextFloat()
            val session = (0..260).map { id ->
                val steps = if (run % 2 == 0) random.nextFloat() * 30f + 4.5f else 0f
                val dip = level * (1f - depth * kotlin.math.exp(-((id - 200 - centre) / width).let { it * it }))
                ct3Record(id, if (id !in gap) level else if (steps > 0f) steps else dip.coerceAtLeast(4.3f))
            }
            val complete = session.map { ct3Live("ct3-gap-full-$size-$run", it).mgdl }
            session.filter { it.glucoseId !in gap }.forEach { record ->
                val result = ct3Live("ct3-gap-part-$size-$run", record)
                val possible = result.possibleMgdl!!
                val margin = possible.last - possible.first
                if (record.glucoseId < 200 || result.needsMissing) return@forEach
                if (70 in possible.first - margin..possible.last + margin) return@forEach
                reliable++
                val full = complete[record.glucoseId]
                assertEquals("$size missing, run $run, record ${record.glucoseId}: $full, $possible", full < 70f, result.mgdl < 70f)
            }
        }
        assertTrue("$reliable reliable values", reliable > 3_000)
    }

    @Test
    fun ct3HistoryDoesNotDependOnTheOrderItWasPulledIn() {
        val followed = ct3Session.map { ct3Live("ct3-order", it).mgdl }
        fun pull(known: List<AnytimeRawRecord>, from: Int) =
            AnytimeAlgorithm.computeCt3History("ct3-pulled", known, from, ct3Qr, ct3Family, emptyList())
        val tail = ct3Session.filter { it.glucoseId in 877..900 }
        assertEquals((877..900).toSet(), pull(tail, 877).keys)

        for (from in 0..876 step 15) {
            val batch = from..minOf(from + 14, 876)
            val results = pull(ct3Session.filter { it.glucoseId <= batch.last }, from)
            assertEquals(batch.toSet(), results.keys)
            batch.forEach { assertEquals(followed[it], results.getValue(it).mgdl, 0f) }
        }

        val redone = pull(ct3Session, 877)
        (877..900).forEach { assertEquals(followed[it], redone.getValue(it).mgdl, 0f) }
    }

    @Test
    fun aFingerstickSetsTheCt3LevelOnceInsteadOfPinningIt() {
        fun run(sensor: String, iw: (Int) -> Float) = (0..760).map { id ->
            val target = if (id >= 600) 600 else 0
            ct3Live(sensor, ct3Record(id, iw(id)), if (id >= 600) 1400 else 0, target).mgdl
        }
        val steady = run("ct3-stick-steady") { 12f }
        assertEquals(140f, steady[600], 1f)
        assertEquals(140f, steady[760], 3f)

        val doubled = run("ct3-stick-doubled") { if (it < 620) 12f else minOf(24f, 12f + (it - 620) * 0.2f) }
        assertEquals(280f, doubled[760], 20f)
    }

    @Test
    fun aFingerstickSoonAfterASignalErrorWaitsForTheTrendAndIsOnlyCalledUsedOnceItIs() {
        fun run(sensor: String, target: Int) = (0..620).map { id ->
            // Three records above 70 nA are a signal error (0x10) on the third; the trend is back at 610.
            val iw = if (id in 598..600) 80f else 12f
            ct3Live(sensor, ct3Record(id, iw), if (id >= target) 1400 else 0, if (id >= target) target else 0)
        }
        val waited = run("ct3-stick-waited", 608)
        assertEquals(0x10, waited[600].errorCode)
        assertEquals(140f, waited[611].mgdl, 1f)
        assertEquals(611, AnytimeAlgorithm.ct3ReferenceUsedAt("ct3-stick-waited", 608))

        // Out of reach before the trend is back: not applied late, and not reported as applied.
        run("ct3-stick-lost", 602)
        assertEquals(0, AnytimeAlgorithm.ct3ReferenceUsedAt("ct3-stick-lost", 602))
    }

    @Test
    fun everyAppliedFingerstickIsReplayedNotOnlyTheLatest() {
        val first = AnytimeReferenceCalibrationRecord(600, 1400)
        val missed = AnytimeReferenceCalibrationRecord(690, 1300)
        val known = (0..700).filter { it !in 690..694 }.map { ct3Record(it, 12f) }
        fun live(sensor: String, record: AnytimeRawRecord, references: List<AnytimeReferenceCalibrationRecord>) =
            AnytimeAlgorithm.compute(
                record, ct3Qr, ct3Family, "SN9900000001", sampleTimeMs = 0L,
                persistentSensorId = sensor, advanceModelFallback = true, references = references,
            ).mgdl

        val uninterrupted = known.map { live("ct3-refs", it, if (it.glucoseId < 690) listOf(first) else listOf(first, missed)) }
        assertEquals(140f, uninterrupted.last(), 0f)
        assertEquals(600, AnytimeAlgorithm.ct3ReferenceUsedAt("ct3-refs", 600))
        assertEquals("its records never came", 0, AnytimeAlgorithm.ct3ReferenceUsedAt("ct3-refs", 690))

        val saved = listOf(first.copy(appliedGlucoseId = 600), missed)
        AnytimeAlgorithm.catchUpCt3("ct3-refs-restored", known.dropLast(1), ct3Qr, ct3Family, saved)
        assertEquals(140f, live("ct3-refs-restored", known.last(), saved), 0f)
        val history = AnytimeAlgorithm.computeCt3History("ct3-refs-history", known, 677, ct3Qr, ct3Family, saved)
        assertEquals(140f, history.getValue(700).mgdl, 0f)
    }

    @Test
    fun aReplayUsesAFingerstickOnTheRecordThatFirstUsedIt() {
        // Record 600 was missing at first, so 601 used it. By now 600 has been pulled as well.
        val applied = listOf(AnytimeReferenceCalibrationRecord(600, 1400, appliedGlucoseId = 601))
        AnytimeAlgorithm.catchUpCt3("ct3-refs-late", (0..610).map { ct3Record(it, 12f) }, ct3Qr, ct3Family, applied)
        assertEquals(601, AnytimeAlgorithm.ct3ReferenceUsedAt("ct3-refs-late", 600))
    }

    @Test
    fun aFingerstickIsNotUsedWhileTheSignalIsAtTheFloor() {
        val floored = (0..721).map { ct3Live("ct3-floored", ct3Record(it, 3f), 1200, 701) }
        assertTrue(floored[700].atFloor)
        floored.drop(701).forEach { assertEquals(31f, it.mgdl, 0f) }
        assertEquals(0, AnytimeAlgorithm.ct3ReferenceUsedAt("ct3-floored", 701))

        // The value alone does not tell: a slightly stronger signal really measures 31.
        val measured = (0..700).map { ct3Live("ct3-low", ct3Record(it, 3.4f)) }.last()
        assertEquals(31f, measured.mgdl, 0f)
        assertFalse(measured.atFloor)
    }

    @Test
    fun fingersticksThatWereNeverUsedMakeRoomBeforeAppliedOnes() {
        val applied = AnytimeReferenceCalibrationRecord(500, 1400, acceptedAtMs = 1L, appliedGlucoseId = 500)
        val unused = (1..13).map { AnytimeReferenceCalibrationRecord(600 + it, 1200, acceptedAtMs = 100L + it) }
        val kept = (unused + applied).newestReferences()
        assertEquals(12, kept.size)
        assertEquals("the latest may still be used", 613, kept.first().targetGlucoseId)
        assertEquals(applied, kept.last())
    }

    @Test
    fun aFingerstickIsNotAppliedToAMuchLaterRecord() {
        assertTrue(AnytimeAlgorithm.shouldAttachReferenceBg(3729, 3725, 1080))
        assertFalse(AnytimeAlgorithm.shouldAttachReferenceBg(3730, 3725, 1080))
    }
}

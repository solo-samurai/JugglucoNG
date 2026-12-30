package tk.glucodata.drivers.anytime

import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Replays a fixed synthetic CT3 fixture through the ported `yqidui_PX3` chain and
 * checks it against values produced by the vendor binary in the Unicorn oracle
 * (Common/.../emu_ct3.py in the RE work dir; see
 * docs/anytime-native-algorithm-plan.md). The fixture does not trigger PULSE,
 * which the port deliberately omits.
 */
class AnytimeNativeCt3Tests {

    private fun runFixture(): FloatArray {
        val state = AnytimeNativeState()
        var prevId = 0
        val out = FloatArray(N)
        for (k in 0 until N) {
            val gid = 20 + k
            val input = AnytimeNativeInput().apply {
                glucoseId = gid
                iw = 30.0f + 0.05f * k + 2.0f * sin(k / 20.0f).toFloat()
                ib = 1.0f
                temperatureC = 33.0f + 0.5f * sin(k / 50.0f).toFloat()
                flags = if (k == 1) 0x80 else 0
                newBgValue = if (k == 1) 120.0f else 0f
                k0 = 1.0f
                r = 1.0f
                width = 1.0f
                height = 170f
                weight = 70f
                age = 30
                userType = 0
            }
            out[k] = AnytimeNativeAlgorithm.process(input, state, prevId).glucose
            prevId = gid
        }
        return out
    }

    @Test
    fun replayMatchesVendorOracle() {
        val out = runFixture()
        val golden = mapOf(
            0 to 24.397055f,
            1 to 24.551136f,
            2 to 24.679115f,
            3 to 24.801176f,
            5 to 25.046093f,
            10 to 25.766684f,
            20 to 27.005564f,
            50 to 27.766657f,
            80 to 26.190838f,
            120 to 27.799999f,
            160 to 27.799999f,
            199 to 27.799999f,
        )
        for ((k, expected) in golden) {
            assertTrue(
                "sample $k: expected $expected, got ${out[k]}",
                abs(out[k] - expected) <= MAX_ERROR,
            )
        }
    }

    @Test
    fun firstSamplesAreNotFloored() {
        val out = runFixture()
        assertTrue("glucose stays at the 1.7 floor", out[0] > 20f)
    }

    /** 240 samples fill the statistics ring; a sensor runs for thousands. */
    @Test
    fun keepsComputingAfterTheStatisticsRingIsFull() {
        val state = AnytimeNativeState()
        val out = (0 until 7000).map { id ->
            AnytimeNativeAlgorithm.process(
                AnytimeNativeInput().apply {
                    glucoseId = id
                    iw = 10f + 3f * sin(id / 40.0f)
                    ib = iw
                    temperatureC = 33f
                    k0 = 1.28f
                    r = 0.7f
                },
                state,
                id - 1,
            )
        }
        assertTrue(out.all { it.errorCode == 0 && it.glucose in 1.7f..27.8f })
    }

    /** The signal and the fingerstick, if any, of record [id]; null where records are missing. */
    private fun sessionRecord(id: Int): AnytimeNativeInput? {
        if (id in 1800..1829) return null
        val wave = 12f + 3f * sin(id / 40.0f) + 1.5f * sin(id / 13.0f)
        val signal = when (id) {
            in 400..405 -> 0.2f // pressed on
            in 700..760 -> 0.6f // lifted off
            in 1100..1120 -> if (id % 2 == 0) wave + 18f else wave // disturbed
            in 1500..1503 -> 85f // wet
            in 2600..2900 -> wave * 1.6f // much more sensitive
            else -> wave
        }
        return AnytimeNativeInput().apply {
            glucoseId = id
            iw = signal
            ib = signal
            temperatureC = 33f + sin(id / 80.0f)
            k0 = 1.28f
            r = 0.7f
            if (id == 600 || id == 2200) {
                flags = 0x80
                newBgValue = if (id == 600) 140f else 100f
            }
        }
    }

    /**
     * Six days of records with everything a sensor meets: signal errors, a disturbed and a wet
     * sensor, a gap, fingersticks and a changed sensitivity. The vendor library, run in an
     * emulator, gives these values as `id:mg/dL:error:trend`.
     */
    @Test
    fun aWholeSessionMatchesTheVendorLibrary() {
        val state = AnytimeNativeState()
        var previous = -1
        val results = HashMap<Int, String>()
        for (id in 0 until 3000) {
            val input = sessionRecord(id) ?: continue
            val out = AnytimeNativeAlgorithm.process(input, state, previous)
            results[id] = "$id:${out.mgdl}:${out.errorCode}:${out.trend}"
            previous = id
        }
        val expected = VENDOR_SESSION.trim().split(Regex("\\s+"))
        assertEquals(expected, expected.map { results[it.substringBefore(':').toInt()] })
    }

    @Test
    fun stateEncodeDecodeRoundTrips() {
        val state = AnytimeNativeState()
        var prevId = 0
        for (k in 0 until 10) {
            val gid = 20 + k
            val input = AnytimeNativeInput().apply {
                glucoseId = gid
                iw = 30.0f + 0.05f * k
                ib = 1.0f
                temperatureC = 33f
                k0 = 1.0f
                r = 1.0f
            }
            AnytimeNativeAlgorithm.process(input, state, prevId)
            prevId = gid
        }
        val restored = AnytimeNativeState.decode(state.encode())
        assertTrue("decode returned null", restored != null)
        for (off in 0 until AnytimeNativeState.STATE_BYTES step 4) {
            assertEquals("state $off", state.i(off), restored!!.i(off))
        }
        for (off in 0 until AnytimeNativeState.GLOBALS_BYTES step 4) {
            assertEquals("globals $off", state.gi(off), restored!!.gi(off))
        }
        for (off in 0 until AnytimeNativeState.SMOOTH_BYTES step 4) {
            assertEquals("smooth $off", state.si(off), restored!!.si(off))
        }
    }

    companion object {
        private const val N = 200
        private const val MAX_ERROR = 1e-3f

        /** libalgorithm-jni.so, SHA-256 1303a4488524d66e37c64d93c315d40de6c5695972b606252e220d664acd18ce. */
        private const val VENDOR_SESSION = """
            0:120:0:10 50:149:0:0 100:168:0:0 150:87:0:0 200:98:0:0 250:131:0:0 300:141:0:0
            350:161:0:0 400:83:0:0 402:0:15:10 405:0:15:10 406:70:0:10 410:98:0:10 450:86:0:0
            500:125:0:0 550:127:0:0 599:147:0:0 600:140:0:10 601:140:0:10 610:126:0:0 650:89:0:0
            700:65:0:0 701:54:0:0 720:0:103:10 750:0:13:10 760:0:13:10 761:31:0:10 765:58:0:10
            800:122:0:0 850:139:0:0 900:96:0:0 950:69:0:0 961:67:0:0 980:91:0:0 1000:121:0:0
            1050:124:0:0 1100:143:0:0 1105:157:0:0 1110:0:11:10 1121:0:11:10 1125:148:0:10 1150:102:0:0
            1200:65:0:0 1250:122:0:0 1300:130:0:0 1350:127:0:0 1400:106:0:0 1450:64:0:0 1500:126:0:0
            1501:139:0:0 1503:0:16:10 1504:139:0:10 1510:118:0:10 1550:134:0:0 1600:121:0:0 1650:109:0:0
            1700:64:0:0 1750:112:0:0 1830:142:0:0 1840:137:0:0 1850:121:0:0 1900:114:0:0 1950:69:0:0
            2000:107:0:0 2050:147:0:0 2100:117:0:0 2150:111:0:0 2200:100:0:10 2201:101:0:10 2250:132:0:0
            2300:201:0:0 2350:162:0:0 2400:152:0:0 2421:103:0:0 2430:92:0:0 2440:94:0:0 2441:95:0:0
            2450:107:0:0 2500:123:0:0 2550:203:0:0 2600:174:0:0 2610:288:0:2 2620:293:0:0 2640:278:0:0
            2650:242:0:-1 2700:188:0:0 2750:187:0:0 2800:308:0:0 2850:247:0:0 2900:195:0:-1 2901:185:0:-1
            2910:92:0:-2 2950:103:0:0 2999:96:0:0
        """
    }
}

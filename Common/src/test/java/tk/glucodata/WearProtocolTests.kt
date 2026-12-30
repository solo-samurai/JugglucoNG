package tk.glucodata

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The protocol-version line (direction.md §6 Q2). A payload that carries none is version 1 — the
 * build before the line existed — and only a well-formed leading `v:<n>` is read.
 */
class WearProtocolTests {

    @Before
    fun reset() {
        WearProtocol.resetForTest()
    }

    @Test
    fun theCurrentVersionLineIsWellFormed() {
        assertEquals("v:${WearProtocol.VERSION}", WearProtocol.versionLine())
        assertEquals(WearProtocol.VERSION, WearProtocol.declaredVersion("${WearProtocol.versionLine()}\ni:a=1\n"))
    }

    @Test
    fun cloneProfileExtensionIsOnlySentToCapableNode() {
        val legacy = byteArrayOf(4)
        val extended = byteArrayOf(5)
        assertTrue(MessageSender.calibrationDataFor("unknown", legacy, extended).contentEquals(legacy))
        WearProtocol.onPeerVersionReport("v:1".toByteArray(), "old")
        WearProtocol.onPeerVersionReport("v:${WearProtocol.VERSION}\nclone-calibration-profile-1".toByteArray(), "draft")
        WearProtocol.onPeerVersionReport(WearProtocol.handshake(), "new")
        assertFalse(WearProtocol.supportsCloneCalibrationProfile("draft"))
        assertTrue(MessageSender.calibrationDataFor("draft", legacy, extended).contentEquals(legacy))
        assertTrue(MessageSender.calibrationDataFor("old", legacy, extended).contentEquals(legacy))
        assertTrue(MessageSender.calibrationDataFor("new", legacy, extended).contentEquals(extended))
        assertTrue(MessageSender.calibrationDataFor("new", legacy, null).contentEquals(legacy))
        WearProtocol.forgetBareV1(setOf("new"))
        assertTrue(MessageSender.calibrationDataFor("new", legacy, extended).contentEquals(legacy))
        WearProtocol.onPeerVersionReport(WearProtocol.handshake(), "new")
        assertTrue(MessageSender.calibrationDataFor("new", legacy, extended).contentEquals(extended))
        WearProtocol.onPeerVersionReport("v:1".toByteArray(), "new")
        assertTrue(MessageSender.calibrationDataFor("new", legacy, extended).contentEquals(legacy))
    }

    @Test
    fun aPayloadWithoutTheLineIsLegacy() {
        assertNull(WearProtocol.declaredVersion("i:dashboard_prediction_horizon_minutes=120\n"))
        assertNull(WearProtocol.declaredVersion(""))
    }

    @Test
    fun aNewerVersionIsReadAndAMalformedOneIsTreatedAsLegacy() {
        assertEquals(2, WearProtocol.declaredVersion("v:2\ni:a=1\n"))
        assertNull(WearProtocol.declaredVersion("v:not-a-number\ni:a=1\n"))
    }

    @Test
    fun theAcceptPolicyIsCurrentOrOlder() {
        assertTrue("a legacy payload is accepted", WearProtocol.accepts(null))
        assertTrue("the current version is accepted", WearProtocol.accepts(WearProtocol.VERSION))
        assertTrue("an older version is accepted", WearProtocol.accepts(WearProtocol.VERSION - 1))
        assertFalse("a newer version is not", WearProtocol.accepts(WearProtocol.VERSION + 1))
    }

    @Test
    fun aReceivedHandshakeStoresThePeerVersion() {
        assertNull("unknown before any report", WearProtocol.peerVersion())
        assertTrue("unknown counts as matching", WearProtocol.peerMatches())

        assertEquals(
            WearProtocol.VERSION,
            WearProtocol.onPeerVersionReport(WearProtocol.versionLine().toByteArray()),
        )
        assertEquals(WearProtocol.VERSION, WearProtocol.peerVersion())
        assertTrue(WearProtocol.peerMatches())
    }

    @Test
    fun aMismatchedPeerVersionIsStoredAndNotAMatch() {
        val future = WearProtocol.VERSION + 1
        assertEquals(future, WearProtocol.onPeerVersionReport("v:$future\n".toByteArray()))
        assertFalse("a mismatch must be visible, not treated as equal", WearProtocol.peerMatches())
    }

    @Test
    fun aMalformedHandshakeIsIgnored() {
        assertNull(WearProtocol.onPeerVersionReport("not-a-version".toByteArray()))
        assertNull(WearProtocol.peerVersion())
        assertNull(WearProtocol.onPeerVersionReport(null))
    }

    @Test
    fun phoneRestartCanRequestCachedWatchCapabilitiesWithoutAReplyLoop() {
        // The watch already heard this phone before the phone process died.
        WearProtocol.onPeerVersionReport(WearProtocol.handshake(), "phone")
        assertTrue(WearProtocol.supportsAutoReturn("phone"))
        val request = WearProtocol.handshake(requestReply = true)
        assertTrue(WearProtocol.supportsHistoryRepair(request))
        assertTrue(WearProtocol.shouldReplyToHandshake(request, isWearable = true))
        val response = WearProtocol.handshake()
        assertFalse(WearProtocol.shouldReplyToHandshake(response, isWearable = true))
        // Phone's process-local capability table is empty after restart.
        WearProtocol.resetForTest()
        assertNull(WearProtocol.autoReturnCapability("watch"))
        assertFalse(WearProtocol.supportsAutoReturn("watch"))
        WearProtocol.onPeerVersionReport(response, "watch")
        assertEquals(true, WearProtocol.autoReturnCapability("watch"))
        assertEquals(true, WearProtocol.directSetupCapability("watch"))
        assertTrue(WearProtocol.supportsAutoReturn("watch"))
        // The phone's existing optional repair ACK is an ordinary report.
        assertFalse(WearProtocol.shouldReplyToHandshake(WearProtocol.handshake(), isWearable = true))
        WearProtocol.onPeerVersionReport("v:1".toByteArray(), "old-watch")
        assertEquals(false, WearProtocol.autoReturnCapability("old-watch"))
        assertEquals(false, WearProtocol.directSetupCapability("old-watch"))
        assertFalse(WearProtocol.supportsAutoReturn("old-watch"))
        assertFalse(WearProtocol.shouldReplyToHandshake("request:capabilities".toByteArray(), isWearable = true))
    }

    @Test
    fun onlyTheExactReleasedLegacyHandshakeGrantsUnmarkedTailCompatibility() {
        val id = "watch"
        assertFalse(WearProtocol.sentBareV1(id))
        WearProtocol.onPeerVersionReport("v:1".toByteArray(), id)
        assertTrue(WearProtocol.sentBareV1(id))
        assertFalse(WearProtocol.sentBareV1("other"))
        for (report in listOf("v:1\nhistory-repair:1", "v:1\napp:bad value", "v:2")) {
            WearProtocol.onPeerVersionReport(report.toByteArray(), id)
            assertFalse(WearProtocol.sentBareV1(id))
        }
    }

    @Test
    fun publishedReleaseHandshakesStayLegacyAndNeverAdvertiseRetiredControl() {
        val v133 = "v:1".toByteArray()
        val v134 = "v:1\n${tk.glucodata.wear.WearHistoryRepair.CAPABILITY}\napp:1.3.4-Alpha".toByteArray()
        for (wire in listOf(v133, v134)) {
            WearProtocol.onPeerVersionReport(wire, "released-watch")
            assertEquals(false, WearProtocol.directSetCapability("released-watch"))
            assertEquals(false, WearProtocol.directSetupCapability("released-watch"))
        }
        val current = WearProtocol.handshake().toString(Charsets.UTF_8).lines()
        assertFalse(current.contains("direct-route-2"))
        assertTrue(current.contains(WearDirectSet.CAPABILITY))
        assertTrue(current.contains(WearDirectSetup.CAPABILITY))
        assertTrue(current.contains(WearRouteProtocol.AUTO_RETURN_CAPABILITY))
    }

    @Test
    fun releaseMetadataPreservesRepairAndIsScopedToTheReportingWatch() {
        val wire = WearProtocol.handshake()
        assertTrue(WearProtocol.supportsHistoryRepair(wire))
        WearProtocol.onPeerVersionReport(wire, "A")
        WearProtocol.onPeerVersionReport("v:2\napp:other".toByteArray(), "B")
        assertEquals(WearProtocol.Peer(WearProtocol.VERSION, BuildConfig.BASE_VERSION_NAME),
            WearProtocol.peerReports.value["A"])
        assertEquals(WearProtocol.Peer(2, "other"), WearProtocol.peerReports.value["B"])
        assertEquals(true, WearProtocol.directSetCapability("A"))
        assertEquals(false, WearProtocol.directSetCapability("B"))
        assertTrue(WearProtocol.supportsAutoReturn("A"))
        assertFalse(WearProtocol.supportsAutoReturn("B"))
        assertTrue(WearProtocol.supportsAutoReadingLease("A"))
        assertFalse(WearProtocol.supportsAutoReadingLease("B"))
        assertFalse(WearProtocol.supportsAutoReadingLease("unknown"))
        WearProtocol.onPeerVersionReport("v:2\nauto-reading-lease-1".toByteArray(), "future")
        assertFalse(WearProtocol.supportsAutoReadingLease("future"))
        assertNull(WearProtocol.peerReports.value["C"])

        // A legacy handshake after a downgrade must clear the old release.
        WearProtocol.onPeerVersionReport("v:1".toByteArray(), "A")
        assertNull(WearProtocol.peerReports.value.getValue("A").release)
        assertEquals(false, WearProtocol.directSetCapability("A"))
        assertFalse(WearProtocol.supportsAutoReturn("A"))
        assertFalse(WearProtocol.supportsAutoReadingLease("A"))
        WearProtocol.onPeerVersionReport("v:1\napp:bad value".toByteArray(), "B")
        assertNull(WearProtocol.peerReports.value.getValue("B").release)
    }
}

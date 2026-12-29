package tk.glucodata

import org.junit.Assert.*
import org.junit.Test

class WearRouteProtocolTests {
    private val sensor = "SIBI:SYNTHETIC"
    private val next = "SIBI:SECOND"

    @Test fun releasedBooleanWireIsExactAndRetiredTrailersAreRejected() {
        assertArrayEquals(byteArrayOf(1), WearRouteProtocol.legacyCommand(true))
        assertArrayEquals(byteArrayOf(0), WearRouteProtocol.legacyCommand(false))
        assertEquals(true, WearRouteProtocol.decodeLegacyCommand(byteArrayOf(1)))
        assertEquals(false, WearRouteProtocol.decodeLegacyCommand(byteArrayOf(0)))
        for (invalid in listOf(null, byteArrayOf(), byteArrayOf(2), byteArrayOf(1, 0), retiredRoute(true), retiredRoute(false)))
            assertNull(WearRouteProtocol.decodeLegacyCommand(invalid))
    }

    /** Exact previously tested, never-released GRC2 command fixture. */
    private fun retiredRoute(direct: Boolean): ByteArray = java.nio.ByteBuffer.allocate(13 + sensor.length)
        .put(if (direct) 1 else 0).putInt(0x47524332).putLong(200).put(sensor.toByteArray()).array()

    @Test fun automaticHandbackIsScopedAndRetriesDoNotReopenItsWindow() {
        val request = WearRouteProtocol.AutoReturn(200, next)
        val ack = request.copy(ack = true)
        assertEquals(request, WearRouteProtocol.decodeAutoReturn(WearRouteProtocol.encodeAutoReturn(request)))
        assertEquals(ack, WearRouteProtocol.decodeAutoReturn(WearRouteProtocol.encodeAutoReturn(ack)))
        assertNull(WearRouteProtocol.decodeAutoReturn(byteArrayOf(1, 0)))
        assertNull(WearRouteProtocol.decodeAutoReturn(WearRouteProtocol.encodeAutoReturn(request).also { it[0] = 2 }))
        assertTrue(WearRouteProtocol.matchesAutoReturnAck(request, ack))
        assertFalse(WearRouteProtocol.matchesAutoReturnAck(request, ack.copy(serial = sensor)))
        assertFalse(WearRouteProtocol.matchesAutoReturnAck(request, ack.copy(generation = 201)))
        assertEquals(WearRouteProtocol.AutoReturnDisposition.APPLY, WearRouteProtocol.classifyAutoReturn(200, 0, false))
        assertEquals(WearRouteProtocol.AutoReturnDisposition.ACK_ONLY, WearRouteProtocol.classifyAutoReturn(200, 200, false))
        assertEquals(WearRouteProtocol.AutoReturnDisposition.IGNORE, WearRouteProtocol.classifyAutoReturn(199, 200, false))
        assertEquals(WearRouteProtocol.AutoReturnDisposition.ACK_ONLY, WearRouteProtocol.classifyAutoReturn(201, 200, true))
    }

    @Test fun generationCannotGoBackWhenPhoneClockDoes() {
        assertEquals(201L, WearRouteProtocol.nextGeneration(200, 50))
    }
}

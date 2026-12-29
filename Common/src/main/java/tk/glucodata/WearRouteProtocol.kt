package tk.glucodata

import java.nio.ByteBuffer

/** Released one-byte Direct control and the independent automatic lane return. */
internal object WearRouteProtocol {
    private const val MAX_SERIAL_BYTES = 242

    /** The phone clock is only a counter seed; peers compare revisions, never wall clocks. */
    fun nextGeneration(previous: Long, now: Long): Long = maxOf(previous + 1L, now, 1L)

    /** Released phones/watches use a single boolean, never a partial extension. */
    fun legacyCommand(direct: Boolean): ByteArray = byteArrayOf(if (direct) 1 else 0)
    fun decodeLegacyCommand(bytes: ByteArray?): Boolean? = bytes?.singleOrNull()?.let(::decodeBool)

    /** Per-sensor automatic handback; unlike /bluetooth it never changes the
     * Direct assignment or either device's global radio. */
    const val AUTO_RETURN_CAPABILITY = "lane-return-1"
    data class AutoReturn(val generation: Long, val serial: String, val ack: Boolean = false)
    fun encodeAutoReturn(frame: AutoReturn): ByteArray {
        val serial = frame.serial.toByteArray(Charsets.UTF_8)
        require(frame.generation > 0 && serial.size in 1..MAX_SERIAL_BYTES)
        return ByteBuffer.allocate(10 + serial.size).put(1).put(if (frame.ack) 1 else 0)
            .putLong(frame.generation).put(serial).array()
    }
    fun decodeAutoReturn(data: ByteArray?): AutoReturn? {
        if (data == null || data.size !in 11..(10 + MAX_SERIAL_BYTES)) return null
        val buf = ByteBuffer.wrap(data)
        if (buf.get().toInt() != 1) return null
        val ack = decodeBool(buf.get()) ?: return null
        val generation = buf.long
        val serial = readSerial(buf) ?: return null
        if (generation <= 0L) return null
        return AutoReturn(generation, serial, ack)
    }

    enum class AutoReturnDisposition { APPLY, ACK_ONLY, IGNORE }
    fun classifyAutoReturn(generation: Long, highestSeen: Long, directAssigned: Boolean): AutoReturnDisposition = when {
        generation < highestSeen -> AutoReturnDisposition.IGNORE
        generation == highestSeen || directAssigned -> AutoReturnDisposition.ACK_ONLY
        else -> AutoReturnDisposition.APPLY
    }
    fun matchesAutoReturnAck(request: AutoReturn, reply: AutoReturn): Boolean =
        !request.ack && reply.ack && request.generation == reply.generation && request.serial == reply.serial

    private fun decodeBool(value: Byte): Boolean? = when (value.toInt()) { 0 -> false; 1 -> true; else -> null }
    private fun readSerial(buf: ByteBuffer): String? = ByteArray(buf.remaining()).also { buf.get(it) }
        .toString(Charsets.UTF_8).takeIf { it.isNotBlank() }

}

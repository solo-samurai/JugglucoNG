package tk.glucodata.drivers.sibionics

/**
 * What a Sibionics 2 code belongs to. The probe's box carries the sensitivity of that one
 * probe, either as a 14-character probe code or inside the printed P... serial. The
 * reusable transmitter carries only its Bluetooth name, so it says nothing about the probe.
 */
sealed interface SibionicsProbeScan {
    data class Probe(val code: String) : SibionicsProbeScan
    data class Transmitter(val bleName: String) : SibionicsProbeScan

    /** A Sibionics code without a sensitivity this app can read. */
    data object NoSensitivity : SibionicsProbeScan
    data object NotSibionics : SibionicsProbeScan
}

object SibionicsProbeLabel {
    private val PRINTED_SERIAL = Regex("P\\d{7}[A-Z0-9]{8}")
    private const val MAX_TRANSMITTER_NAME_LENGTH = 12

    /** The sensitivity in a probe code or printed serial, or null when it holds none. */
    fun sensitivity(code: String?): Float? {
        if (code == null) return null
        SibionicsProbeSensitivity.tryDecode(code)?.let { return it }
        if (!PRINTED_SERIAL.matches(code)) return null
        return SibionicsSensitivity.tryDecode(code.substring(8, 12))
    }

    fun readScan(payload: String?): SibionicsProbeScan {
        val serial = SibionicsRegistry.qrSerial(payload) ?: return SibionicsProbeScan.NotSibionics
        return when {
            isTransmitterName(serial) -> SibionicsProbeScan.Transmitter(serial)
            sensitivity(serial) != null -> SibionicsProbeScan.Probe(serial)
            else -> SibionicsProbeScan.NoSensitivity
        }
    }

    /** The code typed from the box, or null when no sensitivity can be read from it. */
    fun readTyped(text: String?): String? =
        SibionicsConstants.normalizeBleName(text).takeIf { sensitivity(it) != null }

    /** A printed probe serial also opens with P and digits; only its length tells them apart. */
    internal fun isTransmitterName(name: String?): Boolean =
        SibionicsConstants.isSibionics2TransmitterName(name) &&
            SibionicsConstants.normalizeBleName(name).length <= MAX_TRANSMITTER_NAME_LENGTH
}

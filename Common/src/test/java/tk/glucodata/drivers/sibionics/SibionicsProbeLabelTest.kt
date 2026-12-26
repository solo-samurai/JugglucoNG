package tk.glucodata.drivers.sibionics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SibionicsProbeLabelTest {
    private fun qr(serial: String) = "\u001D0106972831641476112602081727080710LT46260201C\u001D21$serial"

    @Test
    fun `the printed serial gives the same number as the code beside it`() {
        // Pairs read off two real boxes.
        assertEquals(1.73f, SibionicsProbeLabel.sensitivity("P2260201675KKW78")!!, 0.00001f)
        assertEquals(1.73f, SibionicsProbeLabel.sensitivity("EU2VCZUQPSHD5Q")!!, 0.00001f)
        assertEquals(1.75f, SibionicsProbeLabel.sensitivity("P2250651231GCU24")!!, 0.00001f)
        assertEquals(1.75f, SibionicsProbeLabel.sensitivity("145TUMXYK4S46V")!!, 0.00001f)
        assertEquals(1.35f, SibionicsProbeLabel.sensitivity("P2250671014ATR89")!!, 0.00001f)
    }

    @Test
    fun `a scan says whether it is the probe or the transmitter`() {
        assertEquals(SibionicsProbeScan.Probe("P2260201675KKW78"), SibionicsProbeLabel.readScan(qr("P2260201675KKW78")))
        assertEquals(SibionicsProbeScan.Probe("EU2VCZUQPSHD5Q"), SibionicsProbeLabel.readScan(qr("EU2VCZUQPSHD5Q")))
        assertEquals(SibionicsProbeScan.Transmitter("P225043JMV"), SibionicsProbeLabel.readScan(qr("P225043JMV")))
        assertEquals(SibionicsProbeScan.NoSensitivity, SibionicsProbeLabel.readScan(qr("EU2VCZUQPSHD5R")))
        assertEquals(SibionicsProbeScan.NotSibionics, SibionicsProbeLabel.readScan("https://example.invalid"))
        assertEquals(SibionicsProbeScan.NotSibionics, SibionicsProbeLabel.readScan(null))
    }

    @Test
    fun `typed text gives a number or nothing, never the standard one`() {
        assertEquals("P2260201675KKW78", SibionicsProbeLabel.readTyped(" p2260201675kkw78 "))
        listOf("", "P225043JMV", "P2260201675KKW7", "P2260201678KKW78", "LT46260201C").forEach {
            assertNull(it, SibionicsProbeLabel.readTyped(it))
        }
    }
}

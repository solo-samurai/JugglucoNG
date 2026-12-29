package tk.glucodata

import org.junit.Assert.assertEquals
import org.junit.Test

class WearPrefsDeliveryTests {
    @Test
    fun aPeerReceivingAutoDoesNotMaskFailureForTheSelectedWatchAndTheNextRequestRetries() {
        var enabled = true
        var reachedSelected = false
        val received = mutableListOf<Pair<String?, Boolean>>()
        val delivery = WearPrefsDelivery(
            encode = { byteArrayOf(if (enabled) 1 else 0) },
            send = { node, data -> received += node to (data.single() == 1.toByte()) },
        )
        val selected = "selected"
        val sendSelected = { node: String, data: ByteArray ->
            if (reachedSelected) received += node to (data.single() == 1.toByte())
            reachedSelected
        }

        assertEquals(false, delivery.pushAfterChange(selected, listOf("other", selected), sendSelected))
        assertEquals(listOf("other" to true), received)
        // The selected watch asks again. The failed send was not recorded as applied.
        delivery.pushTo(selected)
        assertEquals(listOf("other" to true, selected to true), received)
        enabled = false
        reachedSelected = true
        // Directed OFF is delivered even if the discovery cache just cleared.
        assertEquals(true, delivery.pushAfterChange(selected, emptyList(), sendSelected))
        assertEquals(selected to false, received.last())
    }

    @Test
    fun aLostBroadcastAndLostFirstReplyDoNotSuppressTheNextRequest() {
        val delivered = mutableListOf<String>()
        var reachable = false
        val delivery = WearPrefsDelivery(
            encode = { "hide:B".toByteArray() },
            send = { node, payload ->
                if (reachable) delivered += "$node:${payload.decodeToString()}"
            },
        )

        delivery.push() // No watch in reach.
        delivery.pushTo("watch") // Request arrived, but the reply was lost.
        reachable = true
        delivery.pushTo("watch")

        assertEquals(listOf("watch:hide:B"), delivered)
    }

    @Test
    fun replyingToOneWatchDoesNotSuppressAnIdenticalReplyToAnother() {
        val targets = mutableListOf<String?>()
        val delivery = WearPrefsDelivery({ byteArrayOf(1) }) { node, _ -> targets += node }

        delivery.pushTo("watch-a")
        delivery.pushTo("watch-b")
        delivery.pushTo("watch-a")

        assertEquals(listOf("watch-a", "watch-b", "watch-a"), targets)
    }

    @Test
    fun aRequestAfterAnEditEncodesTheCurrentSnapshot() {
        var selected = "A,B"
        val received = mutableListOf<String>()
        val delivery = WearPrefsDelivery({ selected.toByteArray() }) { _, payload ->
            received += payload.decodeToString()
        }

        delivery.pushTo("watch")
        selected = "A"
        delivery.pushTo("watch")

        assertEquals(listOf("A,B", "A"), received)
    }

    @Test
    fun anUnavailableSnapshotOrMissingTargetSendsNothing() {
        var sends = 0
        val delivery = WearPrefsDelivery({ byteArrayOf() }) { _, _ -> sends++ }

        delivery.push()
        delivery.pushTo("watch")
        delivery.pushTo(null)

        assertEquals(0, sends)
    }
}

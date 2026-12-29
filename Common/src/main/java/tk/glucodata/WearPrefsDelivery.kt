package tk.glucodata

/** Requests get a fresh snapshot even when an identical earlier send was lost. */
internal class WearPrefsDelivery(
    private val encode: () -> ByteArray,
    private val send: (String?, ByteArray) -> Unit,
) {
    fun push() = sendSnapshot(null)

    fun pushTo(nodeName: String?) {
        if (nodeName != null) sendSnapshot(nodeName)
    }

    /** An explicit change must reach the selected node even when discovery is
     * temporarily empty. All other reachable watches still get the new state. */
    fun pushAfterChange(selected: String, peers: Iterable<String>, sendSelected: (String, ByteArray) -> Boolean): Boolean {
        val payload = encode()
        if (payload.isEmpty()) return false
        val queued = sendSelected(selected, payload)
        for (peer in peers) if (peer != selected) send(peer, payload)
        return queued
    }

    private fun sendSnapshot(nodeName: String?) {
        val payload = encode()
        if (payload.isNotEmpty()) send(nodeName, payload)
    }
}

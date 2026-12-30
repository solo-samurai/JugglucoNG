package tk.glucodata

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** An opaque, stable native connection identity, never a mutable host-table index. */
internal data class WearClonePeer(
    val id: String,
    val hybrid: Boolean,
    val enabled: Boolean,
    val pending: Boolean,
    val updatedAtMs: Long,
    val displayNumber: Int,
    val alias: String?,
)

/** Display-only identifiers: never used for native host selection or pairing. */
internal data class WearClonePeerName(val number: Int, val alias: String? = null)

internal interface WearClonePeerNames {
    fun getOrCreate(id: String): WearClonePeerName
    fun rename(id: String, alias: String?)
    fun remove(id: String)
}

internal class WearClonePeerPreferences(private val prefs: () -> SharedPreferences) : WearClonePeerNames {
    @Synchronized override fun getOrCreate(id: String): WearClonePeerName {
        val store = prefs()
        val number = store.getInt("number.$id", 0).takeIf { it > 0 } ?: run {
            val next = store.getInt("next", 1)
            store.edit().putInt("number.$id", next).putInt("next", next + 1).apply()
            next
        }
        return WearClonePeerName(number, store.getString("alias.$id", null))
    }

    @Synchronized override fun rename(id: String, alias: String?) {
        prefs().edit().apply {
            if (alias == null) remove("alias.$id") else putString("alias.$id", alias)
        }.apply()
    }

    @Synchronized override fun remove(id: String) {
        prefs().edit().remove("number.$id").remove("alias.$id").apply()
    }
}

internal interface WearCloneSourceGateway {
    fun list(): String?
    fun add(hybrid: Boolean): String?
    fun qr(id: String): String?
    fun remove(id: String): Boolean
    fun setEnabled(id: String, enabled: Boolean): Boolean
}

/**
 * The native host table is the only persistent owner. Every action is on the
 * exact stable ID selected by the user; native revalidates the ordinary sender
 * role under the host-change lock. QR credentials are requested on demand and
 * deliberately not included in the list or retained in controller state.
 * Call these blocking operations outside the UI thread.
 */
internal class WearCloneSourceController(
    private val gateway: WearCloneSourceGateway,
    private val names: WearClonePeerNames,
) {
    fun list(): List<WearClonePeer> {
        val json = JSONArray(checkNotNull(gateway.list()) { "Could not read Clone senders" })
        val result = List(json.length()) { index ->
            val row = json.getJSONObject(index)
            val id = checkedId(row.getString("id"))
            val name = names.getOrCreate(id)
            WearClonePeer(
                id,
                row.getBoolean("hybrid"),
                row.getBoolean("enabled"),
                row.getBoolean("pending"),
                row.getLong("updatedAtMs").coerceAtLeast(0L),
                name.number,
                name.alias,
            )
        }
        check(result.distinctBy { it.id }.size == result.size) { "Duplicate Clone sender identity" }
        return result
    }

    fun add(hybrid: Boolean): String =
        checkedId(checkNotNull(gateway.add(hybrid)) { "Could not create Clone sender" })

    fun qr(id: String): String {
        val raw = checkNotNull(gateway.qr(checkedId(id))) { "Clone sender unavailable" }
        // Do not display a partial or unauthenticated pairing code on a wearable.
        check(raw.endsWith(QR_SUFFIX)) { "Invalid Clone pairing code" }
        val payload = JSONObject(raw.removeSuffix(QR_SUFFIX))
        check(payload.opt("receive") == true &&
            (payload.opt("pass") as? String)?.isNotBlank() == true &&
            payload.optString("label") == id &&
            listOf("nums", "scans", "stream").none { payload.optBoolean(it) }) {
            "Invalid Clone receiver credentials"
        }
        return raw
    }

    fun remove(id: String): Boolean = gateway.remove(checkedId(id)).also { removed ->
        if (removed) names.remove(id)
    }

    fun rename(id: String, alias: String): Boolean {
        checkedId(id)
        if (list().none { it.id == id }) return false
        val clean = alias.trim().take(MAX_ALIAS_LENGTH).takeIf { it.isNotBlank() }
        names.rename(id, clean)
        return true
    }
    fun setEnabled(id: String, enabled: Boolean): Boolean = gateway.setEnabled(checkedId(id), enabled)

    private fun checkedId(id: String): String {
        require(ID.matches(id)) { "Invalid Clone sender identity" }
        return id
    }

    companion object {
        const val MAX_ALIAS_LENGTH = 32
        private val ID = Regex("WCS-[0-9a-f]{11}")
        private const val QR_SUFFIX = " MirrorJuggluco"
    }
}

internal object WearCloneSource {
    val controller = WearCloneSourceController(object : WearCloneSourceGateway {
        private fun checkWear() = check(Applic.isWearable) { "Wear sender setup is watch-local" }
        override fun list(): String? { checkWear(); return Natives.wearCloneSourceList() }
        override fun add(hybrid: Boolean): String? { checkWear(); return Natives.wearCloneSourceAdd(hybrid) }
        override fun qr(id: String): String? { checkWear(); return Natives.wearCloneSourceQr(id) }
        override fun remove(id: String): Boolean { checkWear(); return Natives.wearCloneSourceRemove(id) }
        override fun setEnabled(id: String, enabled: Boolean): Boolean {
            checkWear()
            return Natives.wearCloneSourceSetEnabled(id, enabled)
        }
    }, WearClonePeerPreferences {
        requireNotNull(Applic.app).getSharedPreferences("wear_clone_peer_names", Context.MODE_PRIVATE)
    })
}

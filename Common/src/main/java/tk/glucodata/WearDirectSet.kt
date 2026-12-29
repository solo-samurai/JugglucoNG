package tk.glucodata

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.UUID

/** A full expected live sample interval plus connection/report slack. Do not
 * derive this from chart/backfill timestamps or shorten it near a sample boundary:
 * the new collector can miss the first slot while the old one releases. */
internal object DirectAcquisitionBudget {
    const val ACK_MS = 210_000L
    const val UNKNOWN_MINUTES = 5
    const val MIN_MS = 180_000L
    const val MAX_MS = 360_000L
    fun laneMs(minutes: Int): Long = maxOf(MIN_MS, (minutes.takeIf { it in 1..5 } ?: UNKNOWN_MINUTES) * 60_000L + 60_000L)
    // Watch elapsed starts at ACK send, phone elapsed at ACK receipt. An ACK may
    // arrive late; only the phone decides whether the particular lane timed out.
    const val WATCH_PROOF_MS = ACK_MS + MAX_MS
    // A cold phone needs a fresh ownership reply, not another sensor acquisition.
    const val RESTORE_MS = 60_000L
    fun validElapsed(start: Long, now: Long, budget: Long): Boolean = start >= 0L && now - start in 0 until budget
    fun yieldUntil(nowWall: Long, remainingMs: Long?, peerGone: Boolean): Long =
        if (!peerGone && remainingMs != null) nowWall + remainingMs else 0L
}

/** Direct is one global request. Every eligible lane must complete scoped setup
 * before the single atomic route snapshot can authorize the entire handover. */
internal object WearDirectSet {
    // Revision 1 (unreleased draft) cannot prove that a reading belongs to this activation.
    const val CAPABILITY = "direct-route-set-2"
    private const val PREFS = "wear_direct_set"
    private const val MAGIC = "directSet1"
    private const val MAX_LANES = 16
    private const val RETRY_MS = 60_000L
    internal data class Snapshot(val generation: Long, val enabled: Boolean, val lanes: Map<String, Long>)
    /** Local preparation only. No lane is assigned, paused, or sent to the
     * watch until the captured roster has actual transferable setup. */
    internal data class SetupWait(val roster: Set<String>, val untilElapsed: Long)
    internal data class Intent(val snapshot: Snapshot, val epoch: Long = snapshot.generation, val firstProofBaselines: Map<String, Long> = emptyMap(),
        val startedElapsed: Long = -1L, val ackElapsed: Long = -1L,
        val boot: String = "", val budgets: Map<String, Long> = emptyMap(),
        val provedSamples: Map<String, Long> = emptyMap(),
        val restoreUntil: Long = -1L, val restoreBoot: String = "", val setupWait: SetupWait? = null,
        // Local metadata: pre-activation receipt boundary, then last accepted
        // tagged receipt for this exact route. Never a measurement timestamp.
        val proofOrders: Map<String, OwnershipStamp> = emptyMap())
    internal data class Return(val sensor: String, val token: Long)
    internal data class ReadingProof(val node: String, val generation: Long, val sensor: String, val sample: Long,
        val watchBoot: String = "", val order: OwnershipStamp? = null)
    private val worker = ConcurrentHashMap.newKeySet<String>()
    private val retries = ConcurrentHashMap.newKeySet<String>()
    private val returnRetries = ConcurrentHashMap.newKeySet<String>()
    private val watchAckRetries = ConcurrentHashMap.newKeySet<Pair<String, Long>>()
    // A first ACK may arrive during a cold callback restore. Retain the exact
    // receipt only in this process, without publishing any effective lanes.
    private val deferredFirstAcks = ConcurrentHashMap<String, Snapshot>()
    // A deliberate setup can use a complete records-only roster even if BLE
    // is off. Only a snapshot prepared in this live process has that evidence.
    private val preparedWhileUnarmed = ConcurrentHashMap<String, Snapshot>()
    private val restoreWorkers = ConcurrentHashMap.newKeySet<Pair<String, Long>>()
    private data class RestoreProbe(val generation: Long, val nonce: String, val startedElapsed: Long)
    private val restoreProbes = ConcurrentHashMap<String, RestoreProbe>()
    private fun prefs() = Applic.app?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    // Elapsed time survives process death, but not a device reboot. If BOOT_COUNT
    // is unavailable, an incomplete route can safely survive only this process.
    private val processMarker = UUID.randomUUID().toString()
    private fun bootMarker(): String = runCatching {
        "boot:${Settings.Global.getInt(requireNotNull(Applic.app).contentResolver, Settings.Global.BOOT_COUNT)}"
    }.getOrDefault(processMarker)
    private fun phoneKey(node: String) = "phone.$node"
    private fun seenKey(node: String) = "seen.$node"
    private fun pendingKey(node: String) = "returns.$node"
    private fun canonical(id: String?) = SensorIdentity.canonicalSensorId(id)?.takeIf(SensorIdentity::isUsableSensorId)
    private fun valid(id: String) = SensorIdentity.isUsableSensorId(id) && id.toByteArray().size <= 242

    private fun frame(s: Snapshot) = JSONObject().put("kind", "route").put("generation", s.generation)
        .put("enabled", s.enabled).put("lanes", JSONObject(s.lanes))
    private fun decodeFrame(root: JSONObject): Snapshot? = runCatching {
        if (root.optString("kind") != "route" || root.opt("enabled") !is Boolean) return null
        val generation = root.optLong("generation", 0)
        val enabled = root.getBoolean("enabled")
        val values = root.optJSONObject("lanes") ?: return null
        if (generation <= 0 || values.length() > MAX_LANES || (!enabled && values.length() != 0)) return null
        val lanes = values.keys().asSequence().associateWith { key ->
            val token = values.optLong(key, 0)
            if (!valid(key) || token <= 0 || token > generation) return null
            token
        }
        Snapshot(generation, enabled, lanes)
    }.getOrNull()
    private fun wire(first: Int, json: JSONObject): ByteArray = byteArrayOf(first.toByte()) +
        json.put("protocol", MAGIC).toString().toByteArray(Charsets.UTF_8)
    private fun parse(data: ByteArray?): JSONObject? = runCatching {
        if (data == null || data.size !in 3..8192 || data[1] != '{'.code.toByte()) return null
        JSONObject(data.copyOfRange(1, data.size).toString(Charsets.UTF_8)).takeIf { it.optString("protocol") == MAGIC }
    }.getOrNull()
    fun isFrame(data: ByteArray?) = parse(data) != null
    internal fun encode(s: Snapshot, refresh: String? = null) =
        wire(if (s.enabled) 1 else 0, frame(s).apply { if (refresh != null) put("refresh", refresh) })
    internal fun decode(data: ByteArray?): Snapshot? = parse(data)?.let(::decodeFrame)?.takeIf {
        data!![0].toInt() == (if (it.enabled) 1 else 0) &&
            // Empty ON is only a local preparation state, never a route.
            (!it.enabled || (it.lanes.isNotEmpty() && it.lanes.values.all { token -> token == it.generation }))
    }
    internal fun ack(s: Snapshot, refresh: String? = null, samples: Map<String, Long> = emptyMap()) =
        wire(0, JSONObject().put("kind", "ack").put("route", frame(s)).apply {
            if (refresh != null) put("refresh", refresh).put("samples", JSONObject(samples))
        })
    private fun returnWire(r: Return) = wire(0, JSONObject().put("kind", "return").put("sensor", r.sensor).put("token", r.token))

    internal fun phoneIntent(node: String): Intent? = runCatching {
        val root = JSONObject(prefs()?.getString(phoneKey(node), null) ?: return null)
        val snapshot = decodeFrame(root) ?: return null
        val values = root.optJSONObject("firstProofBaselines")
        val baselines = snapshot.lanes.keys.associateWith { values?.optLong(it, 0L)?.coerceAtLeast(0L) ?: 0L }
        val savedBudgets = root.optJSONObject("budgets")
        val budgets = snapshot.lanes.keys.associateWith { id ->
            savedBudgets?.optLong(id, DirectAcquisitionBudget.MAX_MS)?.takeIf {
                it in DirectAcquisitionBudget.MIN_MS..DirectAcquisitionBudget.MAX_MS
            } ?: DirectAcquisitionBudget.MAX_MS
        }
        val savedOrders = root.optJSONObject("proofOrders")
        val orders = snapshot.lanes.keys.mapNotNull { id ->
            savedOrders?.optJSONArray(id)?.takeIf { it.length() == 3 }?.let {
                OwnershipStamp(it.optLong(0, -1), it.optLong(1, -1), it.optLong(2, -2)).takeIf { order -> order.valid }
            }?.let { id to it }
        }.toMap()
        val proof = root.optJSONObject("provedSamples")
        val proved = snapshot.lanes.keys.mapNotNull { id ->
            proof?.optLong(id, 0L)?.takeIf { it > 0L && (it > baselines.getValue(id) ||
                orders[id]?.receiptMs?.let { receipt -> receipt >= 0L } == true) }?.let { id to it }
        }.toMap()
        Intent(snapshot, root.optLong("epoch", snapshot.generation), baselines, root.optLong("startedElapsed", -1L),
            root.optLong("ackElapsed", -1L), root.optString("boot"), budgets, proved,
            root.optLong("restoreUntil", -1L), root.optString("restoreBoot"), root.optJSONArray("setupRoster")?.let { roster ->
                SetupWait((0 until roster.length()).map { roster.getString(it) }.toSet(), root.getLong("setupUntilElapsed"))
            }, orders)
    }.getOrNull()
    internal fun phoneNodes(): Set<String> = prefs()?.all?.keys.orEmpty().filter { it.startsWith("phone.") }
        .map { it.removePrefix("phone.") }.toSet()
    internal fun assigned(node: String): Set<String>? = phoneIntent(node)?.snapshot?.lanes?.keys
    internal fun enabled(node: String): Boolean? = phoneIntent(node)?.snapshot?.enabled
    /** A partial or outdated acknowledgement authorizes no lane. */
    internal fun acknowledgedLanes(desired: Snapshot, acknowledged: Snapshot?): Set<String> =
        if (desired.enabled && desired == acknowledged) desired.lanes.keys else emptySet()
    internal fun effectiveAssigned(node: String): Set<String>? {
        val desired = phoneIntent(node)?.snapshot ?: return null
        val acknowledged = runCatching { decodeFrame(JSONObject(prefs()?.getString("ack.snapshot.$node", null) ?: "{}")) }.getOrNull()
        return acknowledgedLanes(desired, acknowledged)
    }
    fun effectiveNodeFor(serial: String): String? = phoneNodes().firstOrNull { node ->
        effectiveAssigned(node)?.any { SensorIdentity.matches(it, serial) } == true
    }
    /** A queued Return belongs to the old route, not a subsequently committed
     * generation (even before its ACK). Do not clear the new lane's peer proof.
     * Serialize the small state mutation with route and proof commits. */
    @Synchronized internal fun runIfNoCommittedLane(serial: String, action: () -> Unit): Boolean {
        if (phoneNodes().any { node -> phoneIntent(node)?.snapshot?.let { route ->
                route.enabled && route.lanes.keys.any { SensorIdentity.matches(it, serial) }
            } == true }) return false
        action()
        return true
    }

    @Synchronized internal fun acknowledge(node: String, snapshot: Snapshot): Boolean {
        val state = phoneIntent(node)?.takeIf { it.snapshot == snapshot } ?: return false
        val now = SystemClock.elapsedRealtime()
        val next = if (snapshot.enabled && state.ackElapsed < 0L) {
            if (state.boot != bootMarker() || !DirectAcquisitionBudget.validElapsed(state.startedElapsed, now, DirectAcquisitionBudget.ACK_MS)) return false
            state.copy(ackElapsed = now)
        } else state
        // The first complete ACK opens the acquisition budget. A repeat is not
        // a new attempt, and the phone cannot release before this commit.
        val saved = prefs()?.edit()?.putString(phoneKey(node), phoneFrame(next))?.putLong("ack.$node", snapshot.generation)
            ?.putString("ack.snapshot.$node", frame(snapshot).toString())?.commit() == true
        if (saved) {
            deferredFirstAcks.remove(node, snapshot)
            preparedWhileUnarmed.remove(node, snapshot)
        }
        return saved
    }

    private fun phoneFrame(state: Intent): String = frame(state.snapshot).put("epoch", state.epoch)
        .put("startedElapsed", state.startedElapsed).put("ackElapsed", state.ackElapsed).put("boot", state.boot)
        .put("firstProofBaselines", JSONObject(state.firstProofBaselines)).put("budgets", JSONObject(state.budgets))
        .put("provedSamples", JSONObject(state.provedSamples)).put("proofOrders", JSONObject().apply {
            state.proofOrders.forEach { (id, order) -> put(id, JSONArray(listOf(order.boot, order.sentNanos, order.receiptMs))) }
        })
        .put("restoreUntil", state.restoreUntil).put("restoreBoot", state.restoreBoot).apply {
            state.setupWait?.let { put("setupRoster", JSONArray(it.roster)).put("setupUntilElapsed", it.untilElapsed) }
        }.toString()

    private fun savePhone(node: String, state: Intent): Boolean =
        (prefs()?.edit()?.putString(phoneKey(node), phoneFrame(state))?.remove("ack.$node")
            ?.remove("ack.snapshot.$node")?.remove("acquired.$node")?.commit() == true).also { saved ->
            if (saved) {
                deferredFirstAcks[node]?.takeIf { it != state.snapshot }?.let { deferredFirstAcks.remove(node, it) }
                preparedWhileUnarmed[node]?.takeIf { it != state.snapshot }?.let { preparedWhileUnarmed.remove(node, it) }
            }
        }
    private fun next(s: Snapshot?, now: Long = System.currentTimeMillis()) = WearRouteProtocol.nextGeneration(s?.generation ?: 0L, now)
    internal fun begin(node: String, enabled: Boolean): Intent? = synchronized(WearRoutingRequest) { synchronized(this) {
        val previous = phoneIntent(node)
        if (previous?.snapshot?.enabled == enabled) return previous
        val state = Intent(Snapshot(next(previous?.snapshot), enabled, emptyMap()))
        WearDirectSetup.cancel(node)
        state.takeIf { savePhone(node, it) }
    } }
    /** New peer capability is explicit, never inferred from silence. */
    fun negotiate(node: String): Boolean? {
        var known = WearProtocol.directSetCapability(node)
        if (known == null) {
            MessageSender.requestProtocol(node)
            val until = SystemClock.elapsedRealtime() + 3_000
            while (known == null && SystemClock.elapsedRealtime() < until) {
                Thread.sleep(100)
                known = WearProtocol.directSetCapability(node)
            }
        }
        return known
    }
    fun apply(sender: MessageSender, node: String, on: Boolean, enter: Boolean, mayApply: () -> Boolean,
              netInfo: () -> ByteArray?, migrating: WearRoutingRequest.LegacyIntent? = null, resumeEpoch: Long? = null,
              onSetupRejected: ((String) -> Unit)? = null): Boolean {
        if (!mayApply()) return false
        val info = netInfo()
        if (on && info == null && migrating == null && resumeEpoch == null) return false
        if (!mayApply()) return false
        val previous = phoneIntent(node)
        val legacy = WearRoutingRequest.legacyAssignedIfDirect(node)
        if (!on) {
            val state = begin(node, false) ?: return false
            WearRoutingRequest.recordEnterOnly(node, enter)
            info?.let { sender.sendnetinfo(node, it) }
            returnLanesToPhone(node, previous?.snapshot?.lanes?.keys.orEmpty() + listOfNotNull(legacy),
                previous?.snapshot?.enabled ?: (legacy != null))
            val sent = sender.sendDirectSetRoute(node, encode(state.snapshot))
            scheduleRetry(node)
            SensorOwnershipRuntime.onDirectRouteChangedSet()
            return sent
        }
        if (!worker.add(node)) return false
        var monitorStarted = false
        var attemptEpoch: Long? = null
        try {
            // Preserve the legacy route until the entire replacement batch is ready.
            val intent = when {
                migrating != null -> migrationIntent(node, migrating)
                resumeEpoch != null -> phoneIntent(node)?.takeIf {
                    it.snapshot.enabled && it.epoch == resumeEpoch && it.setupWait != null
                } // Never call begin() for a retry: an intervening OFF must win.
                else -> begin(node, true)
            } ?: return false
            val epoch = intent.epoch
            if (migrating == null) attemptEpoch = epoch
            fun current() = mayApply() && (if (migrating != null) migrationIntent(node, migrating) != null else phoneIntent(node)?.epoch == epoch)
            fun fail(): Boolean { attemptEpoch?.let { abortGlobal(node, it) }; return false }
            if (migrating == null) WearRoutingRequest.recordEnterOnly(node, enter)
            info?.let { sender.sendnetinfo(node, it) }
            if (!current()) return fail()
            val existing = intent.snapshot
            val required = eligibleLanes().toSet()
            if (!validBatch(required) || required.any { WearRoutingRequest.assignedElsewhere(node, it) }) {
                return fail()
            }
            // An amounts-only settings action must not restart a working global route.
            if (existing.lanes.isNotEmpty()) {
                if (existing.lanes.keys != required) return fail()
                val sent = sender.sendDirectSetRoute(node, encode(existing))
                scheduleRetry(node)
                return sent
            }
            val wait = intent.setupWait
            if (wait != null && !validSetupWait(intent, required)) return fail()
            val remaining = setupWaitMillis(required)
            if (remaining > 0) {
                // A legacy migration leaves its established route alone and
                // can retry through its existing handshake after warmup.
                if (migrating != null) return false
                return deferSetup(node, epoch, required, remaining) || fail()
            }
            // Readiness ended the warmup preflight. Setup delivery has its own
            // bounded receipts; it must not consume the old warmup deadline.
            if (wait != null && !finishSetupWait(node, epoch, required)) return fail()
            val context = Applic.app ?: return fail()
            val prepared = ArrayList<WearDirectSetup.Pending>()
            for (id in required) {
                if (!current()) return fail()
                val request = WearDirectSetup.begin(node, id, epoch) ?: return fail()
                try {
                    val payload = ManagedSensorHandoff.forSelectedSensor(context, id)
                    if (!WearDirectSetup.awaitApplication(sender, request, payload, allowNativeLegacy = false)) {
                        // An application NACK is distinct from transport timeout.
                        // Report the rejected setup without claiming a particular receiver fault.
                        if (request.result.get() == false && current()) onSetupRejected?.invoke(id)
                        return fail()
                    }
                    prepared += request
                } finally { WearDirectSetup.finish(request) }
            }
            if (!current()) return fail()
            val baselines = required.associateWith { SensorOwnershipRuntime.peerReadingProofSample(it, node) }
            val snapshot = commitPreparedAll(node, epoch, prepared, baselines, migrating) ?: return fail()
            attemptEpoch = epoch
            val committed = sendPreparedRoute(node, snapshot) { sender.sendDirectSetRoute(node, it) } ?: return false
            scheduleRetry(node)
            SensorOwnershipRuntime.onDirectRouteChangedSet()
            monitorStarted = true
            monitorGlobal(node, committed)
            return true
        } catch (th: Throwable) {
            attemptEpoch?.let { abortGlobal(node, it) }
            Log.stack("WearDirectSet", "global Direct preparation", th)
            return false
        } finally { if (!monitorStarted) worker.remove(node) }
    }

    /** A Data Layer send timeout is not proof that the route was undelivered.
     * Keep the prepared generation and its original ACK deadline. Only its exact
     * application ACK permits the phone to release collection; retries reuse it. */
    internal fun sendPreparedRoute(node: String, snapshot: Snapshot, send: (ByteArray) -> Boolean): Intent? {
        if (phoneIntent(node)?.snapshot != snapshot) return null
        if (!send(encode(snapshot))) Log.w("WearDirectSet", "route transport uncertain; awaiting application ACK")
        return phoneIntent(node)?.takeIf { it.snapshot == snapshot }
    }

    private fun setupWaitMillis(required: Set<String>): Long {
        val now = System.currentTimeMillis()
        return SensorBluetooth.mygatts().filter { canonical(it.SerialNumber) in required }
            .maxOfOrNull { runCatching { it.watchSetupWaitMillis(now) }.getOrDefault(0L) } ?: 0L
    }

    internal fun validSetupWait(state: Intent, roster: Set<String>, now: Long = SystemClock.elapsedRealtime()): Boolean =
        state.setupWait?.let { state.boot == bootMarker() && now in 0 until it.untilElapsed && it.roster == roster } == true

    @Synchronized internal fun deferSetup(node: String, epoch: Long, roster: Set<String>, remaining: Long): Boolean {
        val state = phoneIntent(node)?.takeIf { it.epoch == epoch && it.snapshot.enabled && it.snapshot.lanes.isEmpty() }
            ?: return false
        if (!validBatch(roster) || remaining <= 0) return false
        if (state.setupWait != null) return validSetupWait(state, roster) // never extend the original window
        return savePhone(node, state.copy(boot = bootMarker(),
            setupWait = SetupWait(roster, SystemClock.elapsedRealtime() + remaining + RETRY_MS))) // allow one ownership tick
    }

    @Synchronized internal fun finishSetupWait(node: String, epoch: Long, roster: Set<String>,
                                                  now: Long = SystemClock.elapsedRealtime()): Boolean {
        val state = phoneIntent(node)?.takeIf { it.epoch == epoch && it.snapshot.enabled && it.snapshot.lanes.isEmpty() }
            ?: return false
        if (!validSetupWait(state, roster, now)) return false
        return savePhone(node, state.copy(setupWait = null))
    }

    private fun migrationIntent(node: String, command: WearRoutingRequest.LegacyIntent): Intent? =
        if (command.direct && phoneIntent(node) == null && WearRoutingRequest.currentLegacyIntent(node) == command)
            Intent(Snapshot(command.generation, true, emptyMap())) else null

    private fun validBatch(ids: Set<String>) = ids.isNotEmpty() && ids.size <= MAX_LANES && ids.all(::valid)

    /** Exact scoped application receipts are bound to this intent epoch. The
     * actual current eligible set is rechecked after preparation, so no partial
     * roster can become Direct even if sensors change during setup. */
    internal fun commitPreparedAll(node: String, epoch: Long, prepared: List<WearDirectSetup.Pending>,
        baselines: Map<String, Long> = emptyMap(), migrating: WearRoutingRequest.LegacyIntent? = null,
        eligible: () -> Set<String> = { eligibleLanes().toSet() }): Snapshot? = synchronized(WearRoutingRequest) { synchronized(this) {
        val state = (if (migrating == null) phoneIntent(node) else migrationIntent(node, migrating)) ?: return null
        val required = eligible()
        val supplied = prepared.map { it.ticket.sensor }.toSet()
        if (!state.snapshot.enabled || state.epoch != epoch || state.snapshot.lanes.isNotEmpty() ||
            !validBatch(required) || supplied != required || prepared.size != required.size ||
            state.setupWait != null ||
            (migrating != null && required.none { SensorIdentity.matches(it, migrating.serial) }) ||
            prepared.any { it.nodeId != node || it.routeEpoch != epoch || it.result.get() != true } ||
            required.any { WearRoutingRequest.assignedElsewhere(node, it) }) return null
        val generation = next(state.snapshot)
        val snapshot = Snapshot(generation, true, required.associateWith { generation })
        // Preserve the pre-activation proof boundary across process death.
        // This is local comparison metadata only, never part of the wire route.
        val budgets = required.associateWith { id -> DirectAcquisitionBudget.laneMs(runCatching {
            SensorBluetooth.mygatts().firstOrNull { SensorIdentity.matches(it.SerialNumber, id) }?.readingIntervalMinutes ?: 0
        }.getOrDefault(0)) }
        val unarmed = SensorBluetooth.blueone?.bluetoothStarted != true
        state.copy(snapshot = snapshot, startedElapsed = SystemClock.elapsedRealtime(), boot = bootMarker(), budgets = budgets, setupWait = null,
            firstProofBaselines = required.associateWith { baselines[it]?.coerceAtLeast(0L) ?: 0L },
            proofOrders = required.mapNotNull { id -> SensorOwnershipRuntime.peerAcceptanceOrder(node, id)?.let { id to it } }.toMap())
            .takeIf { savePhone(node, it) }?.snapshot?.also { committed ->
                if (unarmed) preparedWhileUnarmed[node] = committed
            }
    } }

    /** A records-only phone needs its controller and receivers armed on a real
     * Direct return, not just its individual callbacks resumed. Use the same
     * native slot as other hand-back operations, outside the route locks. */
    private fun returnLanesToPhone(node: String, lanes: Set<String>, rearm: Boolean) {
        lanes.forEach { SensorOwnershipRuntime.requestPhoneOwnership(it, true) }
        if (!rearm || Applic.isWearable) return
        MessageReceiver.runNativeOp("restore phone radio for Direct return") {
            // A replacement request wins over a queued OFF. Do not disturb
            // an already armed phone, including unrelated collecting lanes.
            if (!WearRoutingRequest.directRequested(node) &&
                (!Natives.getusebluetooth() || SensorBluetooth.blueone?.bluetoothStarted != true)) {
                Applic.app?.let { Applic.setbluetooth(it, true) }
            }
        }
    }

    /** Abort only the still-current global activation, without parking or
     * excluding the sensor that failed. The OFF tombstone supersedes every lane. */
    internal fun abortGlobal(node: String, epoch: Long, stillFailed: (Intent) -> Boolean = { true }): Boolean {
        val lanes = synchronized(WearRoutingRequest) { synchronized(this) {
            val state = phoneIntent(node) ?: return false
            if (!state.snapshot.enabled || state.epoch != epoch || !stillFailed(state)) return false
            begin(node, false) ?: return false
            state.snapshot.lanes.keys
        } }
        returnLanesToPhone(node, lanes, true)
        Log.w("WearDirectSet", "global Direct acquisition/return ended; returning all sensors to phone")
        sendCurrent(node)
        SensorOwnershipRuntime.onDirectRouteChangedSet()
        UiRefreshBus.requestStatusRefresh()
        return true
    }

    /** Initial acquisition is all-or-none. After completion, ordinary silence
     * or discovery loss permits a temporary phone fallback, not an OFF route.
     * Only the selected watch's confirmed stand-down ends an acquired request. */
    internal fun abortOnPhoneFallback(node: String, serial: String, generation: Long, phoneShouldRead: Boolean): Boolean {
        val state = phoneIntent(node) ?: return false
        if (!phoneShouldRead) return false
        return abortGlobal(node, state.epoch) { current ->
            current.snapshot.generation == generation &&
                effectiveAssigned(node)?.any { SensorIdentity.matches(it, serial) } == true &&
                (!acquisitionCompleted(node, current.snapshot) ||
                    SensorOwnershipRuntime.confirmedDirectStandDown(node, serial, generation))
        }
    }

    internal fun acquiredGeneration(node: String, generation: Long): Boolean =
        phoneIntent(node)?.snapshot?.let { it.generation == generation && acquisitionCompleted(node, it) } == true

    internal fun globalAcquired(snapshot: Snapshot, acknowledged: Set<String>, proof: (String) -> Boolean): Boolean =
        snapshot.enabled && snapshot.lanes.isNotEmpty() && acknowledged == snapshot.lanes.keys && snapshot.lanes.keys.all(proof)

    /** Once all fresh proofs establish this exact generation, subsequent loss
     * is handled by the ownership runtime's normal peer-loss/fallback policy.
     * Do not restart the first-acquisition deadline every heartbeat. */
    @Synchronized internal fun recordAcquired(node: String, snapshot: Snapshot, proof: (String) -> Boolean): Boolean {
        if (phoneIntent(node)?.snapshot != snapshot || !globalAcquired(snapshot, effectiveAssigned(node).orEmpty(), proof)) return false
        return prefs()?.edit()?.putLong("acquired.$node", snapshot.generation)?.commit() == true
    }
    internal fun acquisitionCompleted(node: String, snapshot: Snapshot): Boolean =
        snapshot.enabled && snapshot == phoneIntent(node)?.snapshot &&
            prefs()?.getLong("acquired.$node", 0L) == snapshot.generation &&
            effectiveAssigned(node) == snapshot.lanes.keys

    /** First acquisition is a durable fact about this exact generation, not a
     * current ownership report. Once proven, a lane is governed by ordinary
     * peer-loss policy while another, slower lane is still acquiring. */
    @Synchronized internal fun recordActivationProof(node: String, intent: Intent): Boolean {
        val current = phoneIntent(node)?.takeIf { it.snapshot == intent.snapshot } ?: return false
        if (current.boot != bootMarker()) return false
        return recordAcquired(node, current.snapshot) { it in current.provedSamples }
    }

    private fun remaining(state: Intent, id: String, now: Long): Long {
        if (state.boot != bootMarker() || state.ackElapsed < 0L || now < state.ackElapsed) return 0L
        return ((state.budgets[id] ?: DirectAcquisitionBudget.MAX_MS) - (now - state.ackElapsed)).coerceAtLeast(0L)
    }

    /** null: this process has established the lane's generation (ordinary loss/fallback policy).
     * Zero: expired. A restored proof gets only a short, durable refresh window,
     * never another acquisition budget. */
    @Synchronized internal fun pendingLaneRemaining(node: String, serial: String, generation: Long): Long? {
        val state = phoneIntent(node)?.takeIf { it.snapshot.generation == generation } ?: return null
        val id = state.snapshot.lanes.keys.firstOrNull { SensorIdentity.matches(it, serial) } ?: return null
        val now = SystemClock.elapsedRealtime()
        if (!acquisitionCompleted(node, state.snapshot) && id !in state.provedSamples)
            return remaining(state, id, now)
        if (SensorOwnershipRuntime.confirmedDirectGeneration(node, id, generation)) return null
        val restored = beginRestore(node, state, now) ?: return 0L
        val left = restoreRemaining(restored, now)
        if (left > 0L) refreshRestored(node, restored.snapshot)
        return left
    }

    private fun beginRestore(node: String, state: Intent, now: Long = SystemClock.elapsedRealtime()): Intent? {
        // Keep the original deadline even across repeated process restarts.
        if (state.restoreUntil >= 0L) return state
        val unproved = if (acquisitionCompleted(node, state.snapshot)) emptySet()
            else state.snapshot.lanes.keys - state.provedSamples.keys
        val budget = minOf(DirectAcquisitionBudget.RESTORE_MS, unproved.minOfOrNull { remaining(state, it, now) } ?: Long.MAX_VALUE)
        val next = state.copy(restoreUntil = now + budget, restoreBoot = bootMarker())
        return next.takeIf { prefs()?.edit()?.putString(phoneKey(node), phoneFrame(it))?.commit() == true }
    }

    /** Missing callbacks are provisional only during initialization, and only
     * while the original same-boot first-ACK window remains. An extra lane
     * or an initialized mismatch is a real roster change. */
    private fun coldFirstAckRoster(state: Intent, roster: Set<String>, initialized: Boolean): Boolean =
        state.ackElapsed < 0L && state.snapshot.lanes.isNotEmpty() && !initialized &&
            state.snapshot.lanes.keys.containsAll(roster) && !acquisitionExpired(state)

    /** Discovery can precede Bluetooth.start(), which only sets bluetoothStarted
     * after restoring callbacks. A completed assignment cannot infer removal
     * from an uninitialized roster, even after fallback. This does not open a
     * hold or retry window. Incomplete acquisition keeps its original deadline;
     * once initialized, actual roster changes still revoke Direct. */
    @Synchronized private fun waitForColdRoster(node: String, snapshot: Snapshot): Boolean {
        if (SensorBluetooth.blueone?.bluetoothStarted == true) return false
        val state = phoneIntent(node)?.takeIf { it.snapshot == snapshot } ?: return false
        if (state.ackElapsed < 0L) {
            // A mismatch observed during callback initialization invalidates
            // any earlier same-process records-only roster evidence.
            preparedWhileUnarmed.remove(node, snapshot)
            return coldFirstAckRoster(state, eligibleLanes().toSet(), initialized = false)
        }
        if (acquisitionCompleted(node, snapshot)) return true
        val proven = state.provedSamples.keys
        // A cold process may have acknowledged the route without receiving
        // its first proof yet. The already-running acquisition clock still
        // bounds callback restoration; do not treat an empty proof map as OFF.
        if (proven.isEmpty()) {
            if (effectiveAssigned(node) != snapshot.lanes.keys || acquisitionExpired(state)) return false
        } else if (state.restoreUntil < 0L && proven.all {
                SensorOwnershipRuntime.confirmedDirectGeneration(node, it, snapshot.generation)
            }) return false
        val restored = beginRestore(node, state) ?: return false
        if (restoreRemaining(restored) == 0L) return false
        refreshRestored(node, snapshot)
        return true
    }

    /** Recovery after an actual temporary phone fallback needs fresh selected
     * ownership, not a second yield window. Reuse the refresh transaction with
     * the hold already expired; ordinary fresh selected reports may also resolve it. */
    @Synchronized internal fun requestAcquiredRefresh(node: String, generation: Long) {
        val state = phoneIntent(node)?.takeIf { it.snapshot.generation == generation } ?: return
        if (state.restoreUntil >= 0L || !acquisitionCompleted(node, state.snapshot)) return
        val next = state.copy(restoreUntil = SystemClock.elapsedRealtime(), restoreBoot = bootMarker())
        if (prefs()?.edit()?.putString(phoneKey(node), phoneFrame(next))?.commit() == true) restoreProbes.remove(node)
    }

    private fun restoreRemaining(state: Intent, now: Long = SystemClock.elapsedRealtime()): Long =
        if (state.restoreBoot == bootMarker()) (state.restoreUntil - now).coerceIn(0L, DirectAcquisitionBudget.RESTORE_MS) else 0L

    /** Recovery after an acquired route's wait expires can confirm ownership,
     * but must never delay phone collection again. Bound the challenge itself
     * so a delayed reply from an old disconnected period cannot refresh it. */
    @Synchronized internal fun restoreFrame(node: String, snapshot: Snapshot): ByteArray? {
        val state = phoneIntent(node)?.takeIf { it.snapshot == snapshot && it.restoreUntil >= 0L } ?: return null
        if (restoreRemaining(state) == 0L && !acquisitionCompleted(node, snapshot)) return null
        val now = SystemClock.elapsedRealtime()
        val probe = restoreProbes[node]?.takeIf {
            it.generation == snapshot.generation && DirectAcquisitionBudget.validElapsed(it.startedElapsed, now, DirectAcquisitionBudget.RESTORE_MS)
        } ?: RestoreProbe(snapshot.generation, UUID.randomUUID().toString(), now).also { restoreProbes[node] = it }
        return encode(snapshot, probe.nonce)
    }

    private fun refreshRestored(node: String, snapshot: Snapshot) {
        val key = node to snapshot.generation
        if (!restoreWorkers.add(key)) return
        MessageSender.scope.launch(Dispatchers.IO) {
            try {
                while (MessageSender.outgoingAllowed()) {
                    val state = phoneIntent(node)?.takeIf { it.snapshot == snapshot } ?: break
                    if (restoreRemaining(state) == 0L) break
                    val frame = restoreFrame(node, snapshot) ?: break
                    MessageSender.getMessageSender()?.sendDirectSetRoute(node, frame)
                    delay(5_000)
                }
            } finally {
                restoreWorkers.remove(key)
                val state = phoneIntent(node)?.takeIf { it.snapshot == snapshot }
                if (state != null && state.restoreUntil >= 0L && restoreRemaining(state) == 0L) {
                    // There may be no callback yet to schedule reconciliation.
                    ensurePrepared(node)
                    SensorOwnershipRuntime.onDirectRouteChangedSet()
                }
            }
        }
    }

    /** The watch must echo this process's challenge for the exact route. A
     * heartbeat or a delayed response from before this probe cannot confirm
     * ownership. Refresh never counts toward missing first-acquisition proof. */
    @Synchronized private fun acceptRestored(node: String, snapshot: Snapshot, reply: JSONObject) {
        val state = phoneIntent(node)?.takeIf { it.snapshot == snapshot } ?: return
        if (state.restoreUntil < 0L || (restoreRemaining(state) == 0L && !acquisitionCompleted(node, snapshot))) return
        val probe = restoreProbes[node] ?: return
        if (probe.generation != snapshot.generation || reply.optString("refresh") != probe.nonce ||
            !DirectAcquisitionBudget.validElapsed(probe.startedElapsed, SystemClock.elapsedRealtime(), DirectAcquisitionBudget.RESTORE_MS)) return
        val samples = reply.optJSONObject("samples") ?: return
        var restored = state
        for (id in snapshot.lanes.keys) {
            if (id !in state.provedSamples && !acquisitionCompleted(node, snapshot)) continue
            if (SensorOwnershipRuntime.hasCurrentDirectReport(node, id, snapshot.generation)) continue
            val sample = samples.optLong(id)
            if (sample <= 0L) continue
            // A fresh challenge-bound response reports the current local owner,
            // not a new acquisition. Its measurement clock can move backward.
            SensorOwnershipRuntime.onDirectReadingProof(node, id, sample, snapshot.generation,
                restoreProbeStartedElapsed = probe.startedElapsed)
            if (!SensorOwnershipRuntime.hasCurrentDirectReport(node, id, snapshot.generation)) continue
            // Keep the historical acquisition watermark for activation dedup;
            // current ownership above is independent of that measurement time.
            restored = restored.copy(provedSamples = restored.provedSamples +
                (id to maxOf(state.provedSamples[id] ?: 0L, sample)))
        }
        clearRestoreIfConfirmed(node, restored)

    }

    private fun clearRestoreIfConfirmed(node: String, state: Intent) {
        if (state.restoreUntil < 0L) return
        val proven = if (acquisitionCompleted(node, state.snapshot)) state.snapshot.lanes.keys else state.provedSamples.keys
        val next = if (state.snapshot.lanes.keys == eligibleLanes().toSet() &&
            proven.all { SensorOwnershipRuntime.hasCurrentDirectReport(node, it, state.snapshot.generation) })
            state.copy(restoreUntil = -1L, restoreBoot = "") else state
        if (prefs()?.edit()?.putString(phoneKey(node), phoneFrame(next))?.commit() == true && next.restoreUntil < 0L)
            restoreProbes.remove(node)
    }

    internal fun acquisitionExpired(state: Intent, now: Long = SystemClock.elapsedRealtime()): Boolean {
        if (state.boot != bootMarker()) return true
        if (state.ackElapsed < 0L) return !DirectAcquisitionBudget.validElapsed(state.startedElapsed, now, DirectAcquisitionBudget.ACK_MS)
        val unproved = state.snapshot.lanes.keys - state.provedSamples.keys
        if (unproved.isNotEmpty()) return unproved.any { remaining(state, it, now) == 0L }
        // If saving the final complete generation repeatedly failed, do not
        // leave this request pending indefinitely after every lane had a chance.
        return state.snapshot.lanes.keys.all { remaining(state, it, now) == 0L }
    }

    @Synchronized private fun acquisitionExpired(node: String, snapshot: Snapshot): Boolean =
        phoneIntent(node)?.takeIf { it.snapshot == snapshot }?.let { acquisitionExpired(it) } ?: false

    /** Called only for a generation-tagged accepted local Watch sample. Do
     * not promote a history-only/old report to a proof or latch a late packet. */
    @Synchronized internal fun acceptActivationProof(node: String, id: String, generation: Long, sample: Long, order: OwnershipStamp? = null): Boolean {
        val state = phoneIntent(node) ?: return false
        val now = SystemClock.elapsedRealtime()
        if (state.snapshot.lanes[id] != generation || state.boot != bootMarker() || sample <= 0L) return false
        val boundary = state.proofOrders[id]
        if (order != null) {
            if (!order.valid || order.receiptMs < 0L || boundary?.let { !order.receiptNewerThan(it) } == true ||
                state.proofOrders.values.any { order.boot < it.boot } ||
                SensorOwnershipRuntime.peerSourceBoot(node)?.let { order.boot < it } == true) return false
        } else {
            // Legacy proof still needs the old measurement boundary. Once a
            // stamped lane has proved, unordered retries cannot renew it.
            if (sample <= (state.firstProofBaselines[id] ?: 0L) || sample <= (state.provedSamples[id] ?: 0L) ||
                boundary != null && id in state.provedSamples) return false
        }
        // A delayed packet from before a phone restart is not a response to
        // this process. An already-proved lane must refresh its current state.
        if ((id in state.provedSamples || acquisitionCompleted(node, state.snapshot)) &&
            !SensorOwnershipRuntime.confirmedDirectGeneration(node, id, generation)) return false
        val timely = if (state.ackElapsed < 0L) DirectAcquisitionBudget.validElapsed(state.startedElapsed, now, DirectAcquisitionBudget.ACK_MS)
            else remaining(state, id, now) > 0L
        if (!timely) return false
        // Update current ownership before exposing the durable first-proof bit;
        // otherwise reconciliation could briefly return an actually acquired lane.
        SensorOwnershipRuntime.onDirectReadingProof(node, id, sample, generation, preserveStandDown = true, stamp = order)
        // Preserve the actual measurement and historical maximum; source order
        // is the replay boundary even when the watch clock moved backward.
        val next = state.copy(provedSamples = state.provedSamples + (id to maxOf(state.provedSamples[id] ?: 0L, sample)),
            proofOrders = if (order != null) state.proofOrders + (id to order) else state.proofOrders)
        if (prefs()?.edit()?.putString(phoneKey(node), phoneFrame(next))?.commit() != true) return false
        clearRestoreIfConfirmed(node, next)
        return true
    }

    /** Callback restoration can finish between a partial roster snapshot and
     * the readiness check. Re-read readiness before the final roster comparison
     * under the exact route's abort guard. */
    private fun abortRosterMismatch(node: String, intent: Intent): Boolean =
        abortGlobal(node, intent.epoch) { state ->
            state.snapshot == intent.snapshot && !waitForColdRoster(node, state.snapshot) &&
                (state.snapshot.lanes.isEmpty() || state.snapshot.lanes.keys != eligibleLanes().toSet())
        }

    /** Same bounded acquisition window as before, but success is all-or-none.
     * A stale receipt from before this attempt cannot establish ownership. */
    private fun monitorGlobal(node: String, intent: Intent) {
        val (snapshot, epoch) = intent
        MessageSender.scope.launch(Dispatchers.IO) {
            try {
                while (phoneIntent(node)?.epoch == epoch && enabled(node) == true) {
                    if (acquisitionCompleted(node, snapshot)) break
                    if (!MessageSender.outgoingAllowed()) { abortGlobal(node, epoch); break }
                    if (snapshot.lanes.keys != eligibleLanes().toSet()) {
                        if (waitForColdRoster(node, snapshot)) { delay(1_000); continue }
                        if (abortRosterMismatch(node, intent) || phoneIntent(node)?.snapshot != snapshot) break
                        // The roster may have completed while checking the
                        // mismatch. Keep this same monitor, not a new deadline.
                        if (snapshot.lanes.keys != eligibleLanes().toSet()) { delay(1_000); continue }
                    }
                    recheckDeferredFirstAck(node)
                    if (recordActivationProof(node, intent)) break
                    if (phoneIntent(node)?.snapshot != snapshot) break
                    if (acquisitionExpired(node, snapshot)) { abortGlobal(node, epoch); break }
                    delay(1_000)
                }
            } finally { worker.remove(node) }
        }
    }

    /** Reconnect/process-restart checks never enroll a missing lane alone.
     * Either the exact complete set is proven or the global request ends. */
    fun ensurePrepared(node: String) {
        if (Applic.isWearable || !MessageSender.outgoingAllowed() || WearProtocol.directSetCapability(node) != true ||
            enabled(node) != true) return
        recheckDeferredFirstAck(node)
        if (!worker.add(node)) return
        val intent = phoneIntent(node)
        intent?.setupWait?.let { wait ->
            val roster = eligibleLanes().toSet()
            // On process restart the callbacks may not have been built yet.
            val cold = roster != wait.roster && wait.roster.containsAll(roster) && SensorBluetooth.blueone?.bluetoothStarted != true
            val valid = validSetupWait(intent, if (cold) wait.roster else roster)
            val sender = MessageSender.getMessageSender()
            val ready = valid && !cold && sender?.nodes?.any { it.id == node } == true && setupWaitMillis(roster) == 0L
            worker.remove(node)
            if (!valid) abortGlobal(node, intent.epoch) { it.setupWait == wait && it.snapshot.lanes.isEmpty() }
            else if (ready && sender != null) MessageSender.scope.launch(Dispatchers.IO) {
                apply(sender, node, true, WearRoutingRequest.enterRequested(node),
                    mayApply = { MessageSender.outgoingAllowed() && WearProtocol.directSetCapability(node) == true },
                    netInfo = { null }, resumeEpoch = intent.epoch)
            }
            return
        }
        if (intent == null || intent.snapshot.lanes.keys != eligibleLanes().toSet() || intent.snapshot.lanes.isEmpty()) {
            if (intent != null) {
                val waiting = waitForColdRoster(node, intent.snapshot)
                // Use the ordinary one-second acquisition monitor even before
                // the first ACK; the discovery retry alone can miss the deadline.
                if (waiting && intent.ackElapsed < 0L) { monitorGlobal(node, intent); return }
                if (!waiting && !abortRosterMismatch(node, intent) &&
                    phoneIntent(node)?.snapshot == intent.snapshot && intent.snapshot.lanes.isNotEmpty()) {
                    recheckDeferredFirstAck(node)
                    monitorGlobal(node, intent)
                    return
                }
            }
            worker.remove(node)
            return
        }
        synchronized(this) {
            phoneIntent(node)?.takeIf { it.snapshot == intent.snapshot }?.let { clearRestoreIfConfirmed(node, it) }
        }
        if (acquisitionCompleted(node, intent.snapshot)) {
            worker.remove(node)
            return
        }
        monitorGlobal(node, intent)
    }
    /** Capture the watch route at local acceptance, never later when the IO task runs.
     * A retained sample, ordinary heartbeat, or delayed previous-generation report is not proof. */
    @Synchronized internal fun readingProof(serial: String, previous: Long, sample: Long, acceptedElapsed: Long = SystemClock.elapsedRealtime()): ReadingProof? {
        val shared = prefs() ?: return null
        if (sample <= 0L || sample == previous) return null
        val now = SystemClock.elapsedRealtime()
        if (acceptedElapsed !in 0L..now) return null
        val node = watchNode() ?: return null
        val route = watchSnapshot()?.takeIf(::watchActivated) ?: return null
        val lane = route.lanes.keys.firstOrNull { SensorIdentity.matches(it, serial) } ?: return null
        val boot = refreshWatchProofClock(node, route, acceptedElapsed) ?: return null
        val start = shared.getLong("watch.startElapsed", -1L)
        // A callback captured before the delivered ACK is not acquisition even
        // if its proof construction raced with activation.
        if (!DirectAcquisitionBudget.validElapsed(start, now, DirectAcquisitionBudget.WATCH_PROOF_MS) ||
            !DirectAcquisitionBudget.validElapsed(start, acceptedElapsed, DirectAcquisitionBudget.WATCH_PROOF_MS)) return null
        val order = OwnershipStamp.capture(acceptedElapsed)
        if (sample < previous && order == null) return null // legacy sender must advance measurement time
        return ReadingProof(node, route.generation, lane, sample, boot, order)
    }
    internal fun proofFrame(p: ReadingProof): ByteArray = wire(0, JSONObject().put("kind", "proof")
        .put("generation", p.generation).put("sensor", p.sensor).put("sample", p.sample).apply {
            p.order?.let { put("orderBoot", it.boot).put("orderSent", it.sentNanos).put("orderReceipt", it.receiptMs) }
        })
    internal suspend fun deliverProof(p: ReadingProof,
        localFresh: () -> Boolean = { SensorOwnershipRuntime.canRetryLocalReadingProof(p.sensor, p.sample, p.order?.receiptMs) },
        send: (ByteArray) -> Boolean, wait: suspend () -> Unit) {
        val payload = proofFrame(p)
        while (watchNode() == p.node && watchSnapshot()?.let { route ->
                route.generation == p.generation && watchActivated(route) && p.sensor in route.lanes
            } == true && p.watchBoot == bootMarker() && prefs()?.getString("watch.boot", "") == p.watchBoot &&
            DirectAcquisitionBudget.validElapsed(prefs()?.getLong("watch.startElapsed", -1L) ?: -1L,
                SystemClock.elapsedRealtime(), DirectAcquisitionBudget.WATCH_PROOF_MS) && localFresh()) {
            if (send(payload)) return
            wait()
        }
    }
    fun sendProof(p: ReadingProof) {
        MessageSender.scope.launch(Dispatchers.IO) {
            deliverProof(p, send = { MessageSender.getMessageSender()?.sendDirectSetReply(p.node, it) == true },
                wait = { delay(5_000) })
        }
    }

    internal fun eligibleLanes(): List<String> {
        val primary = canonical(SensorIdentity.resolveMainSensor())
        return SensorBluetooth.mygatts().asSequence().filter { cb ->
            cb.usesBluetoothDiscovery() && (!cb.pauseRequested() || SensorOwnershipRuntime.hasStoodDown(cb.SerialNumber)) &&
                !CloneSensorRegistry.isCloneSensor(cb.SerialNumber)
        }.mapNotNull { canonical(it.SerialNumber) }.distinct().sortedBy { it != primary }.toList()
    }
    /** Never present a partially acquired global request as connected. */
    const val STATUS_LEGACY = 0
    const val STATUS_OFF = 1
    const val STATUS_WATCH = 2
    const val STATUS_PENDING = 3
    const val STATUS_WARMUP = 4
    fun status(node: String): Int {
        val intent = phoneIntent(node) ?: return STATUS_LEGACY
        val route = intent.snapshot
        if (!route.enabled) return STATUS_OFF
        if (intent.setupWait != null) return STATUS_WARMUP
        return if (route.lanes.keys == eligibleLanes().toSet() && acquisitionCompleted(node, route) &&
            globalAcquired(route, effectiveAssigned(node).orEmpty()) {
                SensorOwnershipRuntime.confirmedDirectGeneration(node, it, route.generation) &&
                    SensorOwnershipRuntime.hasFreshPeerReadingProof(it, node = node) &&
                    SensorOwnershipRuntime.hasStoodDown(it)
            }) STATUS_WATCH else STATUS_PENDING
    }

    fun tickPhone() {
        if (!Applic.isWearable) phoneNodes().forEach { node ->
            if (enabled(node) != true) return@forEach
            ensurePrepared(node)
            // While the phone is temporarily reading, retry a lost reconnect
            // probe on the existing ownership tick only when the selected node is reachable.
            val state = phoneIntent(node) ?: return@forEach
            if (state.restoreUntil >= 0L && restoreRemaining(state) == 0L && acquisitionCompleted(node, state.snapshot) &&
                state.snapshot.lanes.keys.any { !SensorOwnershipRuntime.hasCurrentDirectReport(node, it, state.snapshot.generation) } &&
                MessageSender.getMessageSender()?.nodes?.any { it.id == node } == true) sendCurrent(node)
        }
    }
    /** Returning any lane of a global Direct request must stop the whole
     * request. A stale token still cannot revoke a later activation. */
    fun returnGlobalForSensor(node: String, serial: String, token: Long? = null): Boolean {
        val state = phoneIntent(node) ?: return false
        if (!state.snapshot.enabled) return false
        val id = state.snapshot.lanes.keys.firstOrNull { SensorIdentity.matches(it, serial) }
        if (token != null && (id == null || id != serial || state.snapshot.lanes[id] != token)) return false
        if (id == null && (token != null || (canonical(serial) ?: return false) !in eligibleLanes())) return false
        return abortGlobal(node, state.epoch)
    }
    fun stopPayload(node: String): ByteArray? {
        if (WearProtocol.directSetCapability(node) == false) { dropForLegacy(node); return null }
        val previous = phoneIntent(node) ?: return null
        val state = begin(node, false) ?: return null
        returnLanesToPhone(node, previous.snapshot.lanes.keys, previous.snapshot.enabled)
        SensorOwnershipRuntime.onDirectRouteChangedSet()
        return encode(state.snapshot)
    }
    /** Explicit downgrade: the old wire can express just one lane. Do not retain
     * additional assignments that the downgraded peer cannot acknowledge. */
    fun dropForLegacy(node: String) = synchronized(WearRoutingRequest) { synchronized(this) {
        if (WearProtocol.directSetCapability(node) != false) return
        val previous = phoneIntent(node) ?: return
        WearDirectSetup.cancel(node)
        if (prefs()?.edit()?.remove(phoneKey(node))?.remove("ack.$node")?.remove("ack.snapshot.$node")?.remove("acquired.$node")?.commit() != true) return
        deferredFirstAcks.remove(node, previous.snapshot)
        preparedWhileUnarmed.remove(node, previous.snapshot)
        // The older wire cannot express the global route. Return all lanes;
        // a new deliberate legacy request uses the existing legacy path.
        WearRoutingRequest.record(node, false, WearRoutingRequest.enterRequested(node), null)
        returnLanesToPhone(node, previous.snapshot.lanes.keys, previous.snapshot.enabled)
    } }

    fun onPeerAvailable(node: String) {
        if (Applic.isWearable) {
            if (watchNode() == node) {
                watchSnapshot()?.takeIf { it.enabled }?.let { route ->
                    if (watchActivated(route)) refreshWatchProofClock(node, route)
                    else sendWatchAck(node, route)
                }
                retryReturns(node)
            }
        } else if (WearProtocol.directSetCapability(node) == true) {
            resumePhoneRoute(node) { command ->
                // The old one-byte ON cannot name the sensor. An upgraded
                // watch must keep its existing assignment until the complete
                // scoped setup and replacement route are ready.
                MessageSender.scope.launch(Dispatchers.IO) {
                    MessageSender.getMessageSender()?.let { sender ->
                        apply(sender, node, true, WearRoutingRequest.enterRequested(node),
                            mayApply = { WearProtocol.directSetCapability(node) == true && MessageSender.outgoingAllowed() },
                            netInfo = { null }, migrating = command)
                    }
                }
            }
        }
    }
    internal fun resumePhoneRoute(node: String, prepareLegacy: (WearRoutingRequest.LegacyIntent) -> Unit) {
        if (phoneIntent(node) != null) { sendCurrent(node); ensurePrepared(node) }
        else WearRoutingRequest.currentLegacyIntent(node)?.takeIf { it.direct }?.let(prepareLegacy)
    }
    fun sendCurrent(node: String, replyingToSetReturn: Boolean = false) {
        val snapshot = phoneIntent(node)?.snapshot ?: return
        // The global ON intent may be pending locally during scoped setup;
        // never send an empty ON before the complete batch commits.
        if (snapshot.enabled && snapshot.lanes.isEmpty()) return
        // An incoming framed Return proves even a pre-upgrade peer can decode OFF.
        if (WearProtocol.directSetCapability(node) != true && !(replyingToSetReturn && !snapshot.enabled)) return
        MessageSender.scope.launch(Dispatchers.IO) {
            if (phoneIntent(node)?.snapshot == snapshot)
                MessageSender.getMessageSender()?.sendDirectSetRoute(node, restoreFrame(node, snapshot) ?: encode(snapshot))
        }
        scheduleRetry(node)
    }
    fun scheduleRetry(node: String) {
        if (WearProtocol.directSetCapability(node) != true || !retries.add(node)) return
        MessageSender.scope.launch(Dispatchers.IO) {
            try {
                while (MessageSender.outgoingAllowed()) {
                    delay(RETRY_MS)
                    val snapshot = phoneIntent(node)?.snapshot ?: break
                    if ((snapshot.enabled && snapshot.lanes.isEmpty()) || prefs()?.getLong("ack.$node", 0L) == snapshot.generation ||
                        MessageSender.getMessageSender()?.nodes?.any { it.id == node } != true || WearProtocol.directSetCapability(node) != true) break
                    MessageSender.getMessageSender()?.sendDirectSetRoute(node, encode(snapshot))
                }
            } finally {
                retries.remove(node)
                val snapshot = phoneIntent(node)?.snapshot
                if (snapshot != null && (!snapshot.enabled || snapshot.lanes.isNotEmpty()) &&
                    prefs()?.getLong("ack.$node", 0L) != snapshot.generation && MessageSender.outgoingAllowed() && WearProtocol.directSetCapability(node) == true &&
                    MessageSender.getMessageSender()?.nodes?.any { it.id == node } == true) scheduleRetry(node)
            }
        }
    }
    /** A first ACK is not discarded merely because the phone is cold.
     * The same acquisition worker rechecks the exact receipt when the full
     * roster appears; it never reopens the original ACK deadline. */
    private fun recheckDeferredFirstAck(node: String) {
        val pending = deferredFirstAcks[node] ?: return
        if (phoneIntent(node)?.snapshot != pending) { deferredFirstAcks.remove(node, pending); return }
        // A transient prefix can equal the saved route before additional
        // callbacks arrive. A deferred receipt needs the completion marker.
        if (SensorBluetooth.blueone?.bluetoothStarted == true && acknowledgeCurrentRoster(node, pending))
            SensorOwnershipRuntime.onDirectRouteChangedSet(acceptedOnPhone = pending.lanes.keys)
    }

    /** Never authorize a stale prepared roster, even between monitor ticks. */
    private fun acknowledgeCurrentRoster(node: String, snapshot: Snapshot): Boolean {
        val mismatchedEpoch = synchronized(this) {
            val state = phoneIntent(node)?.takeIf { it.snapshot == snapshot } ?: return false
            if (!snapshot.enabled || state.ackElapsed >= 0L) return acknowledge(node, snapshot)
            val initialized = SensorBluetooth.blueone?.bluetoothStarted == true
            val roster = eligibleLanes().toSet()
            // Read initialization before the roster, so true means that the
            // callback restore has completed. Only an explicit local setup of
            // the exact records-only roster can bypass the radio marker.
            if (snapshot.lanes.keys == roster && (initialized || preparedWhileUnarmed[node] == snapshot))
                return acknowledge(node, snapshot)
            if (coldFirstAckRoster(state, roster, initialized)) {
                preparedWhileUnarmed.remove(node, snapshot)
                deferredFirstAcks[node] = snapshot
                if (worker.add(node)) monitorGlobal(node, state)
                return false
            }
            state.epoch
        }
        // Same lock order as normal abort. Do not revoke a replacement route
        // or infer a new failure if the roster became complete in the meantime.
        abortGlobal(node, mismatchedEpoch) { state ->
            val initialized = SensorBluetooth.blueone?.bluetoothStarted == true
            val roster = eligibleLanes().toSet()
            state.snapshot == snapshot && state.ackElapsed < 0L &&
                (acquisitionExpired(state) || (snapshot.lanes.keys != roster && !coldFirstAckRoster(state, roster, initialized)))
        }
        return false
    }

    fun onPhoneReply(node: String, data: ByteArray?): Boolean {
        val root = parse(data) ?: return false
        if (Applic.isWearable || !MessageSender.outgoingAllowed()) return true
        when (root.optString("kind")) {
            "ack" -> {
                val report = root.optJSONObject("route")?.let(::decodeFrame)
                if (report != null && acknowledgeCurrentRoster(node, report)) {
                    acceptRestored(node, report, root)
                    SensorOwnershipRuntime.onDirectRouteChangedSet(acceptedOnPhone = report.lanes.keys)
                }
            }
            "proof" -> {
                val order = OwnershipStamp(root.optLong("orderBoot", -1L), root.optLong("orderSent", -1L),
                    root.optLong("orderReceipt", -1L)).takeIf { it.valid && it.receiptMs >= 0L }
                if (order == null && (root.has("orderBoot") || root.has("orderSent") || root.has("orderReceipt"))) return true
                acceptActivationProof(node, root.optString("sensor"), root.optLong("generation"), root.optLong("sample"), order)
            }
            "return" -> {
                val id = root.optString("sensor")
                val token = root.optLong("token", 0)
                acceptReturn(node, id, token)
                sendCurrent(node, replyingToSetReturn = valid(id) && token in 1 until Long.MAX_VALUE)
            }
        }
        return true
    }

    /** A reset phone has no route to revoke, but an orphaned watch needs a strictly newer
     * OFF tombstone. Never replace a live legacy route or a newer/pending global activation. */
    internal fun acceptReturn(node: String, id: String, token: Long): Boolean = synchronized(WearRoutingRequest) {
        if (!valid(id) || token !in 1 until Long.MAX_VALUE) return false
        val current = phoneIntent(node)?.snapshot
        if (current?.enabled == true) return returnGlobalForSensor(node, id, token)
        if ((current == null && WearRoutingRequest.directRequested(node)) ||
            (current != null && current.generation > token)) return false
        savePhone(node, Intent(Snapshot(WearRouteProtocol.nextGeneration(token, System.currentTimeMillis()), false, emptyMap())))
    }

    fun watchNode(): String? = prefs()?.getString("watch.node", null)
    internal fun watchSnapshot(): Snapshot? = runCatching {
        decodeFrame(JSONObject(prefs()?.getString("watch.snapshot", null) ?: return null))
    }.getOrNull()
    /** Persist the received route before sending its exact ACK, but do not
     * expose PREFER/radio acquisition to the periodic runtime before the
     * acknowledgement send succeeded. A retry or reconnect can activate it. */
    internal fun watchActivated(snapshot: Snapshot): Boolean = snapshot.enabled && watchSnapshot() == snapshot &&
        prefs()?.getLong("watch.active", 0L) == snapshot.generation
    /** The persisted, delivered ACK remains authorization across reboot, even
     * when the phone is unavailable. Rebase only the watch-local emission
     * window, never the phone's acquisition deadline or the route revision. */
    @Synchronized private fun refreshWatchProofClock(node: String, snapshot: Snapshot,
        bootStartElapsed: Long = SystemClock.elapsedRealtime()): String? {
        val shared = prefs() ?: return null
        if (watchNode() != node || !watchActivated(snapshot)) return null
        val boot = bootMarker()
        if (shared.getString("watch.boot", "") != boot &&
            !shared.edit().putString("watch.boot", boot).putLong("watch.startElapsed", bootStartElapsed).commit()) return null
        return boot
    }

    @Synchronized internal fun activateWatch(node: String, snapshot: Snapshot): Boolean {
        if (!snapshot.enabled || watchNode() != node || watchSnapshot() != snapshot) return false
        if (watchActivated(snapshot)) {
            refreshWatchProofClock(node, snapshot)
            return false // same ACK does not activate again or reopen the window within this boot
        }
        return prefs()?.edit()?.putLong("watch.active", snapshot.generation)
            ?.putLong("watch.startElapsed", SystemClock.elapsedRealtime())?.putString("watch.boot", bootMarker())?.commit() == true
    }
    internal fun watchPrefers(serial: String): Boolean? = watchSnapshot()?.let { snapshot ->
        watchActivated(snapshot) && snapshot.lanes.keys.any { SensorIdentity.matches(it, serial) }
    }
    internal fun newer(current: Snapshot?, incoming: Snapshot, seen: Long): Boolean =
        incoming.generation > seen || (incoming.generation == seen && current == incoming)
    fun watchApply(node: String, data: ByteArray?): Boolean {
        val incoming = decode(data) ?: return false
        if (!Applic.isWearable || node.isBlank()) return false
        val previous: Snapshot?
        synchronized(this) {
            val shared = prefs() ?: return false
            previous = watchSnapshot()?.takeIf { watchNode() == node }
            val seen = shared.getLong(seenKey(node), 0)
            if (!newer(previous, incoming, seen)) return false
            if (previous != incoming) {
                val pending = shared.getStringSet(pendingKey(node), emptySet()).orEmpty().filter { value ->
                    val id = value.substringBeforeLast('|'); val token = value.substringAfterLast('|').toLongOrNull()
                    incoming.lanes[id] == token
                }.toSet()
                if (!shared.edit().putString("watch.node", node).putString("watch.snapshot", frame(incoming).toString())
                        .putLong(seenKey(node), incoming.generation).putStringSet(pendingKey(node), pending)
                        // Before activation this clock bounds the exact received
                        // route's ACK attempts. Duplicates never reset it.
                        .putString("watch.boot", bootMarker()).putLong("watch.startElapsed", SystemClock.elapsedRealtime())
                        .remove("watch.active").commit()) return false
            }
        }
        val changed = previous != incoming
        val removed = if (changed) (previous?.lanes?.keys ?: setOfNotNull(WearSensorClaim.legacyTargetIfDirect())) - incoming.lanes.keys else emptySet()
        if (changed) WearSensorClaim.stopLegacyMonitorForSet()
        if (changed && !incoming.enabled) {
            // OFF does not wait for acknowledgement; cancel every Direct lane now.
            SensorOwnershipRuntime.onDirectRouteChangedSet(removed)
            AutoSensorSwitch.keepWatchRadioArmed("direct route set off")
            UiRefreshBus.requestStatusRefresh()
        }
        val refresh = parse(data)?.optString("refresh")?.takeIf { it.length in 1..64 }
        sendWatchAck(node, incoming, removed, refresh)
        retryReturns(node)
        return true
    }
    internal fun watchAckFrame(node: String, incoming: Snapshot, refresh: String?): ByteArray? {
        if (watchNode() != node || watchSnapshot() != incoming) return null
        val samples = if (refresh != null && watchActivated(incoming)) incoming.lanes.keys.mapNotNull { id ->
            SensorOwnershipRuntime.freshLocalReadingSample(id)?.let { id to it }
        }.toMap() else emptyMap()
        return ack(incoming, refresh, samples)
    }

    @Synchronized private fun watchAckRemaining(node: String, snapshot: Snapshot): Long {
        val shared = prefs() ?: return 0L
        if (watchNode() != node || watchSnapshot() != snapshot || !snapshot.enabled ||
            watchActivated(snapshot) || shared.getString("watch.boot", "") != bootMarker()) return 0L
        val start = shared.getLong("watch.startElapsed", -1L)
        val now = SystemClock.elapsedRealtime()
        // An uncertain ACK might already have started the phone's shortest
        // acquisition budget. Never keep trying beyond that existing bound.
        val budget = minOf(DirectAcquisitionBudget.ACK_MS, DirectAcquisitionBudget.MIN_MS)
        return if (DirectAcquisitionBudget.validElapsed(start, now, budget)) budget - (now - start) else 0L
    }

    internal suspend fun deliverWatchAck(node: String, incoming: Snapshot, refresh: String?,
        send: (ByteArray) -> Boolean?, wait: suspend (Long) -> Unit): Boolean {
        while (true) {
            val reply = watchAckFrame(node, incoming, refresh) ?: return false
            val pending = incoming.enabled && !watchActivated(incoming)
            if (pending && watchAckRemaining(node, incoming) == 0L) return false
            // A transport timeout is uncertain delivery. Reuse this exact ACK;
            // the phone may already have released collection after receiving it.
            if (send(reply) ?: return false)
                return watchNode() == node && watchSnapshot() == incoming &&
                    (!pending || watchActivated(incoming) || watchAckRemaining(node, incoming) > 0L)
            if (!pending) return false
            val remaining = watchAckRemaining(node, incoming)
            if (remaining == 0L) return false
            wait(minOf(5_000L, remaining))
        }
    }

    @Synchronized internal fun activateDeliveredWatchAck(node: String, snapshot: Snapshot): Boolean {
        // The native slot might not run until after the last send's deadline.
        if (!watchActivated(snapshot) && watchAckRemaining(node, snapshot) == 0L) return false
        return activateWatch(node, snapshot)
    }

    private fun sendWatchAck(node: String, incoming: Snapshot, removed: Set<String> = emptySet(), refresh: String? = null) {
        val key = (node to incoming.generation).takeIf { incoming.enabled && !watchActivated(incoming) }
        if (key != null && !watchAckRetries.add(key)) return
        MessageSender.scope.launch(Dispatchers.IO) {
            try {
                if (!deliverWatchAck(node, incoming, refresh,
                        send = { MessageSender.getMessageSender()?.sendDirectSetReply(node, it) },
                        wait = { delay(it) }) || !incoming.enabled) return@launch
                MessageReceiver.runNativeOp("activate global Direct set") {
                    // The native slot is serialized with route messages. A later
                    // OFF/replacement supersedes this exact pending activation.
                    if (activateDeliveredWatchAck(node, incoming)) {
                        SensorOwnershipRuntime.onDirectRouteChangedSet(removed)
                        AutoSensorSwitch.keepWatchRadioArmed("direct route set")
                        UiRefreshBus.requestStatusRefresh()
                    }
                }
            } finally { key?.let { watchAckRetries.remove(it) } }
        }
    }
    fun returnWatch(serial: String): Boolean {
        val node = watchNode() ?: return false
        val snapshot = watchSnapshot() ?: return false
        val id = snapshot.lanes.keys.firstOrNull { SensorIdentity.matches(it, serial) } ?: return false
        val token = snapshot.lanes.getValue(id)
        val shared = prefs() ?: return false
        val pending = shared.getStringSet(pendingKey(node), emptySet()).orEmpty() + "$id|$token"
        if (!shared.edit().putStringSet(pendingKey(node), pending).commit()) return false
        retryReturns(node)
        return true
    }
    private fun retryReturns(node: String) {
        if (!returnRetries.add(node)) return
        MessageSender.scope.launch(Dispatchers.IO) {
            try {
                while (watchNode() == node && MessageSender.getMessageSender()?.nodes?.any { it.id == node } == true) {
                    val pending = prefs()?.getStringSet(pendingKey(node), emptySet()).orEmpty()
                    if (pending.isEmpty()) break
                    pending.forEach { value ->
                        val token = value.substringAfterLast('|').toLongOrNull() ?: return@forEach
                        val id = value.substringBeforeLast('|')
                        MessageSender.getMessageSender()?.sendDirectSetReply(node, returnWire(Return(id, token)))
                    }
                    delay(RETRY_MS)
                }
            } finally { returnRetries.remove(node) }
        }
    }
    fun clearWatchForLegacy(node: String) {
        if (watchNode() != node || WearProtocol.directSetCapability(node) != false) return
        val removed = watchSnapshot()?.lanes?.keys.orEmpty()
        prefs()?.edit()?.remove("watch.snapshot")?.remove("watch.node")?.remove("watch.active")?.remove(pendingKey(node))?.commit()
        SensorOwnershipRuntime.onDirectRouteChangedSet(removed)
    }
}

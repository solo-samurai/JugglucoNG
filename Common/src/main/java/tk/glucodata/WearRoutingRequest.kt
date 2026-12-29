package tk.glucodata

import android.content.Context
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.launch

/**
 * What the user asked each watch to do, as opposed to what the watch has since
 * proved it is doing. A local legacy revision fences migration to the
 * complete modern set; only the modern set has wire acknowledgements.
 */
object WearRoutingRequest {
    private const val PREFS = "wear_routing_request"
    private const val KEY_DIRECT = "direct."
    private const val KEY_ENTER = "enter."
    private const val KEY_SENSOR = "sensor."
    private const val KEY_GENERATION = "legacy.epoch."
    private const val KEY_COMMAND_DIRECT = "legacy.direct."
    private const val KEY_COMMAND_SENSOR = "legacy.sensor."
    private const val KEY_RETIRED_TEST = "legacy.retired_test."
    private val lastHandshakeSendMs = ConcurrentHashMap<String, Long>()

    private fun prefs() = Applic.app?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    data class DirectSensorRoute(val nodeId: String, val legacyStop: Boolean = true)

    /** Local comparison token, never serialized onto the legacy wire. */
    internal data class LegacyIntent(val generation: Long, val direct: Boolean, val serial: String?)

    @JvmStatic fun directRequested(nodeId: String): Boolean = WearDirectSet.enabled(nodeId) ?: (prefs()?.getBoolean(KEY_DIRECT + nodeId, false) ?: false)
    @JvmStatic fun enterRequested(nodeId: String): Boolean = prefs()?.getBoolean(KEY_ENTER + nodeId, false) ?: false

    /** Null identifies a pre-set/legacy route, not a modern OFF tombstone. */
    @JvmStatic fun modernDirectRequested(nodeId: String): Boolean? = WearDirectSet.enabled(nodeId)

    /** Match the Compose switch's intent; an unconfigured legacy native host
     * still has no editable direct mode. Native stream flags are not Direct. */
    @JvmStatic fun legacyDialogDirectMode(nodeId: String, nativeMode: Int): Int {
        modernDirectRequested(nodeId)?.let { return if (it) 1 else 0 }
        if (nativeMode < 0) return nativeMode
        val remote = WearSensorClaimStatus.remoteState(nodeId)
        val checked = directRequested(nodeId) || if (remote == null) nativeMode > 0 else remote != WearSensorClaimState.PHONE_OWNS
        return if (checked) 1 else 0
    }
    @JvmStatic fun assignedSensor(nodeId: String): String? = assignedSensors(nodeId).firstOrNull()
    internal fun assignedSensors(nodeId: String): Set<String> = WearDirectSet.assigned(nodeId) ?:
        setOfNotNull(prefs()?.getString(KEY_SENSOR + nodeId, null) ?: SensorIdentity.resolveMainSensor())
    internal fun effectiveAssignedSensors(nodeId: String): Set<String> = WearDirectSet.effectiveAssigned(nodeId) ?: assignedSensors(nodeId)
    /** Both set commit and legacy record serialize on this object. */
    internal fun assignedElsewhere(nodeId: String, serial: String): Boolean = directNodes().any { node ->
        node != nodeId && assignedSensors(node).any { SensorIdentity.matches(it, serial) }
    }
    internal fun recordEnterOnly(nodeId: String, enter: Boolean) { prefs()?.edit()?.putBoolean(KEY_ENTER + nodeId, enter)?.apply() }
    internal fun legacyAssignedIfDirect(nodeId: String): String? = if (prefs()?.getBoolean(KEY_DIRECT + nodeId, false) == true)
        prefs()?.getString(KEY_SENSOR + nodeId, null) ?: SensorIdentity.resolveMainSensor() else null
    internal fun directNodes(): Set<String> = prefs()?.all.orEmpty().filter { (key, value) -> key.startsWith(KEY_DIRECT) && value == true }
        .keys.map { it.removePrefix(KEY_DIRECT) }.toSet() + WearDirectSet.phoneNodes().filter { WearDirectSet.enabled(it) == true }

    /** Retire only positively identified intermediate test assignments before
     * transport/driver startup. Public release prefs contained none of these
     * keys. The new local fencing keys are deliberately distinct. */
    @JvmStatic @Synchronized
    fun retireIntermediateRoutes(): Set<String> {
        if (Applic.isWearable) return emptySet()
        val shared = prefs() ?: return emptySet()
        val oldPrefixes = listOf("route.generation.", "route.direct.", "route.sensor.", "route.ack.")
        val nodes = shared.all.keys.mapNotNull { key ->
            oldPrefixes.firstOrNull { key.startsWith(it) }?.let { key.removePrefix(it) }
        }.filter { it.isNotBlank() }.toSet()
        if (nodes.isEmpty()) return emptySet()
        val returned = mutableSetOf<String>()
        val retired = mutableSetOf<String>()
        val editor = shared.edit()
        for (node in nodes) {
            oldPrefixes.forEach { editor.remove(it + node) }
            val oldEpoch = shared.getLong("route.generation.$node", 0L)
            if (oldEpoch <= 0L) continue
            val direct = shared.getBoolean(KEY_DIRECT + node, false)
            val recorded = shared.getString("route.sensor.$node", null)
            val selected = shared.getString(KEY_SENSOR + node, null)
            val oldDirect = shared.getBoolean("route.direct.$node", false)
            // A released build can have changed the old boolean/selection after
            // a downgrade. Never retire an unrelated current release route.
            val tainted = direct && oldDirect && SensorIdentity.isUsableSensorId(recorded) &&
                SensorIdentity.matches(recorded, selected)
            if (!tainted && direct) continue
            val modern = WearDirectSet.phoneIntent(node)
            // A positively identified canceled test assignment can also have
            // a native ON waiting for delivery. It retires without any radio change.
            if (!direct && !oldDirect && shared.contains("route.direct.$node") && selected.isNullOrBlank())
                editor.putBoolean(KEY_RETIRED_TEST + node, true)
            if (tainted) {
                if (modern == null) {
                    returned.add(SensorIdentity.canonicalSensorId(recorded) ?: recorded!!)
                    retired.add(node)
                }
                editor.putBoolean(KEY_DIRECT + node, false).remove(KEY_SENSOR + node)
                    .putBoolean(KEY_RETIRED_TEST + node, true)
            }
            // A modern snapshot, including OFF, is still authoritative. A
            // retired old peer otherwise gets a local legacy OFF on reconnect.
            if (modern == null) {
                editor.putLong(KEY_GENERATION + node, WearRouteProtocol.nextGeneration(
                    maxOf(oldEpoch, shared.getLong(KEY_GENERATION + node, 0L)), System.currentTimeMillis()))
                    .putBoolean(KEY_COMMAND_DIRECT + node, false).remove(KEY_COMMAND_SENSOR + node)
            }
        }
        if (!editor.commit()) {
            Log.w("WearRoutingRequest", "could not persist retirement of intermediate route prefs")
            return emptySet()
        }
        retired.forEach(WearDirectSetup::cancel)
        return returned.filterNot { serial -> directNodes().any { node ->
            assignedSensors(node).any { SensorIdentity.matches(it, serial) }
        } }.toSet()
    }

    /** Migration: an old build persisted the route but no revision. Preserve it and give it an ID. */
    @Synchronized
    internal fun currentLegacyIntent(nodeId: String): LegacyIntent? {
        if (WearDirectSet.phoneIntent(nodeId) != null) return null
        val shared = prefs() ?: return null
        val generation = shared.getLong(KEY_GENERATION + nodeId, 0L)
        val direct = directRequested(nodeId)
        val target = if (direct) assignedSensor(nodeId)?.let(SensorIdentity::canonicalSensorId) else shared.getString(KEY_COMMAND_SENSOR + nodeId, null)
        if (direct && !SensorIdentity.isUsableSensorId(target)) return null
        if (generation <= 0L && !direct) return null
        val storedDirect = shared.getBoolean(KEY_COMMAND_DIRECT + nodeId, false)
        val storedTarget = shared.getString(KEY_COMMAND_SENSOR + nodeId, null)
        if (generation > 0L && storedDirect == direct && (!direct || storedTarget == target)) {
            return LegacyIntent(generation, direct, storedTarget)
        }
        // Also notices a preference changed by a downgraded legacy phone; do not
        // reuse the old command revision for a new desired state.
        return writeRoute(nodeId, direct, enterRequested(nodeId), target, generation)
    }

    /** Record intent before transmitting; a peer can reply before the send Task completes. */
    @Synchronized
    internal fun record(nodeId: String, direct: Boolean, enter: Boolean, sensorId: String? = null): LegacyIntent? {
        WearDirectSetup.cancel(nodeId)
        val shared = prefs() ?: return null
        val old = currentLegacyIntent(nodeId)
        val target = if (direct) SensorIdentity.canonicalSensorId(sensorId ?: assignedSensor(nodeId)) else old?.serial ?: sensorId
        if (direct && (!SensorIdentity.isUsableSensorId(target) || assignedElsewhere(nodeId, target!!))) return null
        if (old == null && !direct) {
            shared.edit().putBoolean(KEY_DIRECT + nodeId, false).putBoolean(KEY_ENTER + nodeId, enter).remove(KEY_SENSOR + nodeId).apply()
            return null
        }
        if (old != null && old.direct == direct && (!direct || old.serial == target)) {
            shared.edit().putBoolean(KEY_ENTER + nodeId, enter).apply()
            return old
        }
        return writeRoute(nodeId, direct, enter, target, old?.generation ?: shared.getLong(KEY_GENERATION + nodeId, 0L))
    }

    private fun writeRoute(nodeId: String, direct: Boolean, enter: Boolean, target: String?, previous: Long): LegacyIntent? {
        val shared = prefs() ?: return null
        val generation = WearRouteProtocol.nextGeneration(previous, System.currentTimeMillis())
        val editor = shared.edit().putBoolean(KEY_DIRECT + nodeId, direct).putBoolean(KEY_ENTER + nodeId, enter)
            .putLong(KEY_GENERATION + nodeId, generation).putBoolean(KEY_COMMAND_DIRECT + nodeId, direct)
            .putString(KEY_COMMAND_SENSOR + nodeId, target)
        if (direct) editor.putString(KEY_SENSOR + nodeId, target) else editor.remove(KEY_SENSOR + nodeId)
        // Keep the local migration fence across process restarts.
        return if (editor.commit()) LegacyIntent(generation, direct, target) else null
    }

    /**
     * Both settings UIs and the native legacy control use this transaction.
     * Persist the authoritative route before sending any netinfo or command.
     * The injected operations keep BLE/transport outside the persistence test.
     */
    internal fun applyPreparedRoute(
        nodeId: String,
        direct: Boolean,
        enter: Boolean,
        setupTarget: String?,
        forceSend: Boolean = false,
        mayApply: () -> Boolean = { true },
        sendNetInfo: () -> Unit,
        sendRoute: (LegacyIntent) -> Boolean,
        onChanged: (Boolean, String?) -> Unit,
    ): Boolean {
        val (changed, target, command) = synchronized(this) {
            if (!mayApply()) return false
            val wasDirect = directRequested(nodeId)
            val previousTarget = assignedSensor(nodeId)
            val target = if (direct) setupTarget ?: if (wasDirect) previousTarget else SensorIdentity.resolveMainSensor() else previousTarget
            val changed = direct != wasDirect || (direct && !SensorIdentity.matches(target, previousTarget))
            val command = record(nodeId, direct, enter, target) ?: if (forceSend && !direct) stopLegacyIntent(nodeId) else null
            if ((changed || forceSend) && command == null) return false
            Triple(changed, target, command)
        }
        sendNetInfo()
        val delivered = if ((changed || forceSend) && command != null) sendRoute(command) else true
        if (changed || (forceSend && !direct)) onChanged(direct, target)
        return delivered
    }

    internal fun applyRouting(
        sender: MessageSender, nodeId: String, netInfo: ByteArray, direct: Boolean,
        enter: Boolean, setupTarget: String?, forceSend: Boolean = false,
        mayApply: () -> Boolean = { true },
    ): Boolean = runCatching {
        applyPreparedRoute(nodeId, direct, enter, setupTarget, forceSend, mayApply,
            sendNetInfo = { sender.sendnetinfo(nodeId, netInfo) },
            sendRoute = { sender.sendLegacyDirectRoute(nodeId, it.direct) },
            onChanged = { onWatch, sensor ->
                if (onWatch) SensorOwnershipRuntime.onDirectRouteChanged()
                else {
                    SensorOwnershipRuntime.requestPhoneOwnership(sensor)
                    // Only re-arm a stopped radio, never restart an unrelated
                    // currently reading lane for this sensor's Return.
                    if (!Natives.getusebluetooth() || SensorBluetooth.blueone?.bluetoothStarted != true) {
                        (MainActivity.thisone ?: Applic.app)?.let { Applic.setbluetooth(it, true) }
                    }
                }
            },
        )
    }.getOrDefault(false)

    internal fun legacySingleTarget(eligible: List<String>, requested: String?): String? =
        eligible.singleOrNull()?.takeIf { requested == null || SensorIdentity.matches(it, requested) }

    /** All explicit Direct entry points wait for setup application receipts
     * when supported. A global pending preference authorizes no ownership until
     * every selected setup and the complete route ACK succeed. OFF cancels the
     * exact pending action; a late receipt cannot start an obsolete route. */
    internal fun applySetupAndRoute(
        sender: MessageSender, nodeId: String, direct: Boolean, enter: Boolean,
        setupTarget: String? = null, forceSend: Boolean = false,
        mayApply: () -> Boolean = { true }, onSetupRejected: ((String) -> Unit)? = null, netInfo: () -> ByteArray?,
    ): Boolean {
        if (Applic.isWearable || !MessageSender.outgoingAllowed()) return false
        val setCapability = if (!direct && WearDirectSet.phoneIntent(nodeId) != null) true else WearDirectSet.negotiate(nodeId)
        if (setCapability == true) return WearDirectSet.apply(sender, nodeId, direct, enter, mayApply, netInfo,
            onSetupRejected = onSetupRejected)
        if (setCapability == null && direct) return false
        // The older wire names one target only. Never silently turn a global
        // multi-sensor request into a partial route; a single eligible sensor
        // can still use the bounded legacy path.
        WearDirectSet.dropForLegacy(nodeId)
        val request = synchronized(this) {
            if (!mayApply()) return false
            if (direct) {
                val target = legacySingleTarget(WearDirectSet.eligibleLanes(), setupTarget) ?: return false
                WearDirectSetup.begin(nodeId, target) ?: return false
            } else {
                WearDirectSetup.cancel(nodeId)
                null
            }
        }
        try {
            if (request != null) {
                val context = Applic.app ?: return false
                val payload = ManagedSensorHandoff.forSelectedSensor(context, request.ticket.sensor)
                if (!WearDirectSetup.awaitApplication(sender, request, payload)) return false
            }
            val info = netInfo() ?: return false
            return applyRouting(sender, nodeId, info, direct, enter, request?.ticket?.sensor,
                forceSend = forceSend,
                mayApply = { mayApply() && (request == null || WearDirectSetup.current(request)) })
        } finally { request?.let(WearDirectSetup::finish) }
    }

    /** Amounts do not change who reads sensors. In particular do not cancel
     * an outstanding Direct setup just because the other radio group changed. */
    @JvmStatic
    fun applyLegacyEnterOnly(nodeId: String, galaxy: Boolean, enter: Boolean) {
        if (Applic.isWearable || !MessageSender.outgoingAllowed()) return
        val sender = MessageSender.getMessageSender() ?: return
        recordEnterOnly(nodeId, enter)
        MessageSender.scope.launch {
            if (!MessageSender.outgoingAllowed() || enterRequested(nodeId) != enter) return@launch
            runCatching {
                val info = Natives.getmynetinfo(nodeId, true, -1, galaxy, if (enter) 1 else -1)
                if (enterRequested(nodeId) == enter) info?.let { sender.sendnetinfo(nodeId, it) }
            }.onFailure { Log.stack("WearRoutingRequest", "legacy amounts", it) }
        }
    }

    private val legacyRequestSequence = java.util.concurrent.atomic.AtomicLong()
    private val latestLegacyRequest = ConcurrentHashMap<String, Long>()

    /** The old dialog closes on OK. Keep provisioning/transport off its UI thread
     * and ensure a superseded, slow setup cannot publish a later ON command. */
    @JvmStatic
    fun applyLegacySettings(nodeId: String, galaxy: Boolean, direct: Boolean, enter: Boolean) {
        if (Applic.isWearable || !MessageSender.outgoingAllowed()) return
        val sender = MessageSender.getMessageSender() ?: return
        val token = synchronized(this) {
            WearDirectSetup.cancel(nodeId)
            legacyRequestSequence.incrementAndGet().also { latestLegacyRequest[nodeId] = it }
        }
        MessageSender.scope.launch {
            try {
                applySetupAndRoute(sender, nodeId, direct, enter, forceSend = true,
                    mayApply = { latestLegacyRequest[nodeId] == token },
                    netInfo = { Natives.getmynetinfo(nodeId, true, -1, galaxy, if (enter) 1 else -1) })
            } catch (th: Throwable) {
                Log.stack("WearRoutingRequest", "legacy route", th)
            } finally { latestLegacyRequest.remove(nodeId, token) }
        }
    }

    /** An unversioned native ON retry from a retired test assignment must
     * not create a new Direct request. Re-enable it intentionally on the phone.
     * Ordinary released peers retain their behavior. A duplicate old ON must
     * also be consumed while a deliberate newer ON is in progress, rather
     * than racing a subsequent OFF. */
    internal fun ignoresRetiredNativeOn(nodeId: String, direct: Boolean): Boolean = direct &&
        prefs()?.getBoolean(KEY_RETIRED_TEST + nodeId, false) == true

    /** A delayed native netinfo claim from an old retired test must not undo
     * the phone return by changing its global radio flag. Preserve the current
     * flag, without forcing a deliberately disabled radio back on. */
    internal fun preserveRetiredTestRadio(nodeId: String): Boolean =
        ignoresRetiredNativeOn(nodeId, true) && !directRequested(nodeId)

    /** Retain the Java/JNI entry ABI used by native setBlueWatch. */
    @JvmStatic
    fun applyNativeLegacyRouting(nodeId: String, netInfo: ByteArray?, direct: Boolean): Boolean {
        if (Applic.isWearable || netInfo == null) return false
        // Success consumes the obsolete native retry without starting acquisition.
        if (ignoresRetiredNativeOn(nodeId, direct)) return true
        if (!MessageSender.outgoingAllowed()) return false
        val sender = MessageSender.getMessageSender() ?: return false
        return runCatching {
            applySetupAndRoute(sender, nodeId, direct, enterRequested(nodeId), forceSend = true, netInfo = { netInfo })
        }.getOrDefault(false)
    }

    /** Released watches cannot acknowledge. Repeat only on discovery, never in a retry loop. */
    internal fun sendLegacyCurrent(nodeId: String) {
        if (Applic.isWearable || !MessageSender.outgoingAllowed()) return
        val current = currentLegacyIntent(nodeId) ?: return
        MessageSender.scope.launch {
            if (!MessageSender.outgoingAllowed() || currentLegacyIntent(nodeId) != current) return@launch
            MessageSender.getMessageSender()?.sendLegacyDirectRoute(nodeId, current.direct)
        }
    }

    internal fun onPeerAvailable(nodeId: String, reconnected: Boolean = false) {
        val supported = WearProtocol.directSetCapability(nodeId) ?: return
        if (supported && (WearDirectSet.phoneIntent(nodeId) != null || legacyAssignedIfDirect(nodeId) != null)) {
            WearDirectSet.onPeerAvailable(nodeId); return
        }
        if (!supported) WearDirectSet.dropForLegacy(nodeId)
        if (!reconnected) return
        val now = System.currentTimeMillis()
        val previous = lastHandshakeSendMs.put(nodeId, now)
        if (previous != null && now - previous in 0 until 5_000L) return
        sendLegacyCurrent(nodeId)
    }

    /** Persist the local OFF intent even when no legacy assignment was recorded. */
    @Synchronized
    internal fun stopLegacyIntent(nodeId: String): LegacyIntent? {
        WearDirectSetup.cancel(nodeId)
        val current = currentLegacyIntent(nodeId)
        if (current != null) return if (current.direct) record(nodeId, false, enterRequested(nodeId), current.serial) else current
        return writeRoute(nodeId, false, enterRequested(nodeId), null, prefs()?.getLong(KEY_GENERATION + nodeId, 0L) ?: 0L)
    }

    /** Revoke every direct route for [serial]; leave a durable OFF tombstone. */
    @JvmStatic @Synchronized fun revokeSensor(serial: String): List<DirectSensorRoute> {
        WearDirectSetup.cancelSensor(serial)
        val setRoutes = WearDirectSet.phoneNodes().filter { WearDirectSet.returnGlobalForSensor(it, serial) }.map { DirectSensorRoute(it, false) }
        return setRoutes + revokeMatching { assigned -> SensorIdentity.matches(assigned, serial) }
    }
    @JvmStatic @Synchronized fun revokeAllDirectSensors(): List<DirectSensorRoute> {
        WearDirectSetup.cancelAll()
        val setRoutes = WearDirectSet.phoneNodes().filter { WearDirectSet.enabled(it) == true }.map { node ->
            WearDirectSet.stopPayload(node); DirectSensorRoute(node)
        }
        return setRoutes + revokeMatching { true }
    }

    @Synchronized
    private fun revokeMatching(matches: (String) -> Boolean): List<DirectSensorRoute> {
        val shared = prefs() ?: return emptyList()
        val routes = shared.all.entries.asSequence().filter { (key, value) -> key.startsWith(KEY_DIRECT) && value == true }
            .mapNotNull { (key, _) ->
                val nodeId = key.removePrefix(KEY_DIRECT).takeIf { it.isNotBlank() } ?: return@mapNotNull null
                if (WearDirectSet.phoneIntent(nodeId) != null) return@mapNotNull null
                val assigned = assignedSensor(nodeId) ?: ""
                if (!matches(assigned)) return@mapNotNull null
                DirectSensorRoute(nodeId)
            }.toList()
        return routes.filter { route -> record(route.nodeId, false, enterRequested(route.nodeId), assignedSensor(route.nodeId))?.direct == false }
    }

    /** Defaults invalidate the current assignment but must never erase its generation. */
    @JvmStatic @Synchronized fun clear(nodeId: String) {
        if (WearDirectSet.phoneIntent(nodeId) != null) WearDirectSet.stopPayload(nodeId)
        else record(nodeId, false, false, assignedSensor(nodeId))
        prefs()?.edit()?.remove(KEY_ENTER + nodeId)?.apply()
    }
}

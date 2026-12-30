package tk.glucodata

import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/** The watch's saved calibrations across a Libre 3's move to its new record, with the phone's clock set back. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class,
    shadows = [NativeMirrorCalibrationInputs::class])
@ConscryptMode(ConscryptMode.Mode.OFF)
class SyncedWearCalibrationReplacementTests {
    private val legacy = "E07A-XX0D1234ABC"
    private val serial = "0D1234ABC"
    private val other = "E07A-XX0D9999ABC"
    private val prefs get() =
        RuntimeEnvironment.getApplication().getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
    private val watch = SyncedWearCalibrationProvider
    private val phoneA = "source-phone-A"
    private val phoneB = "source-phone-B"
    private fun updateExact(payload: WearCalibrationPayload, node: String = phoneA) = watch.update(payload, node)
    private fun exportExact(sensorId: String, node: String? = phoneA) = watch.exportMirrorProfile(sensorId, node)


    @Before
    fun setUp() {
        Applic.app = RuntimeEnvironment.getApplication() as Applic
        SensorIdentity.invalidateCaches()
        prefs.edit().clear().commit()
        restart()
    }

    @After
    fun tearDown() {
        prefs.edit().clear().commit()
        restart()
    }

    /** A new watch process: only what was saved is left. */
    private fun restart() {
        val type = SyncedWearCalibrationProvider::class.java
        (type.getDeclaredField("payloads").apply { isAccessible = true }.get(watch) as MutableMap<*, *>).clear()
        type.getDeclaredField("restored").apply { isAccessible = true }.setBoolean(watch, false)
    }

    private fun payload(sensorId: String, revision: Long, vararg anchors: Double, hideInitial: Boolean = false) =
        WearCalibrationPayload(
            sensorId = sensorId,
            revision = revision,
            valuesPrecalibrated = false,
            hideInitialWhenCalibrated = hideInitial,
            auto = WearCalibrationMode(anchors),
            raw = WearCalibrationMode(DoubleArray(0)),
        )

    private fun anchors(sensorId: String) = watch.getActiveCalibrationAnchors(sensorId, false).toList()

    private fun profile(sensorId: String, revision: Long, empty: Boolean = false): String =
        org.json.JSONObject().put("version", 2).put("units", "mmol/L")
            .put("sensorId", sensorId).put("revision", revision).put("createdAt", revision)
            .put("autoEnabled", true).put("rawEnabled", false)
            .put("calibrations", org.json.JSONArray().apply {
                if (!empty) put(org.json.JSONObject().put("timestamp", 1).put("sensorId", sensorId)
                    .put("sensorValue", 5.2).put("sensorValueRaw", 5.3).put("sensorValueStock", 5.1)
                    .put("userValue", 5.5).put("isEnabled", false).put("isRawMode", false))
            }).toString(2)

    @Test
    fun exactProfilesSurviveRestartAndExplicitDeletionWithoutBorrowingOtherSensors() {
        val firstJson = profile(serial, 100)
        val otherJson = profile(other, 900)
        val first = payload(serial, 500, 100.0, 120.0, 1.0).copy(mirrorProfileJson = firstJson)
        assertTrue(updateExact(first))
        assertTrue(updateExact(payload(other, 501).copy(mirrorProfileJson = otherJson)))
        // Repeated display-only copy of the exact accepted wire event cannot erase it.
        assertFalse(updateExact(first.copy(mirrorProfileJson = null)))
        restart()
        assertEquals(firstJson, exportExact(serial))
        assertEquals(otherJson, exportExact(other))
        assertEquals(listOf(100.0, 120.0, 1.0), anchors(serial))
        assertNull(exportExact("unrelated"))
        assertFalse(updateExact(first.copy(revision = 499, mirrorProfileJson = profile(serial, 99))))
        val deleted = profile(serial, 101, empty = true)
        assertTrue(updateExact(payload(serial, 502).copy(mirrorProfileJson = deleted)))
        restart()
        assertEquals(deleted, exportExact(serial))
        assertEquals(otherJson, exportExact(other))
        assertTrue(watch.mirrorProfileSensorIds(phoneA).any { SensorIdentity.matches(it, serial) })
        assertFalse(watch.hasActiveCalibration(false, serial))
    }

    @Test
    fun aNewLegacyPayloadOrForeignProfileCannotExportOldCalibration() {
        val first = payload(serial, 500).copy(mirrorProfileJson = profile(serial, 100))
        updateExact(first)
        updateExact(payload(serial, 501).copy(mirrorProfileJson = profile(other, 101)))
        restart()
        assertNull(exportExact(serial))
        updateExact(payload(serial, 502).copy(mirrorProfileJson = profile(serial, 102)))
        // Simulate an older app updating only its v4 cache during downgrade.
        val key = prefs.all.keys.single { it.startsWith("wear_synced_calibration_v1.") }
        prefs.edit().putString(key, android.util.Base64.encodeToString(
            WearCalibrationPayload.encode(payload(serial, 503)), android.util.Base64.NO_WRAP,
        )).commit()
        restart()
        assertNull(exportExact(serial))
        assertFalse(watch.hasActiveCalibration(false, serial))
    }

    @Test
    fun newerWireRevisionDoesNotMakeAnOlderProfileAuthoritative() {
        val accepted = profile(serial, 100)
        val stale = profile(serial, 99)
        updateExact(payload(serial, 500).copy(mirrorProfileJson = accepted))
        // Simulate upgrading from the previous bound-sidecar cache, which did
        // not yet have a separate semantic revision record.
        prefs.edit().remove(prefs.all.keys.single { it.startsWith("wear_synced_clone_profile_watermark_v1.") }).commit()
        restart()
        assertEquals(accepted, exportExact(serial))
        assertTrue(updateExact(payload(serial, 501).copy(mirrorProfileJson = stale)))
        assertNull(exportExact(serial))
        assertFalse(updateExact(payload(serial, 502).copy(mirrorProfileJson = stale)))
        assertNull(exportExact(serial))
        restart()
        assertFalse(updateExact(payload(serial, 503).copy(mirrorProfileJson = stale)))
        assertNull(exportExact(serial))
        // Equal genuine duplicate may re-authorize its matching wire payload.
        assertTrue(updateExact(payload(serial, 504).copy(mirrorProfileJson = accepted)))
        assertEquals(accepted, exportExact(serial))
        assertFalse(updateExact(payload(serial, 504).copy(mirrorProfileJson = accepted)))
        // A divergent profile with the same semantic revision would be
        // ignored by an existing Clone follower's strictly-newer import.
        assertTrue(updateExact(payload(serial, 505).copy(mirrorProfileJson = profile(serial, 100, empty = true))))
        restart()
        assertNull(exportExact(serial))
        assertFalse(updateExact(payload(serial, 506).copy(mirrorProfileJson = profile(serial, 100, empty = true))))
        assertNull(exportExact(serial))
        // Explicit deletion is a genuinely newer semantic revision and must
        // keep its floor even after a legacy/display-only copy clears export.
        val deleted = profile(serial, 101, empty = true)
        assertTrue(updateExact(payload(serial, 507).copy(mirrorProfileJson = deleted)))
        watch.update(payload(serial, 508))
        restart()
        assertNull(exportExact(serial))
        assertFalse(updateExact(payload(serial, 509).copy(mirrorProfileJson = accepted)))
        assertNull(exportExact(serial))
        assertTrue(updateExact(payload(serial, 510).copy(mirrorProfileJson = deleted)))
        assertEquals(deleted, exportExact(serial))
    }

    @Test
    fun newCompanionCannotResetTheForwardedSemanticRevision() {
        val accepted = profile(serial, 100)
        updateExact(payload(serial, 500).copy(mirrorProfileJson = accepted))
        updateExact(payload(serial, 501).copy(mirrorProfileJson = profile(serial, 99)))
        assertNull(exportExact(serial))
        restart()
        // The new phone's earlier display clock may be accepted, but every
        // old follower would reject the older calibration revision.
        assertFalse(updateExact(payload(serial, 20, 100.0, 110.0, 1.0)
            .copy(mirrorProfileJson = profile(serial, 10)), phoneB))
        assertEquals(listOf(100.0, 110.0, 1.0), anchors(serial))
        assertNull(exportExact(serial, phoneA))
        assertNull(exportExact(serial, phoneB))
        restart()
        assertFalse(updateExact(payload(serial, 19, 100.0, 90.0, 1.0)
            .copy(mirrorProfileJson = profile(serial, 9)), phoneB))
        assertEquals(listOf(100.0, 110.0, 1.0), anchors(serial))
        assertFalse(updateExact(payload(serial, 21).copy(mirrorProfileJson = profile(serial, 100, empty = true)), phoneB))
        assertNull(exportExact(serial, phoneB))
        restart()
        assertTrue(updateExact(payload(serial, 22).copy(mirrorProfileJson = accepted), phoneB))
        assertEquals(accepted, exportExact(serial, phoneB))
        assertTrue(updateExact(payload(serial, 23).copy(mirrorProfileJson = profile(serial, 101)), phoneB))
        restart()
        assertEquals(profile(serial, 101), exportExact(serial, phoneB))
    }

    @Test
    fun replacingAnAliasCannotResetTheSharedCloneCalibrationRevision() {
        val first = profile(legacy, 100)
        assertTrue(updateExact(payload(legacy, 500).copy(mirrorProfileJson = first)))
        updateExact(payload(serial, 20).copy(mirrorProfileJson = profile(serial, 10)), phoneB)
        assertNull(exportExact(serial, phoneB))
        assertNull(exportExact(serial, phoneA))
        restart()
        assertFalse(updateExact(payload(serial, 21).copy(mirrorProfileJson = profile(serial, 11)), phoneB))
        assertNull(exportExact(serial, phoneB))
        val next = profile(serial, 101)
        assertTrue(updateExact(payload(serial, 22).copy(mirrorProfileJson = next), phoneB))
        assertEquals(next, exportExact(serial, phoneB))
    }

    @Test
    fun equivalentLibre3AliasesKeepSharingAtSameRevisionAcrossRestart() {
        val history = profile(legacy, 100)
        val current = profile(serial, 100)
        assertTrue(updateExact(payload(legacy, 500).copy(mirrorProfileJson = history)))
        restart()
        assertTrue(updateExact(payload(serial, 501).copy(mirrorProfileJson = current)))
        assertEquals(current, exportExact(serial))
        restart()
        assertEquals(current, exportExact(serial))

        // A genuinely different profile at the same revision must still fail
        // closed, and a later identical profile can restore sharing.
        val changed = org.json.JSONObject(history).apply {
            getJSONArray("calibrations").getJSONObject(0).put("userValue", 6.0)
        }.toString(2)
        updateExact(payload(legacy, 502).copy(mirrorProfileJson = changed))
        assertNull(exportExact(serial))
        restart()
        assertTrue(updateExact(payload(serial, 503).copy(mirrorProfileJson = current)))
        assertEquals(current, exportExact(serial))
        updateExact(payload(legacy, 504).copy(mirrorProfileJson = profile(legacy, 99)))
        assertNull(exportExact(serial))
        restart()
        assertTrue(updateExact(payload(serial, 505).copy(mirrorProfileJson = current)))
        assertEquals(current, exportExact(serial))
    }

    @Test
    fun legacyExactAliasDigestMigratesWithoutLoweringRevision() {
        val old = profile(legacy, 100)
        val current = profile(serial, 100)
        assertTrue(updateExact(payload(legacy, 500).copy(mirrorProfileJson = old)))
        val watermarkKey = prefs.all.keys.single { it.startsWith("wear_synced_clone_profile_watermark_v1.") }
        val oldDigest = android.util.Base64.encodeToString(java.security.MessageDigest.getInstance("SHA-256")
            .digest(old.toByteArray(Charsets.UTF_8)), android.util.Base64.NO_WRAP)
        prefs.edit().putString(watermarkKey, "100:$oldDigest:$phoneA").commit()
        restart()
        assertTrue(updateExact(payload(serial, 501).copy(mirrorProfileJson = current)))
        assertEquals(current, exportExact(serial))
        restart()
        assertEquals(current, exportExact(serial))

        // An older draft can also have serialized the historical alias in
        // display units rather than the current canonical mg/dL.
        val next = profile(legacy, 101)
        val canonical = org.json.JSONObject(profile(serial, 101)).apply {
            put("units", "mg/dL")
            val row = getJSONArray("calibrations").getJSONObject(0)
            for (field in listOf("sensorValue", "sensorValueRaw", "sensorValueStock", "userValue")) {
                row.put(field, (row.getDouble(field).toFloat() * 18.0182f).toDouble())
            }
        }.toString(2)
        assertTrue(updateExact(payload(legacy, 502).copy(mirrorProfileJson = next)))
        restart()
        assertTrue(updateExact(payload(serial, 503).copy(mirrorProfileJson = canonical)))
        assertEquals(canonical, exportExact(serial))
    }

    @Test
    fun profileUnitChangeKeepsEquivalentPhysicalRowsAndEmptyRevision() {
        fun mgdl(json: String): String {
            val root = org.json.JSONObject(json)
            root.put("units", "mg/dL")
            val rows = root.getJSONArray("calibrations")
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                for (field in listOf("sensorValue", "sensorValueRaw", "sensorValueStock", "userValue")) {
                    row.put(field, (row.getDouble(field).toFloat() * 18.0182f).toDouble())
                }
            }
            return root.toString(2)
        }
        val original = profile(serial, 100)
        val converted = mgdl(original)
        assertTrue(updateExact(payload(serial, 500).copy(mirrorProfileJson = original)))
        // Old draft watermark was the hash of the unnormalized JSON.
        val watermarkKey = prefs.all.keys.single { it.startsWith("wear_synced_clone_profile_watermark_v1.") }
        val oldDigest = android.util.Base64.encodeToString(java.security.MessageDigest.getInstance("SHA-256")
            .digest(original.toByteArray(Charsets.UTF_8)), android.util.Base64.NO_WRAP)
        prefs.edit().putString(watermarkKey, "100:$oldDigest:$phoneA").commit()
        restart()
        assertTrue(updateExact(payload(serial, 501).copy(mirrorProfileJson = converted)))
        assertEquals(converted, exportExact(serial))
        restart()
        assertTrue(updateExact(payload(serial, 502).copy(mirrorProfileJson = original)))
        assertEquals(original, exportExact(serial))
        assertTrue(updateExact(payload(serial, 503).copy(mirrorProfileJson = converted)))
        val divergent = org.json.JSONObject(converted).apply {
            getJSONArray("calibrations").getJSONObject(0).put("userValue", 123.0)
        }.toString(2)
        assertTrue(updateExact(payload(serial, 504).copy(mirrorProfileJson = divergent)))
        assertNull(exportExact(serial))
        restart()
        assertFalse(updateExact(payload(serial, 505).copy(mirrorProfileJson = divergent)))
        assertTrue(updateExact(payload(serial, 506).copy(mirrorProfileJson = converted)))
        val empty = profile(serial, 101, empty = true)
        assertTrue(updateExact(payload(serial, 507).copy(mirrorProfileJson = empty)))
        restart()
        assertTrue(updateExact(payload(serial, 508).copy(mirrorProfileJson = mgdl(empty))))
        assertTrue(updateExact(payload(serial, 509).copy(mirrorProfileJson = empty)))
        assertEquals(empty, exportExact(serial))
    }

    @Test
    fun integratedSettingWithoutAnAppliedCalibrationIsSafeButActualCorrectedRowsAreNot() {
        val emptyJson = profile(serial, 100, empty = true)
        updateExact(payload(serial, 500).copy(mirrorProfileJson = emptyJson, autoIntegratedByDriver = true))
        assertEquals(emptyJson, exportExact(serial))
        updateExact(payload(serial, 501, 100.0, 120.0, 1.0).copy(
            mirrorProfileJson = profile(serial, 101), autoIntegratedByDriver = true,
        ))
        assertNull(exportExact(serial))
        val manualJson = profile(serial, 102)
        updateExact(payload(serial, 502, 100.0, 120.0, 1.0).copy(mirrorProfileJson = manualJson))
        assertEquals(manualJson, exportExact(serial))
        updateExact(payload(serial, 503, 100.0, 120.0, 1.0).copy(
            mirrorProfileJson = manualJson, overwriteSensorValues = true,
        ))
        assertNull(exportExact(serial))
    }

    @Test
    fun exactProfileCannotFollowAChangedOrUnknownCompanion() {
        val firstJson = profile(serial, 100)
        val first = payload(serial, 500, 100.0, 120.0, 1.0).copy(mirrorProfileJson = firstJson)
        assertTrue(updateExact(first))
        assertEquals(firstJson, exportExact(serial))
        assertNull(exportExact(serial, phoneB))
        assertNull(exportExact(serial, null))
        restart()
        assertEquals(firstJson, exportExact(serial))
        assertNull(exportExact(serial, phoneB))
        assertTrue(watch.mirrorProfileSensorIds(phoneB).isEmpty())
        // The new phone may use a lower wire clock, but the semantic floor
        // must advance (or exactly match the last accepted profile).
        val replacement = profile(serial, 101)
        assertTrue(updateExact(payload(serial, 20, 100.0, 110.0, 1.0)
            .copy(mirrorProfileJson = replacement), phoneB))
        assertFalse(updateExact(payload(serial, 19).copy(mirrorProfileJson = profile(serial, 9)), phoneB))
        assertNull(exportExact(serial))
        assertEquals(replacement, exportExact(serial, phoneB))
        restart()
        assertNull(exportExact(serial))
        assertEquals(replacement, exportExact(serial, phoneB))
        assertEquals(listOf(100.0, 110.0, 1.0), anchors(serial))
    }

    @Test
    fun legacyDraftBoundProfileMigratesRevisionButNotReadOnlyAuthority() {
        val accepted = profile(serial, 100)
        val first = payload(serial, 500, 100.0, 120.0, 1.0).copy(mirrorProfileJson = accepted)
        assertTrue(updateExact(first))
        // Simulate the prior draft with valid node and exact-payload digest,
        // but no semantic watermark or read-only capability proof.
        val keys = prefs.all.keys
        prefs.edit()
            .remove(keys.single { it.startsWith("wear_synced_clone_profile_readonly_v2.") })
            .remove(keys.single { it.startsWith("wear_synced_clone_profile_watermark_v1.") })
            .commit()
        restart()
        assertNull(exportExact(serial))
        assertTrue(watch.mirrorProfileSensorIds(phoneA).isEmpty())
        assertEquals(listOf(100.0, 120.0, 1.0), anchors(serial))
        assertFalse(updateExact(first.copy(revision = 501, mirrorProfileJson = profile(serial, 99))))
        restart()
        assertFalse(updateExact(first.copy(revision = 502, mirrorProfileJson = profile(serial, 99))))
        assertNull(exportExact(serial))
        assertTrue(updateExact(first.copy(revision = 503)))
        restart()
        assertEquals(accepted, exportExact(serial))
    }

    @Test
    fun onlyKnownNonDexcomSourceKindMayAttestReadOnlyProfile() {
        val unknown = SensorSourceResolver.SENSOR_KIND_UNKNOWN
        val libre = SensorSourceResolver.SENSOR_KIND_LIBRE2
        val dexcom = SensorSourceResolver.SENSOR_KIND_DEXCOM
        val ican = SensorSourceResolver.SENSOR_KIND_ICAN
        assertTrue(WearSync2.allowsReadOnlyCloneProfile(libre, ican))
        assertTrue(WearSync2.allowsReadOnlyCloneProfile(libre, libre))
        assertFalse(WearSync2.allowsReadOnlyCloneProfile(dexcom, dexcom))
        assertFalse(WearSync2.allowsReadOnlyCloneProfile(dexcom, libre))
        assertFalse(WearSync2.allowsReadOnlyCloneProfile(libre, dexcom))
        assertFalse(WearSync2.allowsReadOnlyCloneProfile(null, ican))
        assertFalse(WearSync2.allowsReadOnlyCloneProfile(unknown, ican))
        assertFalse(WearSync2.allowsReadOnlyCloneProfile(libre, unknown))
    }

    @Test
    fun boundOldDraftCanCompareCanonicalNewProfileWithoutExportingOldJson() {
        val oldJson = profile(serial, 100)
        val old = payload(serial, 500, 100.0, 120.0, 1.0).copy(mirrorProfileJson = oldJson)
        assertTrue(updateExact(old))
        val keys = prefs.all.keys
        prefs.edit()
            .remove(keys.single { it.startsWith("wear_synced_clone_profile_readonly_v2.") })
            .commit()
        restart()
        assertNull(exportExact(serial))
        assertTrue(watch.mirrorProfileSensorIds(phoneA).isEmpty())
        val canonical = org.json.JSONObject(oldJson).apply {
            put("units", "mg/dL")
            val row = getJSONArray("calibrations").getJSONObject(0)
            for (field in listOf("sensorValue", "sensorValueRaw", "sensorValueStock", "userValue")) {
                row.put(field, (row.getDouble(field).toFloat() * 18.0182f).toDouble())
            }
        }.toString(2)
        assertTrue(updateExact(old.copy(revision = 501, mirrorProfileJson = canonical)))
        restart()
        assertEquals(canonical, exportExact(serial))
        assertEquals(listOf(100.0, 120.0, 1.0), anchors(serial))
    }

    @Test
    fun oldV5WithoutProvenanceOrRewrittenSidecarCannotAuthorizeExport() {
        val first = payload(serial, 500, 100.0, 120.0, 1.0).copy(mirrorProfileJson = profile(serial, 100))
        assertFalse(watch.update(first)) // unverified source may update display only
        assertEquals(listOf(100.0, 120.0, 1.0), anchors(serial))
        assertNull(exportExact(serial))
        assertTrue(updateExact(first))
        val nodeKey = prefs.all.keys.single { it.startsWith("wear_synced_clone_profile_node_v1.") }
        val profileKey = prefs.all.keys.single { it.startsWith("wear_synced_clone_profile_v1.") }
        val savedBinding = prefs.getString(nodeKey, null)!!
        prefs.edit().remove(nodeKey).commit() // previous v5 build never supplied it
        restart()
        assertNull(exportExact(serial))
        assertEquals(listOf(100.0, 120.0, 1.0), anchors(serial))
        // An older writer changes the exact sidecar but not the existing base
        // payload or source binding. The persisted digest must reject it.
        prefs.edit().putString(nodeKey, savedBinding).putString(profileKey,
            android.util.Base64.encodeToString(WearCalibrationPayload.encode(
                first.copy(mirrorProfileJson = profile(serial, 101))), android.util.Base64.NO_WRAP)).commit()
        restart()
        assertNull(exportExact(serial))
        assertEquals(listOf(100.0, 120.0, 1.0), anchors(serial))
    }

    @Test
    fun selectedPersistedDirectCompanionCanExportWhileStandalone() {
        org.junit.Assume.assumeTrue(Applic.isWearable)
        val routePrefs = Applic.app.getSharedPreferences("wear_direct_set", Context.MODE_PRIVATE)
        val savedNode = routePrefs.getString("watch.node", null)
        val savedSnapshot = routePrefs.getString("watch.snapshot", null)
        fun route(node: String, enabled: Boolean) {
            val bytes = WearDirectSet.encode(WearDirectSet.Snapshot(7L, enabled,
                if (enabled) mapOf(serial to 7L) else emptyMap()))
            routePrefs.edit().putString("watch.node", node).putString("watch.snapshot",
                bytes.copyOfRange(1, bytes.size).toString(Charsets.UTF_8)).commit()
        }
        val sender = MessageSender::class.java.getDeclaredField("messagesender").apply { isAccessible = true }
        val savedSender = sender.get(null)
        try {
            sender.set(null, null) // no discovered peers while standalone
            route(phoneA, true)
            val json = profile(serial, 100)
            assertTrue(updateExact(payload(serial, 500).copy(mirrorProfileJson = json)))
            restart()
            assertEquals(phoneA, HistorySyncAccess.wearCloneCompanion())
            assertEquals(json, watch.exportMirrorProfile(serial))
            // Change the selected Direct route (still no discovery). The old
            // profile did not become the new node's merely by changing routes.
            route(phoneB, true)
            assertNull(watch.exportMirrorProfile(serial))
            val newProfile = profile(serial, 101)
            assertTrue(updateExact(payload(serial, 20).copy(mirrorProfileJson = newProfile), phoneB))
            restart()
            assertEquals(phoneB, watch.lastVerifiedSourceNode())
            // Old OFF tombstone is not an active route; persist the most
            // recently verified source when the new paired phone goes away.
            route(phoneA, false)
            assertEquals(phoneB, HistorySyncAccess.wearCloneCompanion())
            assertEquals(newProfile, watch.exportMirrorProfile(serial))
        } finally {
            val editor = routePrefs.edit()
            if (savedNode == null) editor.remove("watch.node") else editor.putString("watch.node", savedNode)
            if (savedSnapshot == null) editor.remove("watch.snapshot") else editor.putString("watch.snapshot", savedSnapshot)
            editor.commit()
            sender.set(null, savedSender)
        }
    }

    @Test
    fun aLowerRevisionUnderTheNewSerialStillReplacesTheOldRecord() {
        watch.update(payload(legacy, 9_000, 100.0, 120.0, 1.0, hideInitial = true))
        watch.update(payload(other, 9_500, 100.0, 130.0, 1.0))
        assertEquals(listOf(100.0, 120.0, 1.0), anchors(serial))

        watch.update(payload(serial, 10, 100.0, 90.0, 2.0))
        for (process in 1..2) {
            assertEquals(listOf(100.0, 90.0, 2.0), anchors(serial))
            assertEquals(listOf(100.0, 90.0, 2.0), anchors(legacy))
            assertEquals("another sensor keeps its own", listOf(100.0, 130.0, 1.0), anchors(other))
            assertFalse("the old record's settings are gone too", watch.shouldHideInitialWhenCalibrated())
            restart()
        }
    }

    @Test
    fun removingTheLastPointReachesTheWatch() {
        watch.update(payload(legacy, 9_000, 100.0, 120.0, 1.0))
        watch.update(payload(serial, 10))
        for (process in 1..2) {
            assertFalse(watch.hasActiveCalibration(false, serial))
            assertFalse(watch.hasActiveCalibration(false, legacy))
            restart()
        }
    }

    /** Before its records were kept per sensor the watch had one slot; what is in it must not come back. */
    @Test
    fun theOldSingleSlotIsRetiredToo() {
        prefs.edit().putString(
            "wear_synced_calibration_v1",
            android.util.Base64.encodeToString(
                WearCalibrationPayload.encode(payload(legacy, 9_000, 100.0, 120.0, 1.0)), android.util.Base64.NO_WRAP),
        ).putString("wear_synced_calibration_v1.broken", "not base64!").commit()
        assertTrue(watch.hasActiveCalibration(false, serial))

        watch.update(payload(serial, 10))
        restart()
        assertFalse(watch.hasActiveCalibration(false, serial))
    }

    /** The watch caches corrected values by revision, so every accepted payload has to change it. */
    @Test
    fun anAcceptedPayloadChangesTheRevisionBelowAnotherSensorsToo() {
        watch.update(payload(legacy, 9_000, 100.0, 120.0, 1.0))
        watch.update(payload(other, 9_500))
        val before = watch.getRevision()
        watch.update(payload(serial, 10))
        assertTrue(watch.getRevision() != before)
    }
}

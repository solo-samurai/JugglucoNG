package tk.glucodata

/** A watch can relay the exact paired phone profile to Clone followers, not edit it. */
internal object WearCalibrationProfileBridge : CalibrationProfileBridge {
    override fun mirrorProfileSensorIds(): Array<String> = SyncedWearCalibrationProvider.mirrorProfileSensorIds()

    override fun exportProfileForSensorAsJson(sensorId: String): String? =
        SyncedWearCalibrationProvider.exportMirrorProfile(sensorId)

    // Calibration remains phone-authoritative. The regular Clone receiver keeps
    // its strictly-newer import policy; an independent follower cannot overwrite
    // the watch's phone-synced calibration.
    override fun importMirrorProfileFromJson(json: String, overrideSensorId: String?): Boolean = false
}

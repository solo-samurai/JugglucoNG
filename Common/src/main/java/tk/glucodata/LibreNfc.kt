package tk.glucodata

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.NfcV
import android.os.Bundle
import tk.glucodata.drivers.libre3.Libre3ManagedNfc
import tk.glucodata.drivers.ottai.OttaiNfc

object LibreNfc {
    // Keep the existing alias as the preference, including its enabled manifest default
    // and any explicit override from the old "Scanning starts app" checkbox.
    private fun receiver(context: Context) = ComponentName(context, "tk.glucodata.glucodata")

    @JvmStatic
    fun isSupported(context: Context): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_NFC)

    @JvmStatic
    fun globalEnabled(context: Context): Boolean = try {
        context.packageManager.getComponentEnabledSetting(receiver(context)) !=
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
    } catch (error: RuntimeException) {
        Log.stack("LibreNfc", error)
        false
    }

    @JvmStatic
    fun setGlobalEnabled(context: Context, enabled: Boolean) {
        val state = if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        try {
            context.packageManager.setComponentEnabledSetting(receiver(context), state, PackageManager.DONT_KILL_APP)
            MainActivity.refreshNfcReader()
        } catch (error: RuntimeException) {
            Log.stack("LibreNfc", error)
        }
    }

    @JvmStatic
    fun readerFlags(libre: Boolean, ottai: Boolean, pen: Boolean): Int {
        var flags = 0
        if (libre || ottai) flags = flags or NfcAdapter.FLAG_READER_NFC_V
        if (pen || ottai) flags = flags or NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B
        return if (flags == 0) 0 else flags or NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK
    }

    // Legacy Libre 1/2 share a reader. Exclude malformed tags before treating
    // a negative Libre 3 classification as a candidate for that reader.
    @JvmStatic
    fun accepts(tag: Tag, setup: Boolean, global: Boolean): Boolean {
        val uid = tag.id ?: return false
        if (uid.size != 8 || NfcV::class.java.name !in tag.techList) return false
        return setup || (global && !Libre3ManagedNfc.isLibre3Tag(tag))
    }
}

/** Android filters NFC-V by technology only. Check the UID before opening the dashboard. */
class SensorTagReceiverActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            if (intent.action != NfcAdapter.ACTION_TECH_DISCOVERED ||
                intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
            val tag = intent.getParcelableExtra<Tag>(NfcAdapter.EXTRA_TAG) ?: return
            if (OttaiNfc.dumpMode || LibreNfc.accepts(tag, setup = false, global = LibreNfc.globalEnabled(this))) {
                startActivity(Intent(this, MainActivity::class.java).apply {
                    action = NfcAdapter.ACTION_TECH_DISCOVERED
                    putExtra(NfcAdapter.EXTRA_TAG, tag)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            }
        } catch (error: RuntimeException) {
            Log.stack("SensorTagReceiver", error)
        } finally {
            finish()
        }
    }
}

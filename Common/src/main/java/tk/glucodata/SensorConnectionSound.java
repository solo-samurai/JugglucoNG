package tk.glucodata;

import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.SystemClock;

import java.lang.ref.WeakReference;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

/** Optional phone feedback for a local BLE link, independent of speech and glucose alarms. */
public final class SensorConnectionSound {
    private static final String PREFS = "tk.glucodata_preferences";
    private static final String KEY = "voice_sensor_connection_sound";

    public static boolean isEnabled(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, false);
    }

    public static void setEnabled(Context context, boolean enabled) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, enabled).apply();
    }

    // One per driver. A reconnect can reuse the same GATT. Do not retain a closed transport.
    private volatile WeakReference<BluetoothGatt> link;
    private final Executor worker;
    private long disconnectedAt = -1;
    // Keep the player alive until the short clip completes.
    private volatile MediaPlayer player;

    SensorConnectionSound(Executor worker) {
        this.worker = worker;
    }

    synchronized void onStateChange(SuperGattCallback driver, BluetoothGatt gatt, int status, int state) {
        if (Applic.isWearable || gatt == null) return;
        if (state == BluetoothProfile.STATE_DISCONNECTED) {
            if (link != null && link.get() == gatt) {
                disconnectedAt = SystemClock.elapsedRealtime();
                link = null;
            }
            return;
        }
        if (state != BluetoothProfile.STATE_CONNECTED || status != BluetoothGatt.GATT_SUCCESS
                || driver.stop || driver.mBluetoothGatt != gatt || (link != null && link.get() == gatt)) return;

        // Measure the gap since the last live link ended, never since the last chime.
        // Allow two five-minute slots plus slack on intermittent links (Dexcom, CareSens).
        long gapMs = driver.connectsPerReading() ? TimeUnit.MINUTES.toMillis(11) : driver.showtime;
        boolean announce = link == null && (disconnectedAt < 0
                || SystemClock.elapsedRealtime() - disconnectedAt >= gapMs);
        final var connected = new WeakReference<>(gatt);
        link = connected;
        if (!announce) return;
        // Keep preferences and audio setup off the Bluetooth callback thread.
        worker.execute(() -> {
            try {
                if (Applic.app != null && isEnabled(Applic.app) && link == connected
                        && !driver.stop && driver.mBluetoothGatt == gatt) {
                    play(driver, gatt, connected);
                }
            } catch (RuntimeException e) {
                Log.stack("SensorConnectionSound", "Connection tone unavailable", e);
            }
        });
    }

    private void play(SuperGattCallback driver, BluetoothGatt gatt, WeakReference<BluetoothGatt> connected) {
        var attributes = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build();
        var clip = MediaPlayer.create(Applic.app, R.raw.voice_chime, attributes, AudioManager.AUDIO_SESSION_ID_GENERATE);
        if (clip == null) return;
        try {
            // Preparing a player can outlast a short link.
            if (link != connected || driver.stop || driver.mBluetoothGatt != gatt || !isEnabled(Applic.app)) {
                clip.release();
                return;
            }
            player = clip;
            clip.setOnCompletionListener(this::release);
            clip.setOnErrorListener((mp, what, extra) -> {
                release(mp);
                return true;
            });
            clip.start();
        } catch (RuntimeException e) {
            release(clip);
            throw e;
        }
    }

    private void release(MediaPlayer clip) {
        if (player == clip) player = null;
        clip.release();
    }
}

package tk.glucodata;

import static android.bluetooth.BluetoothProfile.STATE_CONNECTED;
import static android.bluetooth.BluetoothProfile.STATE_DISCONNECTED;
import static org.junit.Assert.*;

import android.bluetooth.BluetoothGatt;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowMediaPlayer;
import org.robolectric.shadows.ShadowSystemClock;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 32, application = AccuGattCallbackTests.TestApp.class,
        shadows = {AccuGattCallbackTests.NativeStub.class, AccuGattCallbackTests.Radio.class})
public class SensorConnectionSoundTests {
    private final ArrayDeque<Runnable> pending = new ArrayDeque<>();
    private final SensorConnectionSound sound = new SensorConnectionSound(pending::add);
    private final List<ShadowMediaPlayer> players = new ArrayList<>();
    private SuperGattCallback driver;
    private BluetoothGatt gatt;

    @Before public void setup() {
        Applic.app = (Applic) RuntimeEnvironment.getApplication();
        ShadowMediaPlayer.setMediaInfoProvider(source -> new ShadowMediaPlayer.MediaInfo(660, 0));
        ShadowMediaPlayer.setCreateListener((mp, shadow) -> players.add(shadow));
        driver = new SuperGattCallback("SYNTHETIC", 1L, 0) {};
        driver.mBluetoothGatt = gatt = Shadow.newInstanceOf(BluetoothGatt.class);
    }

    private void drain() {
        while (!pending.isEmpty()) pending.remove().run();
    }

    private void connect() {
        sound.onStateChange(driver, gatt, 0, STATE_CONNECTED);
        drain();
    }

    private void reconnectAfter(Duration gap, boolean replaceGatt) {
        sound.onStateChange(driver, gatt, 19, STATE_DISCONNECTED);
        ShadowSystemClock.advanceBy(gap);
        if (replaceGatt) driver.mBluetoothGatt = gatt = Shadow.newInstanceOf(BluetoothGatt.class);
        connect();
    }

    private void assertChimes(int count) {
        assertEquals(Applic.isWearable ? 0 : count, players.size());
        for (var player : players) assertEquals(R.raw.voice_chime, player.getSourceResId());
    }

    @Test public void offByDefaultAndOnlyLongDisconnectsRearmTheChime() {
        assertFalse(SensorConnectionSound.isEnabled(Applic.app));
        connect();
        assertChimes(0);
        SensorConnectionSound.setEnabled(Applic.app, true);
        reconnectAfter(Duration.ofMillis(driver.showtime), false);
        assertChimes(1);
        connect();
        ShadowSystemClock.advanceBy(Duration.ofHours(2));
        reconnectAfter(Duration.ofSeconds(2), true);
        assertChimes(1);
        reconnectAfter(Duration.ofMillis(driver.showtime), true);
        assertChimes(2);
    }

    @Test public void dexcomFiveMinuteSlotsStayQuietEvenWithReplacementGattsAndOneMissedSlot() {
        driver = new DexGattCallback("SYNTHETIC", 1L);
        driver.mBluetoothGatt = gatt;
        SensorConnectionSound.setEnabled(Applic.app, true);
        connect();
        assertChimes(1);
        for (int i = 0; i < 6; i++) reconnectAfter(Duration.ofMinutes(5), true);
        reconnectAfter(Duration.ofMinutes(10), true);
        assertChimes(1);
        reconnectAfter(Duration.ofMinutes(15), true);
        assertChimes(2);
        if (!Applic.isWearable) {
            var player = players.get(1);
            assertEquals(ShadowMediaPlayer.State.STARTED, player.getState());
            player.invokeCompletionListener();
            assertEquals(ShadowMediaPlayer.State.END, player.getState());
        }
    }

    @Test public void failedStoppedReplacedAndDisconnectedLinksStaySilent() {
        SensorConnectionSound.setEnabled(Applic.app, true);
        sound.onStateChange(driver, gatt, 133, STATE_CONNECTED);
        driver.stop = true;
        sound.onStateChange(driver, gatt, 0, STATE_CONNECTED);
        driver.stop = false;
        assertTrue(pending.isEmpty());
        sound.onStateChange(driver, gatt, 0, STATE_CONNECTED);
        var replacement = Shadow.newInstanceOf(BluetoothGatt.class);
        driver.mBluetoothGatt = replacement;
        drain();
        sound.onStateChange(driver, gatt, 0, STATE_CONNECTED);
        assertTrue(pending.isEmpty());
        sound.onStateChange(driver, replacement, 0, STATE_CONNECTED);
        sound.onStateChange(driver, replacement, 0, STATE_DISCONNECTED);
        drain();
        assertChimes(0);
    }
}

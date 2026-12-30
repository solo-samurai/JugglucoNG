package tk.glucodata;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Intent;
import android.os.Looper;

import tk.glucodata.ui.DisplayValues;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class WatchdripForceReplyTests {

    @Test
    public void dispatchForcedUpdate_runsOffMainThread() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        CountDownLatch latch = new CountDownLatch(1);
        AtomicBoolean ranOnMainThread = new AtomicBoolean(true);
        try {
            watchdrip.dispatchForcedUpdate(executor, "com.example.watchdrip", null, () -> {
                ranOnMainThread.set(Looper.myLooper() == Looper.getMainLooper());
                latch.countDown();
            });
            assertTrue("Timed out waiting for background reply", latch.await(5, TimeUnit.SECONDS));
            assertFalse("Reply must run off the main thread so IOB snapshot can compute fresh", ranOnMainThread.get());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void dispatchForcedUpdate_swallowsRejectionAndWorkExceptions() {
        watchdrip.dispatchForcedUpdate(
                command -> {
                    throw new RejectedExecutionException("full");
                },
                "com.example.watchdrip",
                null,
                () -> {
                });

        AtomicBoolean ran = new AtomicBoolean(false);
        watchdrip.dispatchForcedUpdate(
                Runnable::run,
                "com.example.watchdrip",
                null,
                () -> {
                    ran.set(true);
                    throw new IllegalStateException("boom");
                });
        assertTrue(ran.get());
    }

    @Test
    public void onReceive_ignoresNullOrEmptyIntent() {
        watchdrip receiver = new watchdrip();
        receiver.onReceive(RuntimeEnvironment.getApplication(), null);
        receiver.onReceive(RuntimeEnvironment.getApplication(), new Intent());
    }

    @Test
    public void snapshotMgdl_usesSnapshotUnitRatherThanGlobalApplicUnit() {
        int previousUnit = Applic.unit;
        try {
            // Snapshot captured in mmol/L while Applic.unit has already switched to mg/dL.
            Applic.unit = 2;
            CurrentDisplaySource.Snapshot mmolSnapshot = new CurrentDisplaySource.Snapshot(
                    1_760_000_000_000L,
                    0.0f,
                    "SENSOR",
                    0,
                    0,
                    0,
                    "test",
                    6.0f,
                    6.0f,
                    6.0f,
                    108,
                    true,
                    new DisplayValues(6.0f, null, null, "6.0", null, null, "6.0"));
            assertEquals(6.0 * 18.0182, watchdrip.snapshotMgdl(mmolSnapshot), 0.001);

            // Snapshot captured in mg/dL while Applic.unit has already switched to mmol/L.
            Applic.unit = 1;
            CurrentDisplaySource.Snapshot mgdlSnapshot = new CurrentDisplaySource.Snapshot(
                    1_760_000_000_000L,
                    0.0f,
                    "SENSOR",
                    0,
                    0,
                    0,
                    "test",
                    108.0f,
                    108.0f,
                    108.0f,
                    108,
                    false,
                    new DisplayValues(108.0f, null, null, "108", null, null, "108"));
            assertEquals(108.0, watchdrip.snapshotMgdl(mgdlSnapshot), 0.001);
        } finally {
            Applic.unit = previousUnit;
        }
    }
}

package tk.glucodata;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Intent;
import android.os.Bundle;

import com.eveningoutpost.dexdrip.services.broadcastservice.models.Settings;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.lang.reflect.Field;
import java.util.Locale;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class WearIntIobTests {

    @Test
    public void mksendglucoseintent_includesFormattedPredictIobAndTimestamp() {
        long readingTime = 1_760_000_000_000L;
        long now = readingTime + 5_000L;

        Intent intent = WearInt.mksendglucoseintent(
                new Settings(),
                120.0,
                0.2f,
                "Flat",
                0,
                readingTime,
                now,
                new float[]{1.256f, 0.90f, 18.0f});

        Bundle extras = intent.getExtras();
        assertNotNull(extras);
        assertEquals("{}", extras.getString("pumpJSON"));
        assertEquals("1.26", extras.getString(WearInt.EXTRA_PREDICT_IOB));
        assertEquals(now, extras.getLong(WearInt.EXTRA_PREDICT_IOB_TIMESTAMP));
    }

    @Test
    public void mksendglucoseintent_usesUsDecimalSeparatorRegardlessOfDeviceLocale() {
        Locale previous = Locale.getDefault();
        try {
            for (Locale locale : new Locale[]{
                    Locale.GERMANY,
                    Locale.forLanguageTag("ru-RU"),
                    Locale.forLanguageTag("ar-EG")
            }) {
                Locale.setDefault(locale);
                Intent intent = WearInt.mksendglucoseintent(
                        new Settings(),
                        115.0,
                        0.0f,
                        "Flat",
                        0,
                        1_760_000_000_000L,
                        1_760_000_001_000L,
                        new float[]{2.35f});

                Bundle extras = intent.getExtras();
                assertNotNull(extras);
                assertEquals("Locale " + locale, "2.35", extras.getString(WearInt.EXTRA_PREDICT_IOB));
            }
        } finally {
            Locale.setDefault(previous);
        }
    }

    @Test
    public void mksendglucoseintent_formatsZeroNegativeZeroAndNegativeIob() {
        assertEquals("0.00", WearInt.formatPredictIob(0.0f));
        assertEquals("0.00", WearInt.formatPredictIob(-0.0f));
        assertEquals("0.00", WearInt.formatPredictIob(-0.001f));
        assertEquals("-0.45", WearInt.formatPredictIob(-0.45f));

        Bundle zeroExtras = new Bundle();
        WearInt.putPredictIobExtras(zeroExtras, new float[]{0.0f}, 1_760_000_001_000L);
        assertEquals("0.00", zeroExtras.getString(WearInt.EXTRA_PREDICT_IOB));
        assertEquals(1_760_000_001_000L, zeroExtras.getLong(WearInt.EXTRA_PREDICT_IOB_TIMESTAMP));
    }

    @Test
    public void mksendglucoseintent_omitsPredictIobWhenSnapshotMissingOrNonFinite() {
        float[][] absentSnapshots = new float[][]{
                null,
                new float[0],
                new float[]{Float.NaN, 1.0f, 10.0f},
                new float[]{Float.POSITIVE_INFINITY},
                new float[]{Float.NEGATIVE_INFINITY}
        };

        for (float[] snapshot : absentSnapshots) {
            Intent intent = WearInt.mksendglucoseintent(
                    new Settings(),
                    110.0,
                    0.0f,
                    "Flat",
                    0,
                    1_760_000_000_000L,
                    1_760_000_001_000L,
                    snapshot);

            Bundle extras = intent.getExtras();
            assertNotNull(extras);
            assertFalse(extras.containsKey(WearInt.EXTRA_PREDICT_IOB));
            assertFalse(extras.containsKey(WearInt.EXTRA_PREDICT_IOB_TIMESTAMP));
        }
    }

    @Test
    public void mksendglucoseintent_readsJournalIobAccessBridge() throws Exception {
        Field bridgeField = JournalSnapshotAccess.class.getDeclaredField("bridge");
        bridgeField.setAccessible(true);
        Object previousBridge = bridgeField.get(JournalSnapshotAccess.INSTANCE);
        try {
            JournalSnapshotAccess.register(new JournalSnapshotBridge() {
                @Override
                public String snapshotJson(long timeMillis) {
                    return "";
                }

                @Override
                public int importFromJsonForSource(String raw, String sourcePrefix) {
                    return 0;
                }

                @Override
                public float[] broadcastIobSnapshot(long timeMillis) {
                    return new float[]{3.40f, 2.10f, 0.0f};
                }

                @Override
                public void invalidateBroadcastIobCache() {
                }

                @Override
                public float[] nightscoutUploadIobSnapshot(long timeMillis) {
                    return null;
                }

                @Override
                public String cloneIobSnapshotJson(long timeMillis) {
                    return "";
                }

                @Override
                public boolean importCloneIobSnapshot(String raw) {
                    return false;
                }

                @Override
                public String cloneJournalSnapshotJson(long timeMillis) {
                    return "";
                }

                @Override
                public boolean importCloneJournalSnapshot(String raw, int transportCode) {
                    return false;
                }
            });

            long before = System.currentTimeMillis();
            Intent intent = WearInt.mksendglucoseintent(
                    new Settings(),
                    130.0,
                    -0.4f,
                    "Flat",
                    0,
                    before - 1_000L);
            long after = System.currentTimeMillis();

            Bundle extras = intent.getExtras();
            assertNotNull(extras);
            assertEquals("3.40", extras.getString(WearInt.EXTRA_PREDICT_IOB));
            long stamped = extras.getLong(WearInt.EXTRA_PREDICT_IOB_TIMESTAMP);
            assertTrue("Expected timestamp in [" + before + ", " + after + "], got " + stamped,
                    stamped >= before && stamped <= after);
        } finally {
            bridgeField.set(JournalSnapshotAccess.INSTANCE, previousBridge);
        }
    }
}

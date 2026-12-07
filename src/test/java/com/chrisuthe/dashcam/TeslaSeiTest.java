package com.chrisuthe.dashcam;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads our SEI back the way github.com/teslamotors/dashcam does (dashcam-mp4.js and
 * sei_extractor.py, ported below), so a change that would hide the data from TeslaCam
 * viewers fails here.
 */
public class TeslaSeiTest {
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    // Minneapolis, heading east-north-east at 65 mph.
    private static final double LAT = 44.977753, LON = -93.265015;
    private static final float MPS = 29.0576f, HEADING = 72.5f;

    @Test
    public void metadataCarriesEveryField() {
        Map<Integer, Object> f = decode(TeslaSei.metadata(TeslaSei.GEAR_REVERSE, MPS, LAT, LON, HEADING));
        assertEquals(1L, f.get(1));
        assertEquals(2L, f.get(2));
        assertEquals(MPS, (float) f.get(4), 0f);
        assertEquals(LAT, (double) f.get(11), 0);
        assertEquals(LON, (double) f.get(12), 0);
        assertEquals(HEADING, (double) f.get(13), 1e-6);
    }

    @Test
    public void unknownsAndDefaultsAreLeftOut() {
        Map<Integer, Object> f = decode(TeslaSei.metadata(TeslaSei.GEAR_PARK, Float.NaN, LAT, LON, Float.NaN));
        assertFalse(f.containsKey(2));
        assertFalse(f.containsKey(4));
        assertFalse(f.containsKey(13));
        assertEquals(LAT, (double) f.get(11), 0);
    }

    @Test
    public void parkedJitterIsZeroSpeed() {
        assertFalse(decode(TeslaSei.metadata(TeslaSei.GEAR_DRIVE, 0.3f, LAT, LON, Float.NaN)).containsKey(4));
        assertEquals(0.6f, (float) decode(TeslaSei.metadata(TeslaSei.GEAR_DRIVE, 0.6f, LAT, LON, Float.NaN)).get(4), 0);
    }

    @Test
    public void nalIsTheSeiTeslasReadersLookFor() {
        byte[] meta = TeslaSei.metadata(TeslaSei.GEAR_DRIVE, MPS, LAT, LON, HEADING);
        byte[] nal = TeslaSei.nal(meta);
        assertEquals(6, nal[0] & 0x1F);
        assertEquals(5, nal[1]);
        assertEquals(16 + meta.length, nal[2] & 0xFF);
        assertArrayEquals(meta, teslaJsDecode(nal));
        assertArrayEquals(meta, teslaPyDecode(nal));
    }

    @Test
    public void zerosInTheDataAreEscaped() {
        // 0.0 is eight zero bytes, which unescaped would hold a start code.
        byte[] meta = TeslaSei.metadata(TeslaSei.GEAR_DRIVE, MPS, 0.0, 0.0, 0f);
        byte[] nal = TeslaSei.nal(meta);
        for (int i = 1; i + 2 < nal.length; i++) {
            assertFalse("start code at " + i, nal[i] == 0 && nal[i + 1] == 0 && (nal[i + 2] & 0xFF) <= 3
                && nal[i + 2] != 3);
        }
        assertTrue(nal.length > meta.length + 19);
        assertArrayEquals(meta, teslaJsDecode(nal));
        assertArrayEquals(meta, teslaPyDecode(nal));
    }

    @Test
    public void everyFieldFitsInOneSizeByte() {
        byte[] meta = TeslaSei.metadata(TeslaSei.GEAR_REVERSE, 99f, -89.9, -179.9, 359f);
        assertTrue(TeslaSei.nal(meta)[2] > 0);
    }

    @Test
    public void fixAgeDecidesWhetherItCounts() {
        GpsFix f = new GpsFix(LAT, LON, MPS, HEADING, 10_000);
        assertSame(f, GpsFix.within(f, 13_000, 3000));
        assertNull(GpsFix.within(f, 13_001, 3000));
        assertNull("from the future", GpsFix.within(f, 9_000, 3000));
        assertNull(GpsFix.within(null, 13_000, 3000));
    }

    @Test
    public void framesWithoutAFixCarryNothing() {
        assertNull(new DriveData(() -> null, () -> false).nalForFrame());
    }

    @Test
    public void framesShareTheNalUntilTheFixOrGearChanges() {
        GpsFix[] fix = {new GpsFix(LAT, LON, MPS, HEADING, 1)};
        boolean[] reverse = {false};
        DriveData d = new DriveData(() -> fix[0], () -> reverse[0]);
        byte[] first = d.nalForFrame();
        assertSame(first, d.nalForFrame());
        assertEquals(1L, decode(teslaJsDecode(first)).get(2));

        reverse[0] = true;
        byte[] backing = d.nalForFrame();
        assertEquals(2L, decode(teslaJsDecode(backing)).get(2));

        fix[0] = new GpsFix(LAT + 0.001, LON, 1f, 180f, 2);
        byte[] moved = d.nalForFrame();
        assertEquals(LAT + 0.001, (double) decode(teslaJsDecode(moved)).get(11), 0);
    }

    @Test
    public void finishedClipCarriesDataAheadOfEveryFrame() throws IOException {
        File src = new File(folder.getRoot(), "rec.mp4");
        File dest = new File(folder.getRoot(), "clip.mp4");
        FragmentedMp4Writer w = new FragmentedMp4Writer(src, false, 720, 480, 8, 9,
            TestMp4.annexB(new byte[]{0x67, 0x64, 0x0A, (byte) 0xBB, 0x11}, new byte[]{0x68, (byte) 0xCE, 0x38, (byte) 0x80}));
        int frames = 90;
        for (int i = 0; i < frames; i++) {
            boolean key = i % 30 == 0;
            // Some frames lack a fix, as when the receiver drops out.
            byte[] sei = i % 10 == 9 ? null
                : TeslaSei.nal(TeslaSei.metadata(TeslaSei.GEAR_DRIVE, i, LAT + i * 1e-5, LON, HEADING));
            w.writeSample(ByteBuffer.wrap(TestMp4.frame(i, key)), i * 1_000_000L / 30, key, sei);
        }
        w.close();
        assertEquals(frames, Mp4Finalizer.finalize(src, dest, 1_796_679_425L));

        List<Map<Integer, Object>> perFrame = teslaParseFrames(Files.readAllBytes(dest.toPath()));
        assertEquals(frames, perFrame.size());
        for (int i = 0; i < frames; i++) {
            Map<Integer, Object> f = perFrame.get(i);
            if (i % 10 == 9) {
                assertNull("frame " + i, f);
                continue;
            }
            assertNotNull("frame " + i, f);
            assertEquals(LAT + i * 1e-5, (double) f.get(11), 0);
            if (i > 0) assertEquals((float) i, (float) f.get(4), 0);
        }
    }

    @Test
    public void h265ClipsAreLeftAlone() throws IOException {
        File src = new File(folder.getRoot(), "hevc.mp4");
        byte[] vps = {0x40, 0x01}, pps = {0x44, 0x01};
        // Long enough for the profile fields the writer copies into hvcC.
        byte[] sps = new byte[20];
        sps[0] = 0x42;
        sps[1] = 0x01;
        for (int i = 2; i < sps.length; i++) sps[i] = (byte) (0x10 + i);
        FragmentedMp4Writer w = new FragmentedMp4Writer(src, true, 1920, 1080, 1, 1, TestMp4.annexB(vps, sps, pps));
        byte[] idr = {0x26, 0x01, 0x11, 0x22};
        w.writeSample(ByteBuffer.wrap(TestMp4.annexB(idr)), 0, true,
            TeslaSei.nal(TeslaSei.metadata(TeslaSei.GEAR_DRIVE, MPS, LAT, LON, HEADING)));
        w.close();
        byte[] data = Files.readAllBytes(src.toPath());
        TestMp4.Box mdat = TestMp4.find(data, "mdat");
        assertEquals(4 + idr.length, mdat.end - mdat.bodyStart);
    }

    // --- Tesla's readers, ported ------------------------------------------------

    /** dashcam-mp4.js parseFrames: walks the first mdat, pairing each slice with the SEI before it. */
    private static List<Map<Integer, Object>> teslaParseFrames(byte[] file) {
        TestMp4.Box mdat = TestMp4.find(file, "mdat");
        List<Map<Integer, Object>> frames = new ArrayList<>();
        Map<Integer, Object> pending = null;
        int cursor = mdat.bodyStart;
        while (cursor + 4 <= mdat.end) {
            int len = TestMp4.u32(file, cursor);
            cursor += 4;
            if (len < 1 || cursor + len > file.length) break;
            int type = file[cursor] & 0x1F;
            byte[] nal = java.util.Arrays.copyOfRange(file, cursor, cursor + len);
            if (type == 6) {
                byte[] m = teslaJsDecode(nal);
                pending = m == null ? null : decode(m);
            } else if (type == 5 || type == 1) {
                frames.add(pending);
                pending = null;
            }
            cursor += len;
        }
        return frames;
    }

    /** dashcam-mp4.js decodeSei, up to the protobuf bytes. */
    private static byte[] teslaJsDecode(byte[] nal) {
        if (nal.length < 4) return null;
        int i = 3;
        while (i < nal.length && nal[i] == 0x42) i++;
        if (i <= 3 || i + 1 >= nal.length || nal[i] != 0x69) return null;
        return strip(java.util.Arrays.copyOfRange(nal, i + 1, nal.length - 1));
    }

    /** sei_extractor.py extract_proto_payload. */
    private static byte[] teslaPyDecode(byte[] nal) {
        for (int i = 3; i < nal.length - 1; i++) {
            if (nal[i] == 0x42) continue;
            if (nal[i] == 0x69) return i > 2 ? strip(java.util.Arrays.copyOfRange(nal, i + 1, nal.length - 1)) : null;
            break;
        }
        return null;
    }

    private static byte[] strip(byte[] data) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int zeros = 0;
        for (byte b : data) {
            if (zeros >= 2 && b == 3) {
                zeros = 0;
                continue;
            }
            out.write(b);
            zeros = b == 0 ? zeros + 1 : 0;
        }
        return out.toByteArray();
    }

    /** Just enough protobuf to read SeiMetadata: field number to Long, Float or Double. */
    private static Map<Integer, Object> decode(byte[] m) {
        Map<Integer, Object> out = new HashMap<>();
        ByteBuffer b = ByteBuffer.wrap(m).order(ByteOrder.LITTLE_ENDIAN);
        while (b.hasRemaining()) {
            long tag = varint(b);
            int field = (int) (tag >>> 3);
            switch ((int) (tag & 7)) {
                case 0: out.put(field, varint(b)); break;
                case 1: out.put(field, b.getDouble()); break;
                case 5: out.put(field, b.getFloat()); break;
                default: throw new AssertionError("wire type " + (tag & 7));
            }
        }
        return out;
    }

    private static long varint(ByteBuffer b) {
        long v = 0;
        for (int shift = 0; ; shift += 7) {
            int x = b.get() & 0xFF;
            v |= (long) (x & 0x7F) << shift;
            if (x < 0x80) return v;
        }
    }
}

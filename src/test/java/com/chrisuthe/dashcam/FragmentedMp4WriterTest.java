package com.chrisuthe.dashcam;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Off-device tests for the hand-rolled fragmented-MP4 muxer. Everything is verified by
 * walking the box structure of the produced file, the same way a demuxer would.
 */
public class FragmentedMp4WriterTest {

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private static final int TIMESCALE = 90000;

    // H.264 High-profile SPS + PPS, as a hardware encoder would emit them.
    private static final byte[] SPS = {(byte) 0x67, 0x64, 0x0A, (byte) 0xBB, 0x11};
    private static final byte[] PPS = {(byte) 0x68, (byte) 0xCE, 0x38, (byte) 0x80};

    // HEVC VPS/SPS/PPS. The SPS carries sub_layers=2, nested_seq=0 in its third byte.
    private static final byte[] VPS = {(byte) 0x40, 0x01};
    private static final byte[] HEVC_SPS = hevcSps();
    private static final byte[] HEVC_PPS = {(byte) 0x44, 0x01};

    private static byte[] hevcSps() {
        byte[] s = new byte[20];
        s[0] = 0x42;
        s[1] = 0x01;
        s[2] = 0x02; // subLayers = ((0x02>>1)&7)+1 = 2, nested = 0
        for (int i = 3; i < s.length; i++) {
            s[i] = (byte) (0x10 + i);
        }
        return s;
    }

    private static byte[] h264Config() {
        return annexB(SPS, PPS);
    }

    private static byte[] hevcConfig() {
        return annexB(VPS, HEVC_SPS, HEVC_PPS);
    }

    /** Concatenates NALs with 4-byte start codes. */
    private static byte[] annexB(byte[]... nals) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] nal : nals) {
            o.write(0);
            o.write(0);
            o.write(0);
            o.write(1);
            o.write(nal, 0, nal.length);
        }
        return o.toByteArray();
    }

    /** One slice NAL of the given payload size, non-zero filler so zero-trimming can't eat it. */
    private static byte[] sliceSample(int nalType, int payloadBytes) {
        byte[] out = new byte[payloadBytes + 1];
        out[0] = (byte) nalType;
        for (int i = 1; i < out.length; i++) {
            out[i] = (byte) (0x30 + (i % 0x40));
        }
        return out;
    }

    private FragmentedMp4Writer writer(File file, boolean hevc, byte[] paramSets) throws IOException {
        return new FragmentedMp4Writer(file, hevc, 1280, 720, 15, 11, paramSets);
    }

    /** Header-only file: constructor writes ftyp+moov, close() adds nothing without samples. */
    private File headerOnly(boolean hevc, byte[] paramSets, String name) throws IOException {
        File f = new File(folder.getRoot(), name);
        FragmentedMp4Writer w = writer(f, hevc, paramSets);
        w.close();
        return f;
    }

    private static byte[] bytes(File file) throws IOException {
        return Files.readAllBytes(file.toPath());
    }

    // ------------------------------------------------------------------
    // Header / moov
    // ------------------------------------------------------------------

    @Test
    public void constructorRejectsParamSetsWithoutSpsOrPps() throws IOException {
        File f = new File(folder.getRoot(), "no-sps.mp4");
        try {
            writer(f, false, annexB(PPS));
            fail("expected IOException for missing SPS");
        } catch (IOException expected) {
            assertTrue(String.valueOf(expected.getMessage()).contains("SPS"));
        }
        File f2 = new File(folder.getRoot(), "no-pps.mp4");
        try {
            writer(f2, false, annexB(SPS));
            fail("expected IOException for missing PPS");
        } catch (IOException expected) {
            assertTrue(String.valueOf(expected.getMessage()).contains("PPS"));
        }
        assertFalse("failed construction must not leave a file behind", f.exists());
        assertFalse(f2.exists());
    }

    @Test
    public void headerIsFtypFollowedByMoov() throws IOException {
        File f = headerOnly(false, h264Config(), "header.mp4");
        List<Box> top = parseBoxes(bytes(f), 0, (int) f.length());
        assertEquals(2, top.size());
        assertEquals("ftyp", top.get(0).type);
        assertEquals("moov", top.get(1).type);
        assertEquals("isom", new String(top.get(0).payload(bytes(f)), 0, 4, StandardCharsets.US_ASCII));
    }

    @Test
    public void moovDescribesSingleVideoTrack() throws IOException {
        File f = headerOnly(false, h264Config(), "moov.mp4");
        byte[] data = bytes(f);
        Box moov = topLevel(data).get(1);

        Box mvhd = moov.child("mvhd");
        assertNotNull(mvhd);
        assertEquals(TIMESCALE, beInt(mvhd.payload(data), 12));

        Box trak = moov.child("trak");
        assertNotNull(trak);
        Box tkhd = trak.child("tkhd");
        assertNotNull(tkhd);
        // tkhd stores width/height as 16.16 fixed point at payload offsets 76/80.
        int width = (beInt(tkhd.payload(data), 76) >> 16) & 0xFFFF;
        int height = (beInt(tkhd.payload(data), 80) >> 16) & 0xFFFF;
        assertEquals(1280 * 15 / 11, width); // SAR-corrected display width
        assertEquals(720, height);

        // mvex/trex enables fragmented playback.
        Box mvex = moov.child("mvex");
        assertNotNull(mvex);
        assertNotNull(mvex.child("trex"));
    }

    @Test
    public void stsdCarriesAvc1WithAvcCAndPasp() throws IOException {
        File f = headerOnly(false, h264Config(), "stsd.mp4");
        byte[] data = bytes(f);
        Box avc1 = stsdEntry(data, topLevel(data).get(1), "avc1");

        // sample entry (78 bytes) then avcC then pasp
        List<Box> kids = parseBoxes(data, avc1.start + 8 + 78, avc1.start + avc1.size);
        assertEquals(2, kids.size());
        assertEquals("avcC", kids.get(0).type);
        assertEquals("pasp", kids.get(1).type);
        byte[] pasp = kids.get(1).payload(data);
        assertEquals(15, beInt(pasp, 0));
        assertEquals(11, beInt(pasp, 4));
    }

    @Test
    public void avcCMatchesH264Description() throws IOException {
        File f = headerOnly(false, h264Config(), "avcc.mp4");
        byte[] data = bytes(f);
        Box avc1 = stsdEntry(data, topLevel(data).get(1), "avc1");
        List<Box> kids = parseBoxes(data, avc1.start + 8 + 78, avc1.start + avc1.size);
        byte[] c = kids.get(0).payload(data);

        assertEquals(1, c[0]); // configurationVersion
        assertArrayEquals(new byte[]{SPS[1], SPS[2], SPS[3]}, Arrays.copyOfRange(c, 1, 4));
        assertEquals((byte) 0xFF, c[4]); // lengthSizeMinusOne = 3
        assertEquals((byte) 0xE1, c[5]); // 1 SPS
        assertEquals(5, beShort(c, 6));
        assertArrayEquals(SPS, Arrays.copyOfRange(c, 8, 13));
        assertEquals(1, c[13]); // 1 PPS
        assertEquals(4, beShort(c, 14));
        assertArrayEquals(PPS, Arrays.copyOfRange(c, 16, 20));
        // High profile (100) appends chroma/bit-depth fields.
        assertEquals((byte) 0xFD, c[20]);
        assertEquals((byte) 0xF8, c[21]);
        assertEquals((byte) 0xF8, c[22]);
        assertEquals(0, c[23]);
    }

    @Test
    public void hevcStsdCarriesHvc1WithHvcC() throws IOException {
        File f = headerOnly(true, hevcConfig(), "hevcc.mp4");
        byte[] data = bytes(f);
        Box hvc1 = stsdEntry(data, topLevel(data).get(1), "hvc1");
        List<Box> kids = parseBoxes(data, hvc1.start + 8 + 78, hvc1.start + hvc1.size);
        assertEquals("hvcC", kids.get(0).type);
        byte[] c = kids.get(0).payload(data);

        assertEquals(1, c[0]);
        // profile_tier_level: SPS bytes 3..14 copied verbatim.
        for (int i = 0; i < 12; i++) {
            assertEquals("hvcC[" + (1 + i) + "] != SPS[" + (3 + i) + "]",
                    HEVC_SPS[3 + i], c[1 + i]);
        }
        assertEquals((byte) 0xF0, c[13]);
        assertEquals(0, c[14]);
        assertEquals((byte) 0xFC, c[15]); // parallelismType unknown
        assertEquals((byte) 0xFD, c[16]); // 4:2:0
        assertEquals((byte) 0xF8, c[17]);
        assertEquals((byte) 0xF8, c[18]);
        assertEquals(0, c[19]);
        assertEquals(0, c[20]);
        assertEquals((2 << 3) | 3, c[21] & 0xFF); // subLayers=2, 4-byte lengths
        assertEquals(3, c[22]); // VPS + SPS + PPS

        // Each NALU array: tag, numNals(2), then per-NAL length(2) + data.
        int pos = 23;
        assertEquals((byte) 0xA0, c[pos]); // VPS array
        assertEquals(1, beShort(c, pos + 1));
        assertEquals(VPS.length, beShort(c, pos + 3));
        assertArrayEquals(VPS, Arrays.copyOfRange(c, pos + 5, pos + 5 + VPS.length));
        pos += 5 + VPS.length;
        assertEquals((byte) 0xA1, c[pos]); // SPS array
        assertEquals(1, beShort(c, pos + 1));
        assertEquals(HEVC_SPS.length, beShort(c, pos + 3));
        assertArrayEquals(HEVC_SPS, Arrays.copyOfRange(c, pos + 5, pos + 5 + HEVC_SPS.length));
        pos += 5 + HEVC_SPS.length;
        assertEquals((byte) 0xA2, c[pos]); // PPS array
        assertEquals(1, beShort(c, pos + 1));
        assertEquals(HEVC_PPS.length, beShort(c, pos + 3));
        assertArrayEquals(HEVC_PPS, Arrays.copyOfRange(c, pos + 5, pos + 5 + HEVC_PPS.length));
    }

    // ------------------------------------------------------------------
    // Sample framing (Annex B -> length prefix)
    // ------------------------------------------------------------------

    @Test
    public void samplesBecomeLengthPrefixedNals() throws IOException {
        File f = new File(folder.getRoot(), "framing.mp4");
        byte[] sample = annexB(sliceSample(0x65, 9), sliceSample(0x41, 4));
        FragmentedMp4Writer w = writer(f, false, h264Config());
        w.writeSample(ByteBuffer.wrap(sample), 0, false);
        w.close();
        byte[] mdat = onlyMdat(bytes(f));

        assertEquals(10, beInt(mdat, 0));
        assertEquals(0x65, mdat[4]);
        assertEquals(5, beInt(mdat, 14));
        assertEquals(0x41, mdat[18]);
        assertEquals(mdat.length, 4 + 10 + 4 + 5);
    }

    @Test
    public void mixedStartCodeLengthsAreHandled() throws IOException {
        File f = new File(folder.getRoot(), "mixedsc.mp4");
        // First NAL with a 4-byte start code, second with a 3-byte one.
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(0); o.write(0); o.write(0); o.write(1);
        o.write(sliceSample(0x65, 9), 0, 10);
        o.write(0); o.write(0); o.write(1);
        o.write(sliceSample(0x41, 4), 0, 5);
        byte[] sample = o.toByteArray();
        FragmentedMp4Writer w = writer(f, false, h264Config());
        w.writeSample(ByteBuffer.wrap(sample), 0, false);
        w.close();
        byte[] mdat = onlyMdat(bytes(f));
        assertEquals(10, beInt(mdat, 0));
        assertEquals(5, beInt(mdat, 14));
    }

    @Test
    public void inBandParameterSetsAreStrippedFromMedia() throws IOException {
        File f = new File(folder.getRoot(), "strip.mp4");
        byte[] sample = annexB(SPS, PPS, sliceSample(0x65, 9));
        FragmentedMp4Writer w = writer(f, false, h264Config());
        w.writeSample(ByteBuffer.wrap(sample), 0, false);
        w.close();
        byte[] mdat = onlyMdat(bytes(f));
        assertEquals("only the slice NAL should remain", 4 + 10, mdat.length);
        assertEquals(0x65, mdat[4]);
    }

    @Test
    public void trailingZerosAreTrimmedFromNals() throws IOException {
        File f = new File(folder.getRoot(), "trim.mp4");
        byte[] nal = sliceSample(0x65, 9);
        byte[] sample = new byte[nal.length + 5]; // slice + 5 trailing zero bytes
        System.arraycopy(nal, 0, sample, 0, nal.length);
        FragmentedMp4Writer w = writer(f, false, h264Config());
        w.writeSample(ByteBuffer.wrap(sample), 0, false);
        w.close();
        byte[] mdat = onlyMdat(bytes(f));
        assertEquals(nal.length, beInt(mdat, 0));
        for (int i = 1; i < nal.length; i++) {
            assertEquals(nal[i], mdat[4 + i]);
        }
    }

    // ------------------------------------------------------------------
    // Fragmentation
    // ------------------------------------------------------------------

    @Test
    public void keyframeStartsANewFragment() throws IOException {
        File f = new File(folder.getRoot(), "frag.mp4");
        byte[] a = annexB(sliceSample(0x65, 19));
        byte[] b = annexB(sliceSample(0x41, 19));
        FragmentedMp4Writer w = writer(f, false, h264Config());
        w.writeSample(ByteBuffer.wrap(a), 100_000, false); // tick 9000
        w.writeSample(ByteBuffer.wrap(b), 200_000, true);  // tick 18000
        w.close();
        byte[] data = bytes(f);
        List<Box> top = topLevel(data);
        assertEquals("ftyp, moov, moof, mdat, moof, mdat", 6, top.size());

        Fragment frag1 = new Fragment(top.get(2), data);
        Fragment frag2 = new Fragment(top.get(4), data);
        assertEquals(1, frag1.sequence);
        assertEquals(2, frag2.sequence);

        // tfdt carries the first sample tick of each fragment.
        assertEquals(9000, frag1.baseMediaDecodeTime);
        assertEquals(18000, frag2.baseMediaDecodeTime);

        // Durations in 90kHz ticks; close() dates the last frame with lastDuration (9000).
        assertEquals(9000, frag1.durations[0]);
        assertEquals(9000, frag2.durations[0]);

        // Sync flags: key sample depends-on-nothing + sync, others not.
        assertEquals(0x02000000, frag2.sampleFlags[0]);
        assertEquals(0x01010000, frag1.sampleFlags[0]);
    }

    @Test
    public void fragmentSizeCapFlushesEarly() throws IOException {
        File f = new File(folder.getRoot(), "cap.mp4");
        byte[] big = annexB(sliceSample(0x65, (2 << 20) - 1)); // ~2 MiB per sample
        FragmentedMp4Writer w = writer(f, false, h264Config());
        for (int i = 0; i < 5; i++) {
            w.writeSample(ByteBuffer.wrap(big), i * 100_000L, false);
        }
        w.close();
        byte[] data = bytes(f);
        List<Box> top = topLevel(data);
        // 4 samples pass the 8 MiB cap; the 5th write flushes them and starts a new
        // fragment which close() finalizes: two moof/mdat pairs in total.
        assertEquals(6, top.size());
        Fragment frag1 = new Fragment(top.get(2), data);
        Fragment frag2 = new Fragment(top.get(4), data);
        assertEquals(4, frag1.sampleCount);
        assertEquals(1, frag2.sampleCount);
    }

    @Test
    public void closeWithoutSamplesWritesNoFragment() throws IOException {
        File f = new File(folder.getRoot(), "empty.mp4");
        FragmentedMp4Writer w = writer(f, false, h264Config());
        w.close();
        assertEquals(2, topLevel(bytes(f)).size());
    }

    @Test
    public void nonMonotonicPtsIsClampedToStayIncreasing() throws IOException {
        File f = new File(folder.getRoot(), "clamp.mp4");
        byte[] a = annexB(sliceSample(0x65, 19));
        byte[] b = annexB(sliceSample(0x41, 19));
        FragmentedMp4Writer w = writer(f, false, h264Config());
        w.writeSample(ByteBuffer.wrap(a), 200_000, false); // tick 18000
        w.writeSample(ByteBuffer.wrap(b), 100_000, false); // would be 9000 -> clamped
        w.close();
        Fragment frag = new Fragment(topLevel(bytes(f)).get(2), bytes(f));
        assertEquals(2, frag.sampleCount);
        assertEquals(18000, frag.baseMediaDecodeTime);
        assertEquals(1, frag.durations[0]); // 18001 - 18000
        // close() dates the final sample with lastTick + lastDuration; lastDuration is
        // still its initial 90000/30 because no earlier flush updated it.
        assertEquals(3000, frag.durations[1]);
    }

    // ------------------------------------------------------------------
    // Minimal box parsing helpers (test-local demuxer)
    // ------------------------------------------------------------------

    private static final Set<String> CONTAINERS = new HashSet<>(Arrays.asList(
            "moov", "trak", "mdia", "minf", "stbl", "mvex", "moof", "traf"));

    private static final class Box {
        final String type;
        final int start;
        final int size;
        final List<Box> children = new ArrayList<>();

        Box(String type, int start, int size) {
            this.type = type;
            this.start = start;
            this.size = size;
        }

        byte[] payload(byte[] data) {
            return Arrays.copyOfRange(data, start + 8, start + size);
        }

        Box child(String type) {
            for (Box c : children) {
                if (c.type.equals(type)) return c;
            }
            return null;
        }
    }

    /** One moof plus everything a demuxer needs from it. */
    private static final class Fragment {
        final int sequence;
        final long baseMediaDecodeTime;
        final int sampleCount;
        final int[] durations;
        final int[] sizes;
        final int[] sampleFlags;

        @SuppressWarnings("unused")
        Fragment(Box moof, byte[] data) {
            Box mfhd = moof.child("mfhd");
            assertNotNull("mfhd missing", mfhd);
            sequence = beInt(mfhd.payload(data), 4);
            Box traf = moof.child("traf");
            Box tfdt = traf.child("tfdt");
            assertNotNull("tfdt missing", tfdt);
            baseMediaDecodeTime = beLong(tfdt.payload(data), 4);
            Box trun = traf.child("trun");
            assertNotNull("trun missing", trun);
            byte[] p = trun.payload(data);
            assertEquals(0x000701, beInt(p, 0)); // flags: duration+size+flags present
            sampleCount = beInt(p, 4);
            int dataOffset = beInt(p, 8);
            durations = new int[sampleCount];
            sizes = new int[sampleCount];
            sampleFlags = new int[sampleCount];
            int pos = 12;
            for (int i = 0; i < sampleCount; i++) {
                durations[i] = beInt(p, pos);
                sizes[i] = beInt(p, pos + 4);
                sampleFlags[i] = beInt(p, pos + 8);
                pos += 12;
            }
            assertTrue("data offset must point past the moof", dataOffset > moof.size);
            // trun sizes must agree with the bytes of the mdat that follows this moof.
            Box mdat = null;
            for (Box top : topLevel(data)) {
                if (top.start == moof.start + moof.size) mdat = top;
            }
            assertNotNull("mdat must directly follow the moof", mdat);
            int total = 0;
            for (int s : sizes) total += s;
            assertEquals("mdat payload size", mdat.size - 8, total);
        }
    }

    private static List<Box> topLevel(byte[] data) {
        return parseBoxes(data, 0, data.length);
    }

    private static List<Box> parseBoxes(byte[] data, int from, int to) {
        List<Box> boxes = new ArrayList<>();
        int pos = from;
        while (pos + 8 <= to) {
            int size = beInt(data, pos);
            if (size < 8 || pos + size > to) break;
            String type = new String(data, pos + 4, 4, StandardCharsets.US_ASCII);
            Box box = new Box(type, pos, size);
            if (CONTAINERS.contains(type)) {
                box.children.addAll(parseBoxes(data, pos + 8, pos + size));
            }
            boxes.add(box);
            pos += size;
        }
        return boxes;
    }

    /**
     * The single avc1/hvc1 entry inside moov's stbl/stsd. stsd payload is
     * ver/flags(4) + entry_count(4) + entry boxes, so entries start at +16.
     */
    private static Box stsdEntry(byte[] data, Box moov, String entryType) {
        Box stbl = findDeep(moov, "stbl");
        assertNotNull("stbl missing", stbl);
        Box stsd = stbl.child("stsd");
        assertNotNull("stsd missing", stsd);
        List<Box> parsed = parseBoxes(data, stsd.start + 16, stsd.start + stsd.size);
        assertEquals(1, parsed.size());
        assertEquals(entryType, parsed.get(0).type);
        return parsed.get(0);
    }

    private static Box findDeep(Box root, String type) {
        Box direct = root.child(type);
        if (direct != null) return direct;
        for (Box c : root.children) {
            Box found = findDeep(c, type);
            if (found != null) return found;
        }
        return null;
    }

    /** The mdat that immediately follows the single moof in a one-fragment file. */
    private static byte[] onlyMdat(byte[] data) {
        List<Box> top = topLevel(data);
        assertEquals("expected ftyp, moov, moof, mdat", 4, top.size());
        assertEquals("moof", top.get(2).type);
        assertEquals("mdat", top.get(3).type);
        return Arrays.copyOfRange(data, top.get(3).start + 8, top.get(3).start + top.get(3).size);
    }

    private static int beInt(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }

    private static int beShort(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    private static long beLong(byte[] b, int off) {
        return ((long) beInt(b, off) << 32) | (beInt(b, off + 4) & 0xFFFFFFFFL);
    }
}
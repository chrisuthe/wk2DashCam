package com.chrisuthe.dashcam;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Off-device tests for turning a fragmented recording into the standard MP4 TeslaCam tools read. */
public class Mp4FinalizerTest {
    private static final long CREATED = 1_796_679_420L;
    private static final long MP4_EPOCH_OFFSET = 2082844800L;
    private static final String STBL = "moov/trak/mdia/minf/stbl/";

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private byte[] finalized(int frames, int gop) throws IOException {
        File src = new File(folder.getRoot(), "src.mp4");
        TestMp4.writeRecording(src, frames, gop);
        File dest = new File(folder.getRoot(), "dest.mp4");
        assertEquals(frames, Mp4Finalizer.finalize(src, dest, CREATED));
        return Files.readAllBytes(dest.toPath());
    }

    private static List<String> topLevel(byte[] data) {
        List<String> types = new ArrayList<>();
        for (TestMp4.Box b : TestMp4.boxes(data, 0, data.length)) types.add(b.type);
        return types;
    }

    /** Length-prefixed frame payloads, in order, as the writer puts them in a sample. */
    private static byte[] expectedMedia(int frames, int gop) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < frames; i++) {
            byte[] au = TestMp4.frame(i, i % gop == 0);
            int len = au.length - 4;
            out.write(len >>> 24);
            out.write(len >>> 16);
            out.write(len >>> 8);
            out.write(len);
            out.write(au, 4, len);
        }
        return out.toByteArray();
    }

    @Test
    public void resultIsOneMoovAndOneMdatWithNoFragments() throws IOException {
        byte[] out = finalized(90, 30);
        assertEquals(Arrays.asList("ftyp", "moov", "mdat"), topLevel(out));
        assertNull("a finished clip must not be fragmented", TestMp4.find(out, "moov/mvex"));
    }

    @Test
    public void sampleTablesDescribeEveryFrame() throws IOException {
        byte[] out = finalized(90, 30);
        TestMp4.Box stsz = TestMp4.find(out, STBL + "stsz");
        assertEquals(90, TestMp4.u32(out, stsz.bodyStart + 8));
        long total = 0;
        for (int i = 0; i < 90; i++) {
            int size = TestMp4.u32(out, stsz.bodyStart + 12 + 4 * i);
            assertEquals(TestMp4.frame(i, i % 30 == 0).length, size);
            total += size;
        }
        TestMp4.Box mdat = TestMp4.find(out, "mdat");
        assertEquals(total, mdat.end - mdat.bodyStart);

        // One chunk holding all 90 samples, starting at the mdat payload.
        TestMp4.Box stsc = TestMp4.find(out, STBL + "stsc");
        assertEquals(1, TestMp4.u32(out, stsc.bodyStart + 4));
        assertEquals(90, TestMp4.u32(out, stsc.bodyStart + 12));
        TestMp4.Box stco = TestMp4.find(out, STBL + "stco");
        assertEquals(1, TestMp4.u32(out, stco.bodyStart + 4));
        assertEquals(mdat.bodyStart, TestMp4.u32(out, stco.bodyStart + 8));
    }

    @Test
    public void frameDataIsCopiedInOrder() throws IOException {
        byte[] out = finalized(90, 30);
        TestMp4.Box mdat = TestMp4.find(out, "mdat");
        assertArrayEquals(expectedMedia(90, 30), Arrays.copyOfRange(out, mdat.bodyStart, mdat.end));
    }

    @Test
    public void keyframesAreListedAsSyncSamples() throws IOException {
        byte[] out = finalized(90, 30);
        TestMp4.Box stss = TestMp4.find(out, STBL + "stss");
        assertEquals(3, TestMp4.u32(out, stss.bodyStart + 4));
        assertEquals(1, TestMp4.u32(out, stss.bodyStart + 8));
        assertEquals(31, TestMp4.u32(out, stss.bodyStart + 12));
        assertEquals(61, TestMp4.u32(out, stss.bodyStart + 16));
    }

    @Test
    public void durationsAddUpAndHeadersCarryThem() throws IOException {
        byte[] out = finalized(90, 30);
        TestMp4.Box stts = TestMp4.find(out, STBL + "stts");
        long ticks = 0;
        int samples = 0;
        for (int i = 0; i < TestMp4.u32(out, stts.bodyStart + 4); i++) {
            int n = TestMp4.u32(out, stts.bodyStart + 8 + 8 * i);
            samples += n;
            ticks += (long) n * TestMp4.u32(out, stts.bodyStart + 12 + 8 * i);
        }
        assertEquals(90, samples);
        // 90 frames at 30 fps on the 90 kHz timescale.
        assertEquals(3 * 90000, ticks, 2);
        assertEquals(ticks, TestMp4.u32(out, TestMp4.find(out, "moov/mvhd").bodyStart + 16));
        assertEquals(ticks, TestMp4.u32(out, TestMp4.find(out, "moov/trak/tkhd").bodyStart + 20));
        assertEquals(ticks, TestMp4.u32(out, TestMp4.find(out, "moov/trak/mdia/mdhd").bodyStart + 16));
    }

    @Test
    public void creationTimeIsTheSegmentStartOnTheMp4Epoch() throws IOException {
        byte[] out = finalized(30, 30);
        int expected = (int) (CREATED + MP4_EPOCH_OFFSET);
        for (String path : new String[]{"moov/mvhd", "moov/trak/tkhd", "moov/trak/mdia/mdhd"}) {
            TestMp4.Box b = TestMp4.find(out, path);
            assertEquals(path + " creation", expected, TestMp4.u32(out, b.bodyStart + 4));
            assertEquals(path + " modification", expected, TestMp4.u32(out, b.bodyStart + 8));
        }
    }

    /** avc1 with its avcC and pasp must survive, or tools can't decode or stretch the analog picture. */
    @Test
    public void sampleDescriptionIsCarriedOverUnchanged() throws IOException {
        File src = new File(folder.getRoot(), "src.mp4");
        TestMp4.writeRecording(src, 30, 30);
        File dest = new File(folder.getRoot(), "dest.mp4");
        Mp4Finalizer.finalize(src, dest, CREATED);
        byte[] in = Files.readAllBytes(src.toPath());
        byte[] out = Files.readAllBytes(dest.toPath());
        TestMp4.Box before = TestMp4.find(in, STBL + "stsd");
        TestMp4.Box after = TestMp4.find(out, STBL + "stsd");
        assertArrayEquals(Arrays.copyOfRange(in, before.start, before.end), Arrays.copyOfRange(out, after.start, after.end));
        assertNotNull(TestMp4.find(out, STBL + "stsd"));
        assertEquals("avc1", new String(out, after.bodyStart + 12, 4));
    }

    @Test
    public void sourceCutOffMidFragmentKeepsTheWholeFragments() throws IOException {
        File src = new File(folder.getRoot(), "src.mp4");
        TestMp4.writeRecording(src, 90, 30);
        try (RandomAccessFile f = new RandomAccessFile(src, "rw")) {
            f.setLength(f.length() - 200);
        }
        File dest = new File(folder.getRoot(), "dest.mp4");
        assertEquals(60, Mp4Finalizer.finalize(src, dest, CREATED));
        byte[] out = Files.readAllBytes(dest.toPath());
        TestMp4.Box mdat = TestMp4.find(out, "mdat");
        assertArrayEquals(expectedMedia(60, 30), Arrays.copyOfRange(out, mdat.bodyStart, mdat.end));
    }

    @Test
    public void sourceCutOffInsideAFragmentHeaderKeepsWhatCameBefore() throws IOException {
        File src = new File(folder.getRoot(), "src.mp4");
        TestMp4.writeRecording(src, 60, 30);
        long full = src.length();
        TestMp4.writeRecording(src, 30, 30);
        long oneFragment = src.length();
        TestMp4.writeRecording(src, 60, 30);
        // Leave 10 bytes of the second moof.
        try (RandomAccessFile f = new RandomAccessFile(src, "rw")) {
            f.setLength(oneFragment + 10);
        }
        assertFalse(full == oneFragment);
        assertEquals(30, Mp4Finalizer.finalize(src, new File(folder.getRoot(), "dest.mp4"), CREATED));
    }

    @Test
    public void sourceWithNoWholeFragmentWritesNothing() throws IOException {
        File src = new File(folder.getRoot(), "src.mp4");
        TestMp4.writeRecording(src, 30, 30);
        byte[] in = Files.readAllBytes(src.toPath());
        int headerOnly = TestMp4.find(in, "moov").end;
        try (RandomAccessFile f = new RandomAccessFile(src, "rw")) {
            f.setLength(headerOnly + 20);
        }
        File dest = new File(folder.getRoot(), "dest.mp4");
        assertEquals(0, Mp4Finalizer.finalize(src, dest, CREATED));
        assertFalse(dest.exists());
    }

    @Test
    public void fileThatIsNotARecordingIsRefused() throws IOException {
        File src = new File(folder.getRoot(), "src.mp4");
        Files.write(src.toPath(), new byte[100]);
        try {
            Mp4Finalizer.finalize(src, new File(folder.getRoot(), "dest.mp4"), CREATED);
            fail("expected an IOException");
        } catch (IOException expected) {
        }
    }

    @Test
    public void sourceIsLeftUntouched() throws IOException {
        File src = new File(folder.getRoot(), "src.mp4");
        TestMp4.writeRecording(src, 60, 30);
        byte[] before = Files.readAllBytes(src.toPath());
        Mp4Finalizer.finalize(src, new File(folder.getRoot(), "dest.mp4"), CREATED);
        assertArrayEquals(before, Files.readAllBytes(src.toPath()));
    }
}

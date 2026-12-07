package com.chrisuthe.dashcam;

import static com.chrisuthe.dashcam.FragmentedMp4Writer.ascii;
import static com.chrisuthe.dashcam.FragmentedMp4Writer.box;
import static com.chrisuthe.dashcam.FragmentedMp4Writer.u32;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Rewrites one of FragmentedMp4Writer's files as a standard MP4: moov with full sample
 * tables up front, then a single mdat. TeslaCam tools read only that form. A source cut
 * off mid-fragment keeps every fragment that is whole. Plain java.io, so it runs off-device.
 */
final class Mp4Finalizer {
    // Seconds between the MP4 epoch (1904) and the Unix epoch.
    private static final long MP4_EPOCH_OFFSET = 2082844800L;
    private static final long MAX_32BIT = 0xFFFFFFFFL;

    private Mp4Finalizer() {
    }

    /** A run of samples that sit back to back in the source file. */
    private static final class Run {
        final long offset;
        long length;

        Run(long offset) {
            this.offset = offset;
        }
    }

    private static final class Samples {
        int count;
        int[] sizes = new int[1024];
        int[] durations = new int[1024];
        boolean[] keys = new boolean[1024];
        long totalBytes;
        long totalTicks;
        final List<Run> runs = new ArrayList<>();

        void add(int size, int duration, boolean key) {
            if (count == sizes.length) {
                sizes = java.util.Arrays.copyOf(sizes, count * 2);
                durations = java.util.Arrays.copyOf(durations, count * 2);
                keys = java.util.Arrays.copyOf(keys, count * 2);
            }
            sizes[count] = size;
            durations[count] = duration;
            keys[count] = key;
            count++;
            totalBytes += size;
            totalTicks += duration;
        }
    }

    /**
     * Writes dest from src and returns the number of frames in it. Returns 0, and writes
     * nothing, when src holds no whole fragment. creationUnixSeconds becomes the file's
     * creation_time. src is never changed.
     */
    static int finalize(File src, File dest, long creationUnixSeconds) throws IOException {
        try (RandomAccessFile in = new RandomAccessFile(src, "r")) {
            long len = in.length();
            byte[] moov = null;
            Samples samples = new Samples();
            long pos = 0;
            while (pos + 8 <= len) {
                in.seek(pos);
                long size = in.readInt() & MAX_32BIT;
                String type = readType(in);
                long header = 8;
                if (size == 1) {
                    if (pos + 16 > len) break;
                    size = in.readLong();
                    header = 16;
                } else if (size == 0) {
                    size = len - pos;
                }
                if (size < header || pos + size > len) break;
                if (type.equals("moov")) {
                    moov = readBody(in, pos + header, size - header);
                } else if (type.equals("moof")) {
                    // A fragment counts only if the mdat that follows it is whole too.
                    long mdat = pos + size;
                    if (mdat + 8 > len) break;
                    in.seek(mdat);
                    long mdatSize = in.readInt() & MAX_32BIT;
                    if (!readType(in).equals("mdat") || mdatSize < 8 || mdat + mdatSize > len) break;
                    readFragment(readBody(in, pos + header, size - header), pos, mdat + 8, mdat + mdatSize, samples);
                    pos = mdat + mdatSize;
                    continue;
                }
                pos += size;
            }
            if (moov == null) throw new IOException("no moov in " + src.getName());
            if (samples.count == 0) return 0;

            byte[] head = header(moov, samples, creationUnixSeconds);
            try (FileOutputStream file = new FileOutputStream(dest);
                 BufferedOutputStream out = new BufferedOutputStream(file, 1 << 16)) {
                out.write(head);
                byte[] buf = new byte[1 << 20];
                for (Run run : samples.runs) {
                    in.seek(run.offset);
                    long left = run.length;
                    while (left > 0) {
                        int n = (int) Math.min(buf.length, left);
                        in.readFully(buf, 0, n);
                        out.write(buf, 0, n);
                        left -= n;
                    }
                }
                out.flush();
                file.getFD().sync();
            }
            return samples.count;
        }
    }

    private static String readType(RandomAccessFile in) throws IOException {
        byte[] t = new byte[4];
        in.readFully(t);
        return new String(t, StandardCharsets.US_ASCII);
    }

    private static byte[] readBody(RandomAccessFile in, long at, long size) throws IOException {
        if (size > (64 << 20)) throw new IOException("MP4 header box is too large");
        byte[] b = new byte[(int) size];
        in.seek(at);
        in.readFully(b);
        return b;
    }

    /** Reads one moof's trun. dataStart..dataEnd is the payload of the mdat after it. */
    private static void readFragment(byte[] moof, long moofStart, long dataStart, long dataEnd, Samples out)
            throws IOException {
        int[] traf = child(moof, 0, moof.length, "traf");
        if (traf == null) throw new IOException("moof without traf");
        int[] trun = child(moof, traf[0], traf[1], "trun");
        if (trun == null) throw new IOException("traf without trun");
        ByteBuffer b = ByteBuffer.wrap(moof, trun[0], trun[1] - trun[0]);
        int flags = b.getInt() & 0xFFFFFF;
        int count = b.getInt();
        // Sizes and durations per sample are what the writer always emits.
        if ((flags & 0x300) != 0x300) throw new IOException("trun without per-sample size and duration");
        long offset = (flags & 0x1) != 0 ? moofStart + b.getInt() : dataStart;
        if ((flags & 0x4) != 0) b.getInt();
        Run run = new Run(offset);
        for (int i = 0; i < count; i++) {
            int duration = b.getInt();
            int size = b.getInt();
            int sampleFlags = (flags & 0x400) != 0 ? b.getInt() : 0;
            if ((flags & 0x800) != 0) b.getInt();
            if (size < 0 || offset < dataStart || offset + size > dataEnd) {
                throw new IOException("frame data lies outside its mdat");
            }
            // sample_is_non_sync_sample is bit 16 of the sample flags.
            out.add(size, duration, (sampleFlags & 0x00010000) == 0);
            offset += size;
            run.length += size;
        }
        if (run.length > 0) out.runs.add(run);
    }

    /** ftyp, moov and the mdat header: everything in the file ahead of the frame data. */
    private static byte[] header(byte[] srcMoov, Samples s, long creationUnixSeconds) throws IOException {
        int[] trak = need(child(srcMoov, 0, srcMoov.length, "trak"), "trak");
        int[] tkhd = need(child(srcMoov, trak[0], trak[1], "tkhd"), "tkhd");
        int[] mdia = need(child(srcMoov, trak[0], trak[1], "mdia"), "mdia");
        int[] mdhd = need(child(srcMoov, mdia[0], mdia[1], "mdhd"), "mdhd");
        int[] minf = need(child(srcMoov, mdia[0], mdia[1], "minf"), "minf");
        int[] stbl = need(child(srcMoov, minf[0], minf[1], "stbl"), "stbl");
        int[] stsd = need(child(srcMoov, stbl[0], stbl[1], "stsd"), "stsd");
        if (srcMoov[tkhd[0]] != 0 || srcMoov[mdhd[0]] != 0) throw new IOException("unsupported header version");
        int timescale = ByteBuffer.wrap(srcMoov, mdhd[0] + 12, 4).getInt();
        // Display width and height are the last two fields of tkhd.
        int width = ByteBuffer.wrap(srcMoov, tkhd[1] - 8, 4).getInt();
        int height = ByteBuffer.wrap(srcMoov, tkhd[1] - 4, 4).getInt();
        byte[] stsdBody = java.util.Arrays.copyOfRange(srcMoov, stsd[0], stsd[1]);
        boolean hevc = stsdBody.length >= 16 && stsdBody[12] == 'h';

        byte[] ftyp = box("ftyp", ascii(hevc ? "isom" : "mp42"), u32(0),
            ascii("isom"), ascii("mp42"), ascii("mp41"), ascii(hevc ? "hvc1" : "avc1"));
        int created = (int) (creationUnixSeconds + MP4_EPOCH_OFFSET);
        // Sized first with a zero chunk offset; the real offset then has the same width.
        boolean large = s.totalBytes + (64L << 20) > MAX_32BIT;
        byte[] moov = moov(s, stsdBody, timescale, width, height, created, 0, large);
        int mdatHeader = large ? 16 : 8;
        long dataStart = ftyp.length + moov.length + mdatHeader;
        moov = moov(s, stsdBody, timescale, width, height, created, dataStart, large);

        ByteBuffer out = ByteBuffer.allocate(ftyp.length + moov.length + mdatHeader);
        out.put(ftyp).put(moov);
        if (large) out.putInt(1).put(ascii("mdat")).putLong(s.totalBytes + 16);
        else out.putInt((int) (s.totalBytes + 8)).put(ascii("mdat"));
        return out.array();
    }

    private static byte[] moov(Samples s, byte[] stsdBody, int timescale, int width, int height, int created,
                               long dataStart, boolean large) {
        int duration = (int) Math.min(s.totalTicks, Integer.MAX_VALUE);

        ByteBuffer mvhd = ByteBuffer.allocate(100);
        mvhd.putInt(0).putInt(created).putInt(created).putInt(timescale).putInt(duration);
        mvhd.putInt(0x00010000).putShort((short) 0x0100).position(mvhd.position() + 10);
        for (int m : FragmentedMp4Writer.UNITY_MATRIX) mvhd.putInt(m);
        mvhd.position(mvhd.position() + 24);
        mvhd.putInt(2);

        ByteBuffer tkhd = ByteBuffer.allocate(84);
        tkhd.putInt(0x000003).putInt(created).putInt(created).putInt(1).putInt(0).putInt(duration);
        tkhd.position(tkhd.position() + 16);
        for (int m : FragmentedMp4Writer.UNITY_MATRIX) tkhd.putInt(m);
        tkhd.putInt(width).putInt(height);

        ByteBuffer mdhd = ByteBuffer.allocate(24);
        mdhd.putInt(0).putInt(created).putInt(created).putInt(timescale).putInt(duration);
        mdhd.putShort((short) 0x55C4).putShort((short) 0);

        ByteBuffer hdlr = ByteBuffer.allocate(24 + 13);
        hdlr.putInt(0).putInt(0).put(ascii("vide"));
        hdlr.position(24);
        hdlr.put(ascii("VideoHandler"));

        // Runs of equal durations.
        ByteBuffer stts = ByteBuffer.allocate(8 + 8 * s.count);
        stts.putInt(0).putInt(0);
        int runs = 0;
        for (int i = 0; i < s.count; ) {
            int j = i;
            while (j < s.count && s.durations[j] == s.durations[i]) j++;
            stts.putInt(j - i).putInt(s.durations[i]);
            runs++;
            i = j;
        }
        stts.putInt(4, runs);
        byte[] sttsBody = java.util.Arrays.copyOf(stts.array(), stts.position());

        int keyCount = 0;
        for (int i = 0; i < s.count; i++) if (s.keys[i]) keyCount++;
        ByteBuffer stss = ByteBuffer.allocate(8 + 4 * keyCount);
        stss.putInt(0).putInt(keyCount);
        for (int i = 0; i < s.count; i++) if (s.keys[i]) stss.putInt(i + 1);

        ByteBuffer stsz = ByteBuffer.allocate(12 + 4 * s.count);
        stsz.putInt(0).putInt(0).putInt(s.count);
        for (int i = 0; i < s.count; i++) stsz.putInt(s.sizes[i]);

        // Every frame sits in the one mdat, so the track is a single chunk.
        byte[] stsc = box("stsc", u32(0), u32(1), u32(1), u32(s.count), u32(1));
        byte[] chunkOffsets = large
            ? box("co64", u32(0), u32(1), ByteBuffer.allocate(8).putLong(dataStart).array())
            : box("stco", u32(0), u32(1), u32((int) dataStart));

        byte[] stbl = box("stbl", box("stsd", stsdBody), box("stts", sttsBody), box("stss", stss.array()),
            stsc, box("stsz", stsz.array()), chunkOffsets);
        byte[] minf = box("minf",
            box("vmhd", u32(1), new byte[8]),
            box("dinf", box("dref", u32(0), u32(1), box("url ", u32(1)))),
            stbl);
        byte[] trak = box("trak",
            box("tkhd", tkhd.array()),
            box("mdia", box("mdhd", mdhd.array()), box("hdlr", hdlr.array()), minf));
        return box("moov", box("mvhd", mvhd.array()), trak);
    }

    private static int[] need(int[] found, String type) throws IOException {
        if (found == null) throw new IOException("no " + type + " box");
        return found;
    }

    /** Body range {start, end} of the first child box of this type, or null. */
    private static int[] child(byte[] data, int from, int to, String type) {
        int pos = from;
        while (pos + 8 <= to) {
            int size = ByteBuffer.wrap(data, pos, 4).getInt();
            if (size < 8 || pos + size > to) return null;
            if (data[pos + 4] == type.charAt(0) && data[pos + 5] == type.charAt(1)
                    && data[pos + 6] == type.charAt(2) && data[pos + 7] == type.charAt(3)) {
                return new int[]{pos + 8, pos + size};
            }
            pos += size;
        }
        return null;
    }
}

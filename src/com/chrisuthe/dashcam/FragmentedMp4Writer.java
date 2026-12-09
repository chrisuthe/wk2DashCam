package com.chrisuthe.dashcam;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Single-track H.264/HEVC fragmented MP4. Each GOP is written and synced as its own
 * moof+mdat, so a file cut off by power loss still plays up to the last fragment.
 * Plain java.io only, so it can be exercised off-device.
 */
final class FragmentedMp4Writer {
    static final int TIMESCALE = 90000;
    private static final int MAX_FRAGMENT_BYTES = 8 << 20;
    static final int[] UNITY_MATRIX = {0x00010000, 0, 0, 0, 0x00010000, 0, 0, 0, 0x40000000};

    private final FileOutputStream out;
    private final boolean hevc;
    private final ByteArrayOutputStream payload = new ByteArrayOutputStream(1 << 20);
    private byte[] pendingSei;
    private int[] sizes = new int[64];
    private long[] ticks = new long[64];
    private boolean[] keys = new boolean[64];
    private int count;
    private int sequence;
    private long lastTick = -1;
    private long lastDuration = TIMESCALE / 30;

    /** paramSets is the encoder's codec config (VPS/SPS/PPS) in Annex B form. */
    /** sarNum:sarDen is the pixel shape; analog video is not square-pixel. */
    FragmentedMp4Writer(File file, boolean hevc, int width, int height, int sarNum, int sarDen,
                        byte[] paramSets) throws IOException {
        this.hevc = hevc;
        List<byte[]> vps = new ArrayList<>();
        List<byte[]> sps = new ArrayList<>();
        List<byte[]> pps = new ArrayList<>();
        for (byte[] nal : splitAnnexB(paramSets)) {
            int type = nalType(nal[0]);
            if (hevc) {
                if (type == 32) vps.add(nal);
                else if (type == 33) sps.add(nal);
                else if (type == 34) pps.add(nal);
            } else {
                if (type == 7) sps.add(nal);
                else if (type == 8) pps.add(nal);
            }
        }
        if (sps.isEmpty() || pps.isEmpty()) throw new IOException("codec config has no SPS/PPS");
        byte[] config = hevc ? box("hvcC", hvcC(vps, sps, pps)) : box("avcC", avcC(sps, pps));

        out = new FileOutputStream(file);
        try {
            out.write(box("ftyp", ascii("isom"), u32(0x200), ascii("isom"), ascii("iso6"), ascii("mp41")));
            out.write(moov(width, height, sarNum, sarDen, config));
        } catch (IOException e) {
            out.close();
            throw e;
        }
    }

    /** data is one Annex B access unit; ptsUs must start near zero and increase. */
    void writeSample(ByteBuffer data, long ptsUs, boolean key) throws IOException {
        writeSample(data, ptsUs, key, null);
    }

    /**
     * As above, with sei, a complete SEI NAL, placed ahead of the frame's first slice, where
     * H.264 wants it and Tesla's readers look for it. Ignored for H.265, which has no such reader.
     */
    void writeSample(ByteBuffer data, long ptsUs, boolean key, byte[] sei) throws IOException {
        byte[] in = new byte[data.remaining()];
        data.duplicate().get(in);
        long tick = Math.max(ptsUs * 9 / 100, lastTick + 1);
        if (count > 0 && (key || payload.size() >= MAX_FRAGMENT_BYTES)) flush(tick);

        int before = payload.size();
        pendingSei = hevc ? null : sei;
        appendNals(in);
        pendingSei = null;
        int size = payload.size() - before;
        if (size == 0) return;

        if (count == sizes.length) {
            sizes = Arrays.copyOf(sizes, count * 2);
            ticks = Arrays.copyOf(ticks, count * 2);
            keys = Arrays.copyOf(keys, count * 2);
        }
        sizes[count] = size;
        ticks[count] = tick;
        keys[count] = key;
        count++;
        lastTick = tick;
    }

    void close() throws IOException {
        try {
            flush(lastTick + lastDuration);
        } finally {
            out.close();
        }
    }

    /** nextTick is the timestamp of the sample after this fragment, which dates its last frame. */
    private void flush(long nextTick) throws IOException {
        if (count == 0) return;
        int trun = 20 + 12 * count;
        int traf = 8 + 16 + 20 + trun;
        int moof = 8 + 16 + traf;
        ByteBuffer b = ByteBuffer.allocate(moof + 8);
        b.putInt(moof).put(ascii("moof"));
        b.putInt(16).put(ascii("mfhd")).putInt(0).putInt(++sequence);
        b.putInt(traf).put(ascii("traf"));
        // default-base-is-moof: data offsets are relative to this moof.
        b.putInt(16).put(ascii("tfhd")).putInt(0x020000).putInt(1);
        b.putInt(20).put(ascii("tfdt")).putInt(0x01000000).putLong(ticks[0]);
        // data-offset, sample-duration, sample-size and sample-flags present.
        b.putInt(trun).put(ascii("trun")).putInt(0x000701).putInt(count).putInt(moof + 8);
        for (int i = 0; i < count; i++) {
            long duration = (i + 1 < count ? ticks[i + 1] : nextTick) - ticks[i];
            if (duration <= 0) duration = lastDuration;
            lastDuration = duration;
            b.putInt((int) duration).putInt(sizes[i]);
            // Sync sample vs. depends-on-others + non-sync.
            b.putInt(keys[i] ? 0x02000000 : 0x01010000);
        }
        b.putInt(payload.size() + 8).put(ascii("mdat"));
        out.write(b.array());
        payload.writeTo(out);
        out.getFD().sync();
        payload.reset();
        count = 0;
    }

    /** Converts start-code framing to 4-byte lengths, dropping in-band parameter sets. */
    private void appendNals(byte[] in) {
        int n = in.length;
        int nalStart = -1;
        int pos = 0;
        while (true) {
            int sc = findStartCode(in, pos);
            if (nalStart >= 0) appendNal(in, nalStart, sc);
            if (sc >= n) break;
            nalStart = sc + 3;
            pos = nalStart;
        }
        if (nalStart < 0) appendNal(in, 0, n);
    }

    private void appendNal(byte[] in, int start, int end) {
        // Trailing zeros belong to the next start code, never to the NAL itself.
        while (end > start && in[end - 1] == 0) end--;
        int len = end - start;
        if (len == 0) return;
        int type = nalType(in[start]);
        if (hevc ? (type >= 32 && type <= 34) : (type == 7 || type == 8)) return;
        if (pendingSei != null && type >= 1 && type <= 5) {
            appendLength(pendingSei.length);
            payload.write(pendingSei, 0, pendingSei.length);
            pendingSei = null;
        }
        appendLength(len);
        payload.write(in, start, len);
    }

    private void appendLength(int len) {
        payload.write(len >>> 24);
        payload.write(len >>> 16);
        payload.write(len >>> 8);
        payload.write(len);
    }

    private int nalType(byte header) {
        return hevc ? (header >> 1) & 0x3F : header & 0x1F;
    }

    /** Index of the next 00 00 01, or in.length if there is none. */
    private static int findStartCode(byte[] in, int from) {
        int n = in.length;
        int i = from;
        while (i + 2 < n) {
            int third = in[i + 2] & 0xFF;
            if (third > 1) {
                i += 3;
            } else if (third == 1 && in[i] == 0 && in[i + 1] == 0) {
                return i;
            } else {
                i++;
            }
        }
        return n;
    }

    private static List<byte[]> splitAnnexB(byte[] in) {
        List<byte[]> nals = new ArrayList<>();
        int nalStart = -1;
        int pos = 0;
        while (true) {
            int sc = findStartCode(in, pos);
            if (nalStart >= 0) {
                int end = sc;
                while (end > nalStart && in[end - 1] == 0) end--;
                if (end > nalStart) nals.add(Arrays.copyOfRange(in, nalStart, end));
            }
            if (sc >= in.length) break;
            nalStart = sc + 3;
            pos = nalStart;
        }
        return nals;
    }

    private static byte[] avcC(List<byte[]> sps, List<byte[]> pps) {
        byte[] first = sps.get(0);
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(1);
        o.write(first[1]);
        o.write(first[2]);
        o.write(first[3]);
        o.write(0xFF); // 4-byte NAL lengths
        o.write(0xE0 | sps.size());
        for (byte[] s : sps) writeNal16(o, s);
        o.write(pps.size());
        for (byte[] p : pps) writeNal16(o, p);
        int profile = first[1] & 0xFF;
        if (profile == 100 || profile == 110 || profile == 122 || profile == 144) {
            // High profiles carry chroma format and bit depths; hardware encoders emit 4:2:0 8-bit.
            o.write(0xFC | 1);
            o.write(0xF8);
            o.write(0xF8);
            o.write(0);
        }
        return o.toByteArray();
    }

    private static byte[] hvcC(List<byte[]> vps, List<byte[]> sps, List<byte[]> pps) throws IOException {
        // profile_tier_level sits byte-aligned at offset 3 of the SPS once escapes are removed.
        byte[] s = unescape(sps.get(0), 16);
        if (s.length < 15) throw new IOException("HEVC SPS too short");
        int subLayers = ((s[2] >> 1) & 0x07) + 1;
        int nested = s[2] & 0x01;
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(1);
        o.write(s, 3, 12); // profile space/tier/idc, compatibility, constraints, level
        o.write(0xF0); // min_spatial_segmentation_idc = 0
        o.write(0x00);
        o.write(0xFC); // parallelismType unknown
        o.write(0xFC | 1); // 4:2:0
        o.write(0xF8); // 8-bit luma
        o.write(0xF8); // 8-bit chroma
        o.write(0); // avgFrameRate unspecified
        o.write(0);
        o.write((subLayers << 3) | (nested << 2) | 3); // 4-byte NAL lengths
        List<List<byte[]>> arrays = new ArrayList<>();
        int[] types = {32, 33, 34};
        arrays.add(vps);
        arrays.add(sps);
        arrays.add(pps);
        int present = 0;
        for (List<byte[]> a : arrays) if (!a.isEmpty()) present++;
        o.write(present);
        for (int i = 0; i < 3; i++) {
            List<byte[]> a = arrays.get(i);
            if (a.isEmpty()) continue;
            o.write(0x80 | types[i]);
            o.write(a.size() >>> 8);
            o.write(a.size());
            for (byte[] nal : a) writeNal16(o, nal);
        }
        return o.toByteArray();
    }

    /** Strips emulation-prevention bytes (00 00 03 -> 00 00) from the first limit bytes of output. */
    private static byte[] unescape(byte[] nal, int limit) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int zeros = 0;
        for (int i = 0; i < nal.length && o.size() < limit; i++) {
            int v = nal[i] & 0xFF;
            if (zeros >= 2 && v == 3) {
                zeros = 0;
                continue;
            }
            zeros = v == 0 ? zeros + 1 : 0;
            o.write(v);
        }
        return o.toByteArray();
    }

    private static void writeNal16(ByteArrayOutputStream o, byte[] nal) {
        o.write(nal.length >>> 8);
        o.write(nal.length);
        o.write(nal, 0, nal.length);
    }

    private byte[] moov(int width, int height, int sarNum, int sarDen, byte[] config) {
        ByteBuffer mvhd = ByteBuffer.allocate(100);
        mvhd.putInt(0).putInt(0).putInt(0).putInt(TIMESCALE).putInt(0);
        mvhd.putInt(0x00010000).putShort((short) 0x0100).position(mvhd.position() + 10);
        for (int m : UNITY_MATRIX) mvhd.putInt(m);
        mvhd.position(mvhd.position() + 24);
        mvhd.putInt(2); // next_track_ID

        ByteBuffer tkhd = ByteBuffer.allocate(84);
        tkhd.putInt(0x000003).putInt(0).putInt(0).putInt(1).putInt(0).putInt(0);
        tkhd.position(tkhd.position() + 16);
        for (int m : UNITY_MATRIX) tkhd.putInt(m);
        tkhd.putInt((width * sarNum / sarDen) << 16).putInt(height << 16);

        ByteBuffer mdhd = ByteBuffer.allocate(24);
        mdhd.putInt(0).putInt(0).putInt(0).putInt(TIMESCALE).putInt(0);
        mdhd.putShort((short) 0x55C4).putShort((short) 0); // language "und"

        ByteBuffer hdlr = ByteBuffer.allocate(24 + 13);
        hdlr.putInt(0).putInt(0).put(ascii("vide")).position(20);
        hdlr.position(24);
        hdlr.put(ascii("VideoHandler"));

        ByteBuffer entry = ByteBuffer.allocate(78);
        entry.position(6);
        entry.putShort((short) 1); // data_reference_index
        entry.position(24);
        entry.putShort((short) width).putShort((short) height);
        entry.putInt(0x00480000).putInt(0x00480000).putInt(0).putShort((short) 1);
        entry.position(entry.position() + 32); // compressorname
        entry.putShort((short) 0x0018).putShort((short) -1);

        byte[] stbl = box("stbl",
            box("stsd", u32(0), u32(1), box(hevc ? "hvc1" : "avc1", entry.array(), config,
                box("pasp", u32(sarNum), u32(sarDen)))),
            box("stts", u32(0), u32(0)),
            box("stsc", u32(0), u32(0)),
            box("stsz", u32(0), u32(0), u32(0)),
            box("stco", u32(0), u32(0)));
        byte[] minf = box("minf",
            box("vmhd", u32(1), new byte[8]),
            box("dinf", box("dref", u32(0), u32(1), box("url ", u32(1)))),
            stbl);
        byte[] trak = box("trak",
            box("tkhd", tkhd.array()),
            box("mdia", box("mdhd", mdhd.array()), box("hdlr", hdlr.array()), minf));
        // trex: track 1, sample description 1, no default duration/size/flags.
        byte[] mvex = box("mvex", box("trex", u32(0), u32(1), u32(1), u32(0), u32(0), u32(0)));
        return box("moov", box("mvhd", mvhd.array()), trak, mvex);
    }

    static byte[] box(String type, byte[]... parts) {
        int n = 8;
        for (byte[] p : parts) n += p.length;
        ByteBuffer b = ByteBuffer.allocate(n);
        b.putInt(n).put(ascii(type));
        for (byte[] p : parts) b.put(p);
        return b.array();
    }

    static byte[] u32(int v) {
        return ByteBuffer.allocate(4).putInt(v).array();
    }

    static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }
}

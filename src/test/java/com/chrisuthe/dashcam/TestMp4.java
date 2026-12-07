package com.chrisuthe.dashcam;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Shared by the tests that need a recording on disk or want to walk an MP4's boxes. */
final class TestMp4 {
    static final int FPS = 30;
    private static final byte[] SPS = {(byte) 0x67, 0x64, 0x0A, (byte) 0xBB, 0x11};
    private static final byte[] PPS = {(byte) 0x68, (byte) 0xCE, 0x38, (byte) 0x80};

    private TestMp4() {
    }

    static final class Box {
        final String type;
        final int start;
        final int bodyStart;
        final int end;

        Box(String type, int start, int bodyStart, int end) {
            this.type = type;
            this.start = start;
            this.bodyStart = bodyStart;
            this.end = end;
        }
    }

    /** Writes a recording the way SegmentRecorder does: one fragment per GOP of gop frames. */
    static void writeRecording(File file, int frames, int gop) throws IOException {
        file.getParentFile().mkdirs();
        FragmentedMp4Writer w = new FragmentedMp4Writer(file, false, 720, 480, 8, 9, annexB(SPS, PPS));
        for (int i = 0; i < frames; i++) {
            boolean key = i % gop == 0;
            w.writeSample(ByteBuffer.wrap(frame(i, key)), i * 1_000_000L / FPS, key);
        }
        w.close();
    }

    /** One access unit whose payload is unique to its index, so copies can be told apart. */
    static byte[] frame(int index, boolean key) {
        byte[] nal = new byte[40 + index % 7];
        nal[0] = (byte) (key ? 0x65 : 0x41);
        for (int i = 1; i < nal.length; i++) nal[i] = (byte) (1 + (index * 31 + i) % 250);
        return annexB(nal);
    }

    static byte[] annexB(byte[]... nals) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] n : nals) {
            out.write(0);
            out.write(0);
            out.write(0);
            out.write(1);
            out.write(n, 0, n.length);
        }
        return out.toByteArray();
    }

    static List<Box> boxes(byte[] data, int from, int to) {
        List<Box> out = new ArrayList<>();
        int pos = from;
        while (pos + 8 <= to) {
            int size = ByteBuffer.wrap(data, pos, 4).getInt();
            String type = new String(data, pos + 4, 4, StandardCharsets.US_ASCII);
            if (size < 8 || pos + size > to) break;
            out.add(new Box(type, pos, pos + 8, pos + size));
            pos += size;
        }
        return out;
    }

    /** Follows a path of box types down from the top level, e.g. "moov/trak/mdia". */
    static Box find(byte[] data, String path) {
        int from = 0;
        int to = data.length;
        Box found = null;
        for (String type : path.split("/")) {
            found = null;
            for (Box b : boxes(data, from, to)) {
                if (b.type.equals(type)) {
                    found = b;
                    break;
                }
            }
            if (found == null) return null;
            from = found.bodyStart;
            to = found.end;
        }
        return found;
    }

    static int u32(byte[] data, int at) {
        return ByteBuffer.wrap(data, at, 4).getInt();
    }
}

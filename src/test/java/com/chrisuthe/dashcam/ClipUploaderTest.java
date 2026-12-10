package com.chrisuthe.dashcam;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Off-device tests for the uploader, against an in-process stand-in for dashcam-clip-server. */
public class ClipUploaderTest {
    private static final String TOKEN = "test-token-0123456789";
    private static final long OLD = System.currentTimeMillis() - 60_000;

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private File base;
    private FakeServer server;
    private final Set<File> active = new HashSet<>();
    private boolean cancelled;
    private final List<String> progress = new ArrayList<>();
    private final ClipUploader.Gate gate = new ClipUploader.Gate() {
        @Override
        public boolean cancelled() {
            return cancelled;
        }

        @Override
        public boolean isActive(File clip) {
            return active.contains(clip);
        }

        @Override
        public void onUploading(File clip, int done, int total) {
            progress.add(clip.getName() + ":" + done + "/" + total);
        }
    };

    @Before
    public void setUp() throws IOException {
        base = folder.newFolder("dvr");
        server = new FakeServer();
    }

    @After
    public void tearDown() throws IOException {
        server.close();
    }

    private ClipUploader uploader() {
        return new ClipUploader(server.url() + "/", TOKEN, base, 4, 5000);
    }

    private File clip(String kind, String name, String content, long lastModified) throws IOException {
        File dir = new File(base, kind);
        dir.mkdirs();
        File f = new File(dir, name);
        Files.write(f.toPath(), content.getBytes(StandardCharsets.US_ASCII));
        assertTrue(f.setLastModified(lastModified));
        return f;
    }

    private String stored(String key) {
        byte[] b = server.complete.get(key);
        return b == null ? null : new String(b, StandardCharsets.US_ASCII);
    }

    @Test
    public void uploadsLockedAndLoopClipsInChunks() throws IOException {
        clip("loop", "REAR_20260101_000000.mp4", "0123456789", OLD);
        clip("locked", "REAR_20260101_000100.mp4", "abc", OLD);
        ClipUploader.Result r = uploader().pass(true, gate);
        assertEquals(2, r.uploaded);
        assertEquals(0, r.pending);
        assertEquals(List.of("REAR_20260101_000100.mp4:0/2", "REAR_20260101_000000.mp4:1/2"), progress);
        assertEquals("0123456789", stored("loop/REAR_20260101_000000.mp4"));
        assertEquals("abc", stored("locked/REAR_20260101_000100.mp4"));
        // 10 bytes in 4-byte chunks.
        assertEquals(3, server.count("PUT /clips/loop/REAR_20260101_000000.mp4"));
    }

    @Test
    public void lockedGoesBeforeLoopAndNewestFirst() throws IOException {
        clip("loop", "REAR_20260101_000000.mp4", "a", OLD - 2000);
        clip("loop", "REAR_20260101_000100.mp4", "b", OLD - 1000);
        clip("locked", "REAR_20251231_000000.mp4", "c", OLD - 9000);
        uploader().pass(true, gate);
        List<String> puts = new ArrayList<>();
        for (String r : server.requests) if (r.startsWith("PUT ")) puts.add(r.substring(4));
        assertEquals(List.of("/clips/locked/REAR_20251231_000000.mp4",
            "/clips/loop/REAR_20260101_000100.mp4", "/clips/loop/REAR_20260101_000000.mp4"), puts);
    }

    @Test
    public void lockedOnlyModeLeavesLoopClipsAlone() throws IOException {
        clip("loop", "REAR_20260101_000000.mp4", "loop", OLD);
        clip("locked", "REAR_20260101_000100.mp4", "keep", OLD);
        assertEquals(1, uploader().pass(false, gate).uploaded);
        assertNull(stored("loop/REAR_20260101_000000.mp4"));
        assertEquals("keep", stored("locked/REAR_20260101_000100.mp4"));
    }

    @Test
    public void skipsOpenFreshEmptyAndForeignFiles() throws IOException {
        active.add(clip("loop", "REAR_20260101_000000.mp4", "open", OLD));
        clip("loop", "REAR_20260101_000100.mp4", "fresh", System.currentTimeMillis());
        clip("loop", "REAR_20260101_000200.mp4", "", OLD);
        clip("loop", "notes.txt", "x", OLD);
        assertEquals(0, uploader().pass(true, gate).uploaded);
        assertTrue(server.requests.isEmpty());
    }

    @Test
    public void finishedClipsCostNoRequestsOnLaterPasses() throws IOException {
        clip("loop", "REAR_20260101_000000.mp4", "abc", OLD);
        uploader().pass(true, gate);
        server.requests.clear();
        assertEquals(0, uploader().pass(true, gate).uploaded);
        assertTrue(server.requests.isEmpty());
    }

    @Test
    public void resumesFromWhatTheServerHolds() throws IOException {
        clip("loop", "REAR_20260101_000000.mp4", "0123456789", OLD);
        server.partial.put("loop/REAR_20260101_000000.mp4", bytes("0123"));
        uploader().pass(true, gate);
        assertEquals("0123456789", stored("loop/REAR_20260101_000000.mp4"));
        assertEquals(2, server.count("PUT /clips/loop/REAR_20260101_000000.mp4"));
    }

    @Test
    public void clipAlreadyOnTheServerIsNotSentAgain() throws IOException {
        clip("loop", "REAR_20260101_000000.mp4", "abc", OLD);
        server.complete.put("loop/REAR_20260101_000000.mp4", bytes("abc"));
        assertEquals(1, uploader().pass(true, gate).uploaded);
        assertEquals(0, server.count("PUT /clips/loop/REAR_20260101_000000.mp4"));
    }

    /** A clip caught mid-write by a stalled recorder is replaced once it has its full length. */
    @Test
    public void clipThatGrewIsSentAgain() throws IOException {
        clip("loop", "REAR_20260101_000000.mp4", "abc", OLD);
        uploader().pass(true, gate);
        clip("loop", "REAR_20260101_000000.mp4", "abcdefgh", OLD);
        assertEquals(1, uploader().pass(true, gate).uploaded);
        assertEquals("abcdefgh", stored("loop/REAR_20260101_000000.mp4"));
    }

    @Test
    public void lockingAnUploadedClipMovesItOnTheServer() throws IOException {
        File loop = clip("loop", "REAR_20260101_000000.mp4", "abcdef", OLD);
        uploader().pass(true, gate);
        File locked = new File(base, "locked/REAR_20260101_000000.mp4");
        locked.getParentFile().mkdirs();
        assertTrue(loop.renameTo(locked));
        server.requests.clear();
        assertEquals(1, uploader().pass(true, gate).uploaded);
        assertEquals(Collections.singletonList("POST /promote/REAR_20260101_000000.mp4"), server.requests);
        assertEquals("abcdef", stored("locked/REAR_20260101_000000.mp4"));
        assertNull(stored("loop/REAR_20260101_000000.mp4"));
    }

    @Test
    public void wrongTokenFailsThePassAndMarksNothing() throws IOException {
        clip("loop", "REAR_20260101_000000.mp4", "abc", OLD);
        try {
            new ClipUploader(server.url(), "wrong", base, 4, 5000).pass(true, gate);
            fail("expected an IOException");
        } catch (IOException expected) {
        }
        assertTrue(server.complete.isEmpty());
        assertEquals(1, uploader().pass(true, gate).uploaded);
    }

    @Test
    public void unreachableServerThrows() throws IOException {
        clip("loop", "REAR_20260101_000000.mp4", "abc", OLD);
        String url = server.url();
        server.close();
        try {
            new ClipUploader(url, TOKEN, base, 4, 5000).pass(true, gate);
            fail("expected an IOException");
        } catch (IOException expected) {
        }
    }

    @Test
    public void urlWithoutASchemeIsRejected() throws IOException {
        try {
            new ClipUploader("dashcam.example.com", TOKEN, base).pass(true, gate);
            fail("expected an IOException");
        } catch (IOException expected) {
        }
    }

    @Test
    public void cancelledPassReportsWhatIsLeft() throws IOException {
        clip("loop", "REAR_20260101_000000.mp4", "a", OLD);
        clip("loop", "REAR_20260101_000100.mp4", "b", OLD);
        cancelled = true;
        ClipUploader.Result r = uploader().pass(true, gate);
        assertEquals(0, r.uploaded);
        assertEquals(2, r.pending);
    }

    @Test
    public void uploadRecordForgetsClipsThatAreGone() throws IOException {
        File gone = clip("loop", "REAR_20260101_000000.mp4", "abc", OLD);
        clip("loop", "REAR_20260101_000100.mp4", "def", OLD);
        uploader().pass(true, gate);
        assertTrue(gone.delete());
        uploader().pass(true, gate);
        String record = new String(Files.readAllBytes(new File(base, "uploaded.txt").toPath()), StandardCharsets.UTF_8);
        assertFalse(record.contains("REAR_20260101_000000.mp4"));
        assertTrue(record.contains("loop/REAR_20260101_000100.mp4\t3"));
    }

    // ------------------------------------------------------------------
    // TeslaCam layout
    // ------------------------------------------------------------------

    private static final String DAY = "TeslaCam/RecentClips/2026-12-07/";
    private static final String EVENT = "TeslaCam/SavedClips/2026-12-07_15-41-12/";

    private List<String> puts() {
        List<String> puts = new ArrayList<>();
        for (String r : server.requests) {
            if (r.startsWith("PUT /files/") && !puts.contains(r.substring(11))) puts.add(r.substring(11));
        }
        return puts;
    }

    @Test
    public void teslaCamUploadsEventsFirstWithEventJsonLastThenRecentNewestFirst() throws IOException {
        clip(DAY, "2026-12-07_15-37-00-front.mp4", "old", OLD);
        clip(DAY, "2026-12-07_15-38-00-front.mp4", "new", OLD);
        clip(EVENT, "event.json", "{}", OLD);
        clip(EVENT, "2026-12-07_15-40-00-front.mp4", "f", OLD);
        clip(EVENT, "2026-12-07_15-40-00-back.mp4", "b", OLD);
        ClipUploader.Result r = uploader().passTeslaCam(true, gate);
        assertEquals(4, r.uploaded);
        assertEquals(List.of(
            "2026-12-07_15-40-00-front.mp4:0/5",
            "2026-12-07_15-40-00-back.mp4:1/5",
            "event.json:2/5",
            "2026-12-07_15-38-00-front.mp4:3/5",
            "2026-12-07_15-37-00-front.mp4:4/5"), progress);
        assertEquals(List.of(
            EVENT + "2026-12-07_15-40-00-front.mp4", EVENT + "2026-12-07_15-40-00-back.mp4", EVENT + "event.json",
            DAY + "2026-12-07_15-38-00-front.mp4", DAY + "2026-12-07_15-37-00-front.mp4"), puts());
        assertEquals("{}", stored(EVENT + "event.json"));
        assertEquals("new", stored(DAY + "2026-12-07_15-38-00-front.mp4"));
    }

    /** No event.json means clips of the event are still recording, so the folder is not offered yet. */
    @Test
    public void teslaCamHoldsBackAnEventThatIsNotComplete() throws IOException {
        clip(EVENT, "2026-12-07_15-40-00-front.mp4", "f", OLD);
        assertEquals(0, uploader().passTeslaCam(true, gate).uploaded);
        assertTrue(server.requests.isEmpty());
        clip(EVENT, "event.json", "{}", OLD);
        assertEquals(1, uploader().passTeslaCam(true, gate).uploaded);
    }

    @Test
    public void teslaCamLockedOnlyModeLeavesRecentClipsAlone() throws IOException {
        clip(DAY, "2026-12-07_15-37-00-front.mp4", "recent", OLD);
        clip(EVENT, "event.json", "{}", OLD);
        clip(EVENT, "2026-12-07_15-40-00-front.mp4", "f", OLD);
        assertEquals(1, uploader().passTeslaCam(false, gate).uploaded);
        assertNull(stored(DAY + "2026-12-07_15-37-00-front.mp4"));
    }

    @Test
    public void teslaCamIgnoresFilesThatAreNotClips() throws IOException {
        clip(DAY, "2026-12-07_15-37-00-cabin.mp4", "x", OLD);
        clip(DAY, "notes.txt", "x", OLD);
        clip("loop", "REAR_20260101_000000.mp4", "legacy", OLD);
        assertEquals(0, uploader().passTeslaCam(true, gate).uploaded);
        assertTrue(server.requests.isEmpty());
    }

    @Test
    public void teslaCamFinishedFilesCostNoRequestsLater() throws IOException {
        clip(DAY, "2026-12-07_15-37-00-front.mp4", "abc", OLD);
        clip(EVENT, "event.json", "{}", OLD);
        clip(EVENT, "2026-12-07_15-40-00-front.mp4", "f", OLD);
        uploader().passTeslaCam(true, gate);
        server.requests.clear();
        assertEquals(0, uploader().passTeslaCam(true, gate).uploaded);
        assertTrue(server.requests.toString(), server.requests.isEmpty());
    }

    @Test
    public void teslaCamLockingUploadedClipsMovesThemOnTheServer() throws IOException {
        File front = clip(DAY, "2026-12-07_15-40-00-front.mp4", "front", OLD);
        File back = clip(DAY, "2026-12-07_15-40-00-back.mp4", "back", OLD);
        uploader().passTeslaCam(true, gate);

        // The lock moves both on the device and adds a clip the server never had.
        new File(base, EVENT).mkdirs();
        assertTrue(front.renameTo(new File(base, EVENT + front.getName())));
        assertTrue(back.renameTo(new File(base, EVENT + back.getName())));
        clip(EVENT, "2026-12-07_15-41-00-front.mp4", "later", OLD);
        clip(EVENT, "event.json", "{}", OLD);
        server.requests.clear();
        uploader().passTeslaCam(true, gate);

        assertEquals(1, server.count("POST /promote"));
        assertEquals(List.of(EVENT + "2026-12-07_15-41-00-front.mp4", EVENT + "event.json"), puts());
        assertEquals("front", stored(EVENT + "2026-12-07_15-40-00-front.mp4"));
        assertEquals("back", stored(EVENT + "2026-12-07_15-40-00-back.mp4"));
        assertNull(stored(DAY + "2026-12-07_15-40-00-front.mp4"));
    }

    /** The server pruned the recent copy before the lock reached it, so the clip is sent in full. */
    @Test
    public void teslaCamSendsAClipTheServerNoLongerHoldsForPromotion() throws IOException {
        File front = clip(DAY, "2026-12-07_15-40-00-front.mp4", "front", OLD);
        uploader().passTeslaCam(true, gate);
        server.complete.clear();
        new File(base, EVENT).mkdirs();
        assertTrue(front.renameTo(new File(base, EVENT + front.getName())));
        clip(EVENT, "event.json", "{}", OLD);
        uploader().passTeslaCam(true, gate);
        assertEquals("front", stored(EVENT + "2026-12-07_15-40-00-front.mp4"));
    }

    @Test
    public void teslaCamCancelledPassReportsWhatIsLeft() throws IOException {
        clip(DAY, "2026-12-07_15-37-00-front.mp4", "a", OLD);
        clip(DAY, "2026-12-07_15-38-00-front.mp4", "b", OLD);
        cancelled = true;
        ClipUploader.Result r = uploader().passTeslaCam(true, gate);
        assertEquals(0, r.uploaded);
        assertEquals(2, r.pending);
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    /** Speaks just enough HTTP/1.1 to mirror the real server's clip protocol; one request per connection. */
    private static final class FakeServer {
        final Map<String, byte[]> complete = Collections.synchronizedMap(new HashMap<>());
        final Map<String, byte[]> partial = Collections.synchronizedMap(new HashMap<>());
        final List<String> requests = Collections.synchronizedList(new ArrayList<>());
        private final ServerSocket socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());

        FakeServer() throws IOException {
            Thread t = new Thread(() -> {
                while (!socket.isClosed()) {
                    try (Socket s = socket.accept()) {
                        serve(s);
                    } catch (IOException ignored) {
                    }
                }
            });
            t.setDaemon(true);
            t.start();
        }

        String url() {
            return "http://127.0.0.1:" + socket.getLocalPort();
        }

        void close() throws IOException {
            socket.close();
        }

        int count(String request) {
            return Collections.frequency(requests, request);
        }

        @SuppressWarnings("deprecation")
        private void serve(Socket s) throws IOException {
            DataInputStream in = new DataInputStream(s.getInputStream());
            String requestLine = in.readLine();
            if (requestLine == null) return;
            Map<String, String> headers = new HashMap<>();
            for (String line = in.readLine(); line != null && !line.isEmpty(); line = in.readLine()) {
                int colon = line.indexOf(':');
                headers.put(line.substring(0, colon).toLowerCase(java.util.Locale.ROOT), line.substring(colon + 1).trim());
            }
            byte[] body = new byte[Integer.parseInt(headers.getOrDefault("content-length", "0"))];
            in.readFully(body);
            String[] parts = requestLine.split(" ");
            String method = parts[0];
            String path = parts[1];
            requests.add(method + " " + path);

            int code;
            String replyBody = "";
            Map<String, String> reply = new HashMap<>();
            if (!("Bearer " + TOKEN).equals(headers.get("authorization"))) {
                code = 401;
            } else if (method.equals("POST") && path.equals("/promote")) {
                String json = new String(body, StandardCharsets.UTF_8);
                java.util.regex.Matcher ev = java.util.regex.Pattern.compile("\"event\":\"([^\"]+)\"").matcher(json);
                ev.find();
                List<String> missing = new ArrayList<>();
                java.util.regex.Matcher names = java.util.regex.Pattern.compile("\"([^\"]+\\.mp4)\"").matcher(json);
                while (names.find()) {
                    String name = names.group(1);
                    byte[] recent = complete.remove("TeslaCam/RecentClips/" + name.substring(0, 10) + "/" + name);
                    if (recent == null) missing.add("\"" + name + "\"");
                    else complete.put("TeslaCam/SavedClips/" + ev.group(1) + "/" + name, recent);
                }
                replyBody = "{\"missing\": [" + String.join(", ", missing) + "]}";
                code = 200;
            } else if (method.equals("POST") && path.startsWith("/promote/")) {
                String name = path.substring("/promote/".length());
                byte[] loop = complete.remove("loop/" + name);
                if (loop != null) complete.put("locked/" + name, loop);
                code = complete.containsKey("locked/" + name) ? 200 : 404;
            } else if (path.startsWith("/clips/") || path.startsWith("/files/")) {
                String key = path.substring("/clips/".length());
                if (method.equals("HEAD")) {
                    byte[] done = complete.get(key);
                    byte[] part = partial.get(key);
                    code = done != null ? 200 : 404;
                    if (done != null) reply.put("Upload-Length", "" + done.length);
                    reply.put("Upload-Offset", "" + (done != null ? done.length : part != null ? part.length : 0));
                } else {
                    long offset = Long.parseLong(headers.get("upload-offset"));
                    long total = Long.parseLong(headers.get("upload-length"));
                    byte[] part = offset == 0 ? new byte[0] : partial.getOrDefault(key, new byte[0]);
                    if (offset != part.length) {
                        code = 409;
                        reply.put("Upload-Offset", "" + part.length);
                    } else {
                        ByteArrayOutputStream joined = new ByteArrayOutputStream();
                        joined.write(part);
                        joined.write(body);
                        if (joined.size() == total) {
                            partial.remove(key);
                            complete.put(key, joined.toByteArray());
                            code = 201;
                        } else {
                            partial.put(key, joined.toByteArray());
                            code = 204;
                        }
                    }
                }
            } else {
                code = 404;
            }

            StringBuilder sb = new StringBuilder("HTTP/1.1 " + code + " X\r\nContent-Length: " + replyBody.length()
                + "\r\nConnection: close\r\n");
            for (Map.Entry<String, String> e : reply.entrySet()) {
                sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
            OutputStream out = s.getOutputStream();
            out.write(sb.append("\r\n").append(replyBody).toString().getBytes(StandardCharsets.US_ASCII));
            out.flush();
        }
    }

    @Test
    public void fakeServerRoundTripsBytes() throws IOException {
        clip("locked", "REAR_20260101_000000.mp4", "\u0001\u0002\u0003\u0004\u0005", OLD);
        uploader().pass(false, gate);
        assertArrayEquals(new byte[]{1, 2, 3, 4, 5}, server.complete.get("locked/REAR_20260101_000000.mp4"));
    }
}

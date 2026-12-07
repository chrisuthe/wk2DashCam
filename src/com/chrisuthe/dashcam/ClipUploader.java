package com.chrisuthe.dashcam;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Pushes closed clips to the clip server (server/dashcam_server.py) in resumable chunks.
 * Chunks keep each request small enough for a reverse proxy's body limits and let a
 * dropped connection pick up where it stopped. Plain java.io and java.net only, so it
 * can be exercised off-device.
 */
final class ClipUploader {
    static final int CHUNK_BYTES = 4 << 20;
    // A clip that was written to this recently may still be open in a recorder.
    static final long SETTLE_MS = 5000;
    private static final String DONE_FILE = "uploaded.txt";
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]*\\.mp4");

    interface Gate {
        boolean cancelled();

        /** True while a recorder still has the clip open. */
        boolean isActive(File clip);

        void onUploading(File clip);
    }

    static final class Result {
        final int uploaded;
        final int pending;

        Result(int uploaded, int pending) {
            this.uploaded = uploaded;
            this.pending = pending;
        }
    }

    private static final class Clip {
        final String kind;
        final File file;
        final long length;

        Clip(String kind, File file) {
            this.kind = kind;
            this.file = file;
            this.length = file.length();
        }

        String key() {
            return kind + "/" + file.getName();
        }
    }

    private final String baseUrl;
    private final String token;
    private final File base;
    private final int chunkBytes;
    private final long settleMs;
    // "kind/name" -> size the server holds, so finished clips cost no request per pass.
    private final Map<String, Long> done = new HashMap<>();

    ClipUploader(String baseUrl, String token, File base) {
        this(baseUrl, token, base, CHUNK_BYTES, SETTLE_MS);
    }

    ClipUploader(String baseUrl, String token, File base, int chunkBytes, long settleMs) {
        String url = baseUrl.trim();
        while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        this.baseUrl = url;
        this.token = token.trim();
        this.base = base;
        this.chunkBytes = chunkBytes;
        this.settleMs = settleMs;
    }

    /**
     * Uploads locked clips, then loop clips if includeLoop, newest first so the most
     * recent footage is safe soonest. Stops at the first failure by throwing.
     */
    Result pass(boolean includeLoop, Gate gate) throws IOException {
        if (!baseUrl.startsWith("http://") && !baseUrl.startsWith("https://")) {
            throw new IOException("server URL must start with http:// or https://");
        }
        loadDone();
        List<Clip> todo = new ArrayList<>();
        collect("locked", gate, todo);
        if (includeLoop) collect("loop", gate, todo);

        int uploaded = 0;
        for (int i = 0; i < todo.size(); i++) {
            if (gate.cancelled()) return new Result(uploaded, todo.size() - i);
            Clip c = todo.get(i);
            gate.onUploading(c.file);
            if (promote(c) || upload(c, gate)) {
                markDone(c);
                uploaded++;
            }
        }
        return new Result(uploaded, 0);
    }

    private void collect(String kind, Gate gate, List<Clip> todo) {
        File[] files = new File(base, kind).listFiles();
        if (files == null) return;
        long now = System.currentTimeMillis();
        List<Clip> found = new ArrayList<>();
        for (File f : files) {
            if (!NAME.matcher(f.getName()).matches() || gate.isActive(f)) continue;
            if (Math.abs(now - f.lastModified()) < settleMs) continue;
            Clip c = new Clip(kind, f);
            // A size mismatch means the clip grew after an earlier upload, so it goes again.
            if (c.length == 0 || Long.valueOf(c.length).equals(done.get(c.key()))) continue;
            found.add(c);
        }
        found.sort((a, b) -> Long.compare(b.file.lastModified(), a.file.lastModified()));
        todo.addAll(found);
    }

    /** A locked clip the server already holds as a loop clip is moved there instead of sent again. */
    private boolean promote(Clip c) throws IOException {
        if (!c.kind.equals("locked")) return false;
        if (!Long.valueOf(c.length).equals(done.get("loop/" + c.file.getName()))) return false;
        HttpURLConnection conn = open("POST", "/promote/" + c.file.getName());
        conn.setDoOutput(true);
        conn.setFixedLengthStreamingMode(0);
        conn.getOutputStream().close();
        int code = conn.getResponseCode();
        finish(conn);
        if (code == 401 || code == 403) throw new IOException("server refused the token");
        return code == 200;
    }

    /** Returns false if the clip vanished before it could be read, e.g. pruned. */
    private boolean upload(Clip c, Gate gate) throws IOException {
        String path = "/clips/" + c.kind + "/" + c.file.getName();
        RandomAccessFile in;
        try {
            in = new RandomAccessFile(c.file, "r");
        } catch (FileNotFoundException e) {
            return false;
        }
        try {
            HttpURLConnection head = open("HEAD", path);
            int code = head.getResponseCode();
            long offset = longHeader(head, "Upload-Offset");
            long remoteLength = longHeader(head, "Upload-Length");
            finish(head);
            if (code == 401 || code == 403) throw new IOException("server refused the token");
            if (code != 200 && code != 404) throw new IOException("HEAD " + path + ": HTTP " + code);
            if (code == 200 && remoteLength == c.length) return true;
            if (code == 200 || offset < 0 || offset >= c.length) offset = 0;

            byte[] buf = new byte[(int) Math.min(chunkBytes, c.length)];
            int conflicts = 0;
            while (offset < c.length) {
                if (gate.cancelled()) throw new InterruptedIOException("cancelled");
                int n = (int) Math.min(buf.length, c.length - offset);
                in.seek(offset);
                in.readFully(buf, 0, n);

                HttpURLConnection put = open("PUT", path);
                put.setDoOutput(true);
                put.setFixedLengthStreamingMode(n);
                put.setRequestProperty("Content-Type", "application/octet-stream");
                put.setRequestProperty("Upload-Offset", Long.toString(offset));
                put.setRequestProperty("Upload-Length", Long.toString(c.length));
                try (OutputStream out = put.getOutputStream()) {
                    out.write(buf, 0, n);
                }
                int putCode = put.getResponseCode();
                long held = longHeader(put, "Upload-Offset");
                finish(put);
                if (putCode == 201 || putCode == 204) {
                    offset += n;
                    conflicts = 0;
                } else if (putCode == 409 && ++conflicts <= 2) {
                    // The server holds a different amount than we assumed; carry on from there.
                    offset = held > 0 && held < c.length ? held : 0;
                } else {
                    throw new IOException("PUT " + path + ": HTTP " + putCode);
                }
            }
            return true;
        } finally {
            in.close();
        }
    }

    private HttpURLConnection open(String method, String path) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(baseUrl + path).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(15_000);
        conn.setReadTimeout(60_000);
        conn.setRequestProperty("Authorization", "Bearer " + token);
        return conn;
    }

    /** Reads the reply to its end so the connection can be reused for the next request. */
    private static void finish(HttpURLConnection conn) {
        try {
            InputStream body = conn.getResponseCode() >= 400 ? conn.getErrorStream() : conn.getInputStream();
            if (body == null) return;
            byte[] skip = new byte[1024];
            while (body.read(skip) >= 0) {
            }
            body.close();
        } catch (IOException ignored) {
        }
    }

    private static long longHeader(HttpURLConnection conn, String name) {
        String v = conn.getHeaderField(name);
        if (v == null) return -1;
        try {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private void loadDone() throws IOException {
        done.clear();
        File file = new File(base, DONE_FILE);
        if (!file.exists()) return;
        boolean stale = false;
        for (String line : Files.readAllLines(file.toPath(), StandardCharsets.UTF_8)) {
            int tab = line.indexOf('\t');
            if (tab <= 0) continue;
            String key = line.substring(0, tab);
            long size;
            try {
                size = Long.parseLong(line.substring(tab + 1).trim());
            } catch (NumberFormatException e) {
                continue;
            }
            // A loop entry outlives its file while the clip sits in locked/, so it can be promoted.
            boolean live = new File(base, key).exists()
                || (key.startsWith("loop/") && new File(base, "locked/" + key.substring(5)).exists());
            if (live) done.put(key, size);
            else stale = true;
        }
        if (!stale) return;
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Long> e : done.entrySet()) {
            sb.append(e.getKey()).append('\t').append(e.getValue()).append('\n');
        }
        File tmp = new File(base, DONE_FILE + ".tmp");
        Files.write(tmp.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
        if (!tmp.renameTo(file)) tmp.delete();
    }

    private void markDone(Clip c) throws IOException {
        done.put(c.key(), c.length);
        try (FileOutputStream out = new FileOutputStream(new File(base, DONE_FILE), true)) {
            out.write((c.key() + "\t" + c.length + "\n").getBytes(StandardCharsets.UTF_8));
        }
    }
}

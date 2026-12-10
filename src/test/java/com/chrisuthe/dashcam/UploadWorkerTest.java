package com.chrisuthe.dashcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowNetworkCapabilities;
import org.robolectric.shadows.ShadowNotificationManager;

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
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** Verifies upload progress and completion notifications posted by UploadWorker. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class UploadWorkerTest {
    private static final String TOKEN = "test-token";
    private static final long OLD = System.currentTimeMillis() - 60_000;

    private Context ctx;
    private NotificationManager nm;
    private ShadowNotificationManager shadowNm;
    private File storageDir;
    private StubServer server;

    @Before
    public void setUp() throws IOException {
        ctx = RuntimeEnvironment.getApplication();
        nm = ctx.getSystemService(NotificationManager.class);
        shadowNm = shadowOf(nm);
        server = new StubServer();

        // Configure unmetered internet so UploadWorker attempts uploads.
        ConnectivityManager cm = ctx.getSystemService(ConnectivityManager.class);
        NetworkCapabilities caps = ShadowNetworkCapabilities.newInstance();
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
        shadowOf(cm).setNetworkCapabilities(cm.getActiveNetwork(), caps);

        DvrSettings.prefs(ctx).edit()
            .putInt("upload_mode", DvrSettings.UPLOAD_ALL)
            .putBoolean("upload_any_network", true)
            .putBoolean("dvr_teslacam", false)
            .putString("upload_url", server.url())
            .putString("upload_token", TOKEN)
            .apply();

        storageDir = DvrSettings.load(ctx).storageDir(ctx);
        deleteTree(storageDir);
    }

    @After
    public void tearDown() throws IOException {
        server.close();
        deleteTree(storageDir);
    }

    private void addClip(String kind, String name, String body) throws IOException {
        File dir = new File(storageDir, kind);
        dir.mkdirs();
        File f = new File(dir, name);
        Files.write(f.toPath(), body.getBytes(StandardCharsets.US_ASCII));
        assertTrue(f.setLastModified(OLD));
    }

    @Test
    public void postsUploadingThenAllUploadedNotifications() throws IOException {
        addClip("locked", "FRONT_20260101_000100.mp4", "aaa");
        addClip("loop", "REAR_20260101_000000.mp4", "bbb");

        List<Notification> duringUpload = new ArrayList<>();
        server.onPut = () -> {
            Notification active = shadowNm.getNotification(UploadWorker.NOTIFICATION_ID);
            if (active != null) duringUpload.add(active);
        };

        UploadWorker worker = new UploadWorker(ctx, () -> null);
        worker.runPass();

        // Channel created at low importance.
        NotificationChannel ch = nm.getNotificationChannel(UploadWorker.CHANNEL);
        assertNotNull(ch);
        assertEquals(NotificationManager.IMPORTANCE_LOW, ch.getImportance());

        // While uploading, an ongoing progress notification was shown for each clip.
        assertEquals(2, duringUpload.size());
        assertEquals("Uploading clips (1/2)", duringUpload.get(0).extras.getString(Notification.EXTRA_TITLE));
        assertEquals("FRONT_20260101_000100.mp4", duringUpload.get(0).extras.getString(Notification.EXTRA_TEXT));
        assertTrue((duringUpload.get(0).flags & Notification.FLAG_ONGOING_EVENT) != 0);
        assertEquals("Uploading clips (2/2)", duringUpload.get(1).extras.getString(Notification.EXTRA_TITLE));
        assertEquals("REAR_20260101_000000.mp4", duringUpload.get(1).extras.getString(Notification.EXTRA_TEXT));

        // Once all clips finished, the same notification becomes the dismissible completion notice.
        Notification done = shadowNm.getNotification(UploadWorker.NOTIFICATION_ID);
        assertNotNull(done);
        assertEquals("All clips uploaded", done.extras.getString(Notification.EXTRA_TITLE));
        assertTrue(done.extras.getString(Notification.EXTRA_TEXT).startsWith("2 clips uploaded"));
        assertEquals(0, done.flags & Notification.FLAG_ONGOING_EVENT);
        assertTrue((done.flags & Notification.FLAG_AUTO_CANCEL) != 0);

        // Stopping after completion leaves the "All clips uploaded" notification visible.
        worker.stop();
        assertNotNull(shadowNm.getNotification(UploadWorker.NOTIFICATION_ID));
    }

    @Test
    public void postsNoNotificationWhenNothingToUpload() {
        UploadWorker worker = new UploadWorker(ctx, () -> null);
        worker.runPass();
        assertNull(shadowNm.getNotification(UploadWorker.NOTIFICATION_ID));
    }

    @Test
    public void cancelsUploadingNotificationOnFailure() throws IOException {
        addClip("locked", "FRONT_20260101_000100.mp4", "aaa");
        server.putStatus.set(500);

        UploadWorker worker = new UploadWorker(ctx, () -> null);
        worker.runPass();

        assertNull(shadowNm.getNotification(UploadWorker.NOTIFICATION_ID));
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteTree(c);
        }
        f.delete();
    }

    /** Minimal HTTP server that accepts HEAD/PUT and runs a hook during each PUT. */
    private static final class StubServer {
        private final ServerSocket socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        final AtomicInteger putStatus = new AtomicInteger(201);
        volatile Runnable onPut;

        StubServer() throws IOException {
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

        @SuppressWarnings("deprecation")
        private void serve(Socket s) throws IOException {
            DataInputStream in = new DataInputStream(s.getInputStream());
            String line = in.readLine();
            if (line == null) return;
            int contentLen = 0;
            for (String h = in.readLine(); h != null && !h.isEmpty(); h = in.readLine()) {
                if (h.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:")) {
                    contentLen = Integer.parseInt(h.substring(15).trim());
                }
            }
            if (contentLen > 0) in.readFully(new byte[contentLen]);

            String method = line.split(" ")[0];
            int code;
            if (method.equals("HEAD")) {
                code = 404;
            } else {
                Runnable hook = onPut;
                if (hook != null) hook.run();
                code = putStatus.get();
            }
            OutputStream out = s.getOutputStream();
            out.write(("HTTP/1.1 " + code + " X\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
            out.flush();
        }
    }
}

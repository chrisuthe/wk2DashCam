package com.chrisuthe.dashcam;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.util.Size;

import java.util.ArrayList;
import java.util.List;

public class CameraInfoModel {
    public enum Role {
        FRONT("FRONT"),
        REAR("REAR"),
        LEFT("LEFT"),
        RIGHT("RIGHT");

        public final String label;
        Role(String label) { this.label = label; }
    }

    public static class CamEntry {
        public final String id;
        public final String facing;
        public final boolean isExternal;
        public final Size bestSize;

        public CamEntry(String id, String facing, boolean isExternal, Size bestSize) {
            this.id = id;
            this.facing = facing;
            this.isExternal = isExternal;
            this.bestSize = bestSize;
        }

        /** Analog video has non-square pixels: 720x480 is meant to be shown 4:3. */
        public float displayAspect() {
            if (!isExternal || bestSize == null) return 4f / 3f;
            return (float) bestSize.getWidth() / bestSize.getHeight();
        }

        public String summary() {
            String sz = bestSize != null ? (bestSize.getWidth() + "x" + bestSize.getHeight()) : "unknown";
            return "CAM " + id + " (" + facing + ", " + sz + ")";
        }
    }

    static final String PREFS = "wk2_dashcam_prefs";

    public static List<CamEntry> enumerate(CameraManager cm) {
        List<CamEntry> list = new ArrayList<>();
        try {
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics cc = cm.getCameraCharacteristics(id);
                Integer lf = cc.get(CameraCharacteristics.LENS_FACING);
                boolean ext = (lf != null && lf == CameraCharacteristics.LENS_FACING_EXTERNAL);
                String facing = "UNKNOWN";
                if (lf != null) {
                    if (lf == CameraCharacteristics.LENS_FACING_EXTERNAL) facing = "USB/EXT";
                    else if (lf == CameraCharacteristics.LENS_FACING_BACK) facing = "BACK";
                    else if (lf == CameraCharacteristics.LENS_FACING_FRONT) facing = "FRONT";
                }
                StreamConfigurationMap map = cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                Size best = pickBestPreviewSize(map, ext);
                list.add(new CamEntry(id, facing, ext, best));
            }
        } catch (Throwable ignored) {
        }
        return list;
    }

    public static Size pickBestPreviewSize(StreamConfigurationMap map, boolean isExternal) {
        if (map == null) return new Size(1024, 768);
        Size[] sizes = map.getOutputSizes(SurfaceTexture.class);
        if (sizes == null || sizes.length == 0) return new Size(1024, 768);
        if (!isExternal) {
            // The built-in analog inputs list every size under the sun; 720x480 is what the
            // decoder really delivers and what the stock recorder opens.
            for (Size s : sizes) {
                if (s.getWidth() == 720 && s.getHeight() == 480) return s;
            }
            for (Size s : sizes) {
                if (s.getWidth() == 1024 && s.getHeight() == 768) return s;
            }
        }
        int maxW = isExternal ? 1920 : 1280;
        int maxH = isExternal ? 1080 : 720;
        Size best = sizes[0];
        long bestArea = 0;
        for (Size s : sizes) {
            long area = (long) s.getWidth() * s.getHeight();
            if (s.getWidth() <= maxW && s.getHeight() <= maxH && area > bestArea) {
                bestArea = area;
                best = s;
            }
        }
        return best;
    }

    public static String getAssignedCamera(Context ctx, Role role, List<CamEntry> available) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (sp.contains("role_" + role.name())) {
            String val = sp.getString("role_" + role.name(), "");
            return val.isEmpty() ? null : val;
        }
        // Smart defaults on first run: REAR -> "12" (WK2 TP9963), FRONT -> first USB/EXT camera
        if (role == Role.REAR) {
            for (CamEntry c : available) {
                if ("12".equals(c.id)) return "12";
            }
        } else if (role == Role.FRONT) {
            for (CamEntry c : available) {
                if (c.isExternal) return c.id;
            }
        }
        return null;
    }

    public static void setAssignedCamera(Context ctx, Role role, String camId) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        sp.edit().putString("role_" + role.name(), camId == null ? "" : camId).apply();
    }
}

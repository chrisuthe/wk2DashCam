package com.chrisuthe.dashcam;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        if (!DvrSettings.load(ctx).autostart) return;
        ctx.startForegroundService(
            new Intent(ctx, DashcamService.class).setAction(DashcamService.ACTION_START));
    }
}

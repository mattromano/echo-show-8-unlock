package com.echocam;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import java.io.File;

/** Restarts the camera server after a reboot, but only if it was left running (the "enabled" flag). */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        if (new File(ctx.getFilesDir(), CamService.ENABLED_FLAG).exists()) {
            ctx.startService(new Intent(ctx, CamService.class));
        }
    }
}

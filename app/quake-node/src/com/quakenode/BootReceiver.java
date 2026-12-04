package com.quakenode;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Restarts the sensor after a reboot or an app update. */
public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context ctx, Intent intent) { NodeService.start(ctx); }
}

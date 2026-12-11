package com.livingroomtv;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Starts HubService after a reboot or an app update. */
public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) { HubService.start(c); }
}

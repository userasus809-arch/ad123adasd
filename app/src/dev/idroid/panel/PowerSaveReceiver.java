// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * The tap target of the background-power-saving prompt. Backgrounding the guest's foreground
 * app is only ever done as this explicit user action — never automatically from mixed PCM
 * audio, which has no application identity and could belong to a video or a game.
 *
 * Not exported: the pending intent that reaches it is sent by this same package.
 */
public final class PowerSaveReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent intent) {
        if (intent == null || !BackgroundPowerSave.ACTION_SLEEP.equals(intent.getAction())) return;
        BackgroundPowerSave.confirmSleepFromNotification(c.getApplicationContext());
    }
}

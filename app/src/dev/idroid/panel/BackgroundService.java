// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

/**
 * Keeps the app's process, and with it iOS, running while the app is not on the screen: a
 * foreground service with a quiet notification. Without it the system ended the process
 * soon after the user went elsewhere (seen on the Galaxy S24 Ultra), so iOS's timers and
 * notifications stopped, and the next visit booted iOS again. Started once a boot has the
 * system running, while the app is in the foreground (a background start is refused), and
 * stopped when the system ends: a failed boot, its end, a shut down or a device switch.
 */
public final class BackgroundService extends Service {
    static final String STOP_ON_REMOVE = "stopPhoneOnTaskRemoval";
    private static final String CHANNEL = "running";
    private static final int NOTIFICATION = 2;

    private static volatile BackgroundService running;

    // Android's ring/silent switch is iOS's ring/silent toggle. Observe it for the whole
    // guest session, from the service (application context): the panel Activity can be
    // destroyed — e.g. swiped away from Recents with shut-down-on-removal off — while the
    // guest keeps playing. An Activity-owned receiver stopped following it in that case.
    private android.content.BroadcastReceiver ringerMode;
    private boolean ringerRegistered;

    static void start(Context c) {
        try {
            c.startForegroundService(new Intent(c, BackgroundService.class));
        } catch (RuntimeException e) {  // ForegroundServiceStartNotAllowedException, and the like
            Log.w("iDroid", "cannot keep iOS running in the background", e);
        }
    }

    /** The system has ended: the notification goes, and the process is no longer held. */
    static void stop() {
        BackgroundService s = running;
        if (s != null) s.stopSelf();
    }

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(AppLanguage.wrap(base));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        running = this;
        CharSequence title = Device.current(this).words(getString(R.string.running_title));
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, getString(R.string.running_channel),
                NotificationManager.IMPORTANCE_LOW));  // (MIN makes the system add a louder notice)
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle(title)
                .setContentText(getString(R.string.running_text))
                .setContentIntent(open)
                .setOngoing(true)
                .build();
        startForeground(NOTIFICATION, n);
        startRingerWatch();
        // Not restarted by the system: a new process has no system running until a boot.
        return START_NOT_STICKY;
    }

    private void startRingerWatch() {
        if (ringerRegistered) return;
        final Context app = getApplicationContext();
        ringerMode = new android.content.BroadcastReceiver() {
            @Override
            public void onReceive(Context c, android.content.Intent intent) {
                boolean ring = ((android.media.AudioManager) c.getSystemService(
                        Context.AUDIO_SERVICE)).getRingerMode()
                        == android.media.AudioManager.RINGER_MODE_NORMAL;
                // Remember for the connect handshake and deliver over a control-only
                // socket: neither needs a panel Activity to be on screen.
                android.util.Log.i("iDroidRinger", "service receiver: RINGER_MODE_CHANGED ring=" + ring
                        + " (panel in background, guest audio alive)");
                PanelLink.ringerChanged(app, ring);
            }
        };
        android.content.IntentFilter filter =
                new android.content.IntentFilter(android.media.AudioManager.RINGER_MODE_CHANGED_ACTION);
        if (Build.VERSION.SDK_INT >= 33)
            registerReceiver(ringerMode, filter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(ringerMode, filter);
        ringerRegistered = true;
        // Seed the remembered position from the phone at session start. The guest's next
        // connect handshake carries it even if Android's mode has not changed since.
        boolean ring = ((android.media.AudioManager) app.getSystemService(Context.AUDIO_SERVICE))
                .getRingerMode() == android.media.AudioManager.RINGER_MODE_NORMAL;
        PanelLink.rememberRinger(ring);
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // Settings has its own task. Removing it must never end the guest.
        if (rootIntent == null || !new android.content.ComponentName(this, MainActivity.class)
                .equals(rootIntent.getComponent()) || Device.current(this) != Device.PHONE
                || !getSharedPreferences("panel", MODE_PRIVATE).getBoolean(STOP_ON_REMOVE, false)) return;
        int removed = Kernel.generation();
        Context app = getApplicationContext();
        new Thread(() -> {
            synchronized (Kernel.class) {
                if (running != this || Kernel.generation() != removed
                        || Device.current(app) != Device.PHONE || DownloadService.running() || Installer.busy()
                        || !app.getSharedPreferences("panel", MODE_PRIVATE).getBoolean(STOP_ON_REMOVE, false)) return;
                // The callback can arrive after the user already reopened the panel.
                try {
                    android.app.ActivityManager am = app.getSystemService(android.app.ActivityManager.class);
                    for (android.app.ActivityManager.AppTask task : am.getAppTasks()) {
                        Intent base = task.getTaskInfo().baseIntent;
                        if (base == null || rootIntent.getComponent().equals(base.getComponent())) return;
                    }
                } catch (RuntimeException e) {
                    return;  // Cannot verify that the panel is gone.
                }
                // A reattached guest has no BootStats. Verify its live panel under the boot lock.
                if (Kernel.stats == null && !Kernel.panelAnswers(app)) return;
                if (new InstallJobs(Device.PHONE.home(app)).guestBusy()) return;
                Kernel.restart(app);  // stops and waits for disconnect, the next launch boots
            }
        }, "removed-panel").start();
    }

    @Override
    public void onDestroy() {
        // Paired with startRingerWatch: only unregister what this service registered.
        if (ringerRegistered) {
            unregisterReceiver(ringerMode);
            ringerMode = null;
            ringerRegistered = false;
        }
        if (running == this) running = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}

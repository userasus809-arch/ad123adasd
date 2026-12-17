// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

/**
 * Optional power saving for background guest playback. The Android-side speaker is a single
 * mixed PCM stream with no application identity: it cannot tell a background-capable music
 * player from a video or a game. So we never background the guest automatically based on audio
 * duration. When the panel goes to the Android side while audio was already playing, we raise a
 * notification; TAPPING IT IS THE USER'S EXPLICIT ACTION that sends a guest HOME (backgrounding
 * the foreground app so iOS suspends its UI renders) followed by an IDSL display-power sleep.
 * Audio keeps playing over the independent AudioLink. The user is always in control: no tap,
 * no HOME, no mis-backgrounding of an unrelated app.
 *
 * Ownership of a sleep is persisted, not a process-local generation: the Android app process
 * can die while a dimmed guest survives, and the replacement process must still wake it on
 * reattach. The stable key is the panel socket path, which identifies that guest across a
 * reattach even though Kernel.boot advances its generation. A wake is never gated by the
 * preference's current value, the away latch, or the generation — once we dimmed a guest we
 * owe it a wake, even if the option was switched off in between.
 *
 * Ownership is recorded BEFORE the sleep is written, and synchronously (commit), so a process
 * killed after IDSL reaches the guest still owes a wake. Every power request carries an ordered
 * version. For EVERY outstanding sleep we issue a NEWER ordered wake on return — even when the
 * first POWER read already says on — and we do not discharge ownership until that wake is
 * confirmed. A sleep that lands late on the guest's input thread is therefore always superseded,
 * and an unconfirmed sleep can never leave the returned panel dark. Sleep and wake share one
 * lock for the same reason.
 */
final class BackgroundPowerSave {
    private static final String TAG = "iDroidPowerSave";
    /** Opt-in preference: show the power-saving prompt when the panel goes to the Android side. */
    static final String ENABLED = "backgroundPowerSave";
    /** Second, narrower opt-in: "I only listen to music in the guest, never play games or
     *  watch video" — an explicit, informed pre-authorisation to background the app without a
     *  prompt. Off by default; the prompt/tap mode above is the recommended default. */
    static final String AUTO_MUSIC_ONLY = "backgroundPowerAutoMusicOnly";
    /** Persisted owner: panel socket path of a guest this feature put to sleep. */
    private static final String DIMMED_PATH = "powerSaveDimmedPath";
    /** Explicit user action: tapping the prompt (notification) backgrounds + sleeps the guest. */
    static final String ACTION_SLEEP = "dev.idroid.panel.POWER_SAVE_SLEEP";
    private static final String CHANNEL = "powersave";
    private static final int NOTIFICATION = 0x5053;

    /** Playback must already be underway when the user leaves; audio starting afterwards
     *  (a game alerted, a video was opened) must not raise the prompt behind their back. */
    private static final long MIN_PLAYBACK_MS = 3000L;
    /** A track that began right as the user left still counts: re-check within this window. */
    private static final long PLAYBACK_WAIT_MS = 30000L;
    /** Delay between re-checks while a track builds up to MIN_PLAYBACK_MS. */
    private static final long PLAYBACK_RECHECK_MS = 2000L;
    /** Bounded wake retry while the panel is visible but the guest was briefly unreachable. */
    private static final int WAKE_RETRY_MAX = 6;
    private static final long WAKE_RETRY_MS = 800L;
    /** A POWER readback can see the stale "on" state before a queued sleep is consumed on the
     *  guest's input thread. Wait past that input window and read again before discharging
     *  ownership, so a late sleep either lands here (and is dropped by the newer wake seq) or
     *  is observed as off, in which case ownership is kept and the wake is retried. */
    private static final long WAKE_SETTLE_MS = 700L;

    private static final android.os.Handler MAIN =
            new android.os.Handler(android.os.Looper.getMainLooper());
    /** Serialises the screen-state read and the power write so sleep/wake cannot interleave. */
    private static final Object ACTION_LOCK = new Object();
    private static volatile Runnable pendingSleep;
    private static volatile Runnable pendingWakeRetry;
    private static volatile int wakeAttempt;
    // Several "left the panel" callbacks fire for one Android switch. Collapse them into one
    // prompt and one wake; safe to call from onPause/onWindowFocusChanged/onStop together.
    private static volatile boolean backgroundRequested;
    /** When this stretch of "gone to Android" began, for the bounded playback wait. */
    private static volatile long backgroundSinceMs;
    /** Monotonic token for the current background transition. Incremented whenever the user
     *  returns to the panel or the option changes, so a worker that slept through a blocking
     *  read can detect, immediately before issuing HOME, that its transition was superseded. */
    private static volatile long transitionGeneration;
    /** Identity of the exact playback run that was active when this transition left the panel
     *  (AudioLink's activeSinceMs). A prompt or confirm is honoured only while this same run is
     *  still the live one: a later alert or a different track cannot inherit an old prompt. */
    private static volatile long capturedRunStartMs;

    private static long nextGeneration() {
        return ++transitionGeneration;
    }

    private BackgroundPowerSave() {}

    private static android.content.SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("panel", Context.MODE_PRIVATE);
    }

    static boolean enabled(Context c) {
        return prefs(c).getBoolean(ENABLED, false);
    }

    /** The narrower auto mode, only meaningful together with the main switch. */
    static boolean autoMusicOnly(Context c) {
        return enabled(c) && prefs(c).getBoolean(AUTO_MUSIC_ONLY, false);
    }

    static void setEnabled(Context c, boolean on) {
        prefs(c).edit().putBoolean(ENABLED, on).apply();
        // An option change invalidates any sleep still in preparation. Advance the generation
        // under the same lock applySleep uses so a worker past its blocking read aborts.
        synchronized (ACTION_LOCK) {
            nextGeneration();
        }
        if (!on) cancelPrompt(c);
        Log.i(TAG, "enabled=" + on);
    }

    private static String currentPath(Context c) {
        java.io.File p = PanelLink.socketPath(c);
        return p == null ? null : p.getAbsolutePath();
    }

    /**
     * The panel is leaving for Android. Defer a little: a quick switch back (or a rotation)
     * should not flash a prompt, and the audio reader needs a moment to settle.
     *
     * Only the iPhone option exposes this switch, and it must not reach iPad/Mac guests that
     * have no way to disable it, so the device is checked both here and on the worker.
     *
     * We capture whether the guest was already playing at the moment of leaving. Requiring
     * playback to predate the switch means audio that starts after the switch cannot raise a
     * prompt that would background a game or video the user just opened.
     */
    static void onBackground(final Context c) {
        if (Device.current(c) != Device.PHONE) return;
        // Whichever "gone to Android" callback arrives first wins; the rest are no-ops until
        // the matching onForeground.
        if (backgroundRequested) return;
        backgroundRequested = true;
        backgroundSinceMs = android.os.SystemClock.uptimeMillis();
        final long generation = nextGeneration();
        // Bind this whole transition to the playback run that was live at the moment of
        // leaving. Every later stage (delayed check, notification tap, HOME) verifies the
        // run is unchanged, so a subsequent alert or a replacement track cannot ride in on
        // a prompt that was raised for different audio.
        capturedRunStartMs = AudioLink.currentPlaybackRunMs();
        cancelPending();
        cancelWakeRetry();
        if (!enabled(c)) return;
        if (capturedRunStartMs <= 0) {
            Log.i(TAG, "no playback when leaving; skip power save prompt");
            return;
        }
        queueSleepCheck(c, 1200, generation);
    }

    /**
     * Checks once whether playback that predates the switch has run long enough to justify
     * offering power saving. A track that has just begun is not a reason to give up the whole
     * session: we re-queue for a bounded window. Playback that was NOT already active on
     * leaving never enters this path (see onBackground).
     */
    private static void queueSleepCheck(final Context c, final long delayMs,
                                        final long generation) {
        pendingSleep = () -> new Thread(() -> {
            synchronized (ACTION_LOCK) {
                // Re-check after any blocking work: the user may have returned while this
                // worker was queued, in which case there is nothing to offer.
                if (!backgroundRequested || !enabled(c)
                        || Device.current(c) != Device.PHONE
                        || generation != transitionGeneration) return;
                final String path = currentPath(c);
                if (path == null) return;

                // The run captured at leave time must still be the live one. A notification
                // sound or a video opened after the switch starts a different run and must
                // not inherit this transition's prompt.
                if (AudioLink.currentPlaybackRunMs() != capturedRunStartMs
                        || capturedRunStartMs <= 0) {
                    Log.i(TAG, "playback run changed since leaving; skip power save prompt");
                    return;
                }
                final long played = AudioLink.liveContinuousPlaybackMs();
                if (played < MIN_PLAYBACK_MS) {
                    if (played <= 0) {
                        Log.i(TAG, "playback ended before threshold; skip power save prompt");
                        return;
                    }
                    if (android.os.SystemClock.uptimeMillis() - backgroundSinceMs < PLAYBACK_WAIT_MS) {
                        Log.i(TAG, "playback building up (" + played + "ms); re-check power save");
                        queueSleepCheck(c, PLAYBACK_RECHECK_MS, generation);
                    } else {
                        Log.i(TAG, "no sustained guest playback; skip power save prompt");
                    }
                    return;
                }

                Boolean on = PanelLink.guestScreenOn(c);
                if (on == null) {
                    Log.i(TAG, "guest not reachable; skip power save prompt");
                    return;
                }
                if (!on) {
                    Log.i(TAG, "guest already dark; nothing to offer");
                    return;
                }
                if (!backgroundRequested) return;

                // Two explicit, informed user choices — never an inference from mixed PCM:
                //  (1) default: show a prompt, and only the user's tap backgrounds the app;
                //  (2) opt-in "music only" mode: the user has already declared in Settings that
                //      they never play games/watch video in the guest, which pre-authorises
                //      backgrounding. Still gated on playback that predates the switch.
                if (autoMusicOnly(c)) {
                    applySleep(c, "music-only opt-in", generation);
                } else {
                    showPrompt(c);
                    Log.i(TAG, "power save prompt shown; awaiting explicit user action");
                }
            }
        }, "powersave-prompt").start();
        MAIN.postDelayed(pendingSleep, delayMs);
    }

    /** The prompt: a quiet notification whose tap is the explicit backgrounding action. */
    private static void showPrompt(Context c) {
        NotificationManager nm =
                (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // HIGH makes a heads-up the user can tap in one swipe — the explicit action stays
            // frictionless while still being a deliberate tap, never an automatic HOME.
            NotificationChannel ch = new NotificationChannel(CHANNEL,
                    c.getString(R.string.powersave_channel), NotificationManager.IMPORTANCE_HIGH);
            nm.createNotificationChannel(ch);
        }
        Intent tap = new Intent(ACTION_SLEEP).setPackage(c.getPackageName());
        PendingIntent pi = PendingIntent.getBroadcast(c, 0, tap,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(c, CHANNEL) : new Notification.Builder(c);
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O)
            b.setPriority(Notification.PRIORITY_HIGH);
        Notification n = b.setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle(c.getString(R.string.powersave_notif_title))
                .setContentText(c.getString(R.string.powersave_notif_text))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setOngoing(false)
                .build();
        try {
            nm.notify(NOTIFICATION, n);
        } catch (SecurityException e) {  // POST_NOTIFICATIONS denied
            Log.w(TAG, "cannot show power save prompt: " + e);
        }
    }

    static void cancelPrompt(Context c) {
        NotificationManager nm =
                (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel(NOTIFICATION);
    }

    /**
     * The user tapped the prompt. Re-validate everything (the user may have returned to the
     * panel, stopped playback or turned the option off since it was shown), then record
     * ownership durably and issue HOME + IDSL. This tap is the explicit user action the review
     * requires before a foreground guest app may be backgrounded.
     */
    static void confirmSleepFromNotification(final Context c) {
        final long generation = transitionGeneration;
        final long runAtPrompt = capturedRunStartMs;
        new Thread(() -> {
            if (!enabled(c) || Device.current(c) != Device.PHONE || !backgroundRequested
                    || generation != transitionGeneration) {
                Log.i(TAG, "confirm ignored: panel state changed since prompt");
                return;
            }
            // The tap must confirm the SAME run the prompt was raised for. A later alert or a
            // replacement track that began after the prompt cannot authorise backgrounding.
            if (runAtPrompt <= 0 || AudioLink.currentPlaybackRunMs() != runAtPrompt) {
                Log.i(TAG, "confirm ignored: playback run changed since prompt");
                return;
            }
            if (AudioLink.liveContinuousPlaybackMs() <= 0) {
                Log.i(TAG, "confirm ignored: playback ended");
                return;
            }
            applySleep(c, "notification tap", generation);
            cancelPrompt(c);
        }, "powersave-confirm").start();
    }

    /**
     * The one place HOME + IDSL is issued. Called only after an explicit user choice: a prompt
     * tap, or the "music only" opt-in pre-authorisation. Re-validates under ACTION_LOCK so a
     * delayed worker cannot background a guest the user already returned to.
     */
    private static void applySleep(final Context c, final String reason,
                                   final long generation) {
        synchronized (ACTION_LOCK) {
            if (!enabled(c) || Device.current(c) != Device.PHONE || !backgroundRequested
                    || generation != transitionGeneration) {
                Log.i(TAG, "sleep ignored: panel state changed, reason=" + reason);
                return;
            }
            if (AudioLink.liveContinuousPlaybackMs() <= 0) {
                Log.i(TAG, "sleep ignored: playback ended, reason=" + reason);
                return;
            }
            final String path = currentPath(c);
            if (path == null) return;

            // guestScreenOn() blocks on a 600 ms socket read. Re-check the token AFTER it: if
            // the user returned while we were blocked, onForeground advanced the generation
            // and cleared backgroundRequested, and we must not send HOME to a now-visible
            // guest (HOME cannot be undone by the wake that follows).
            Boolean on = PanelLink.guestScreenOn(c);
            if (on == null || !on) {
                Log.i(TAG, "sleep ignored: guest unreachable or already dark, reason=" + reason);
                return;
            }
            if (!backgroundRequested || generation != transitionGeneration
                    || Device.current(c) != Device.PHONE
                    || !path.equals(currentPath(c))) {
                Log.i(TAG, "sleep aborted: user returned during preparation, reason=" + reason);
                return;
            }

            // Ownership FIRST, durably, then the ordered power request. If the guest applies
            // IDSL but the confirmation read fails, the owner is still recorded, so a later
            // foreground/reconnect wakes it instead of leaving it dark.
            if (!prefs(c).edit().putString(DIMMED_PATH, path).commit()) {
                Log.w(TAG, "cannot persist sleep owner; skip, reason=" + reason);
                return;
            }
            // Last gate, immediately before the irreversible HOME: a foreground return could
            // have landed between the commit and here. If so, undo the owner we just wrote and
            // issue an ordered wake so the guest stays visible — never leave a stale owner for
            // a guest we decided not to sleep.
            if (!backgroundRequested || generation != transitionGeneration) {
                Log.i(TAG, "sleep aborted after commit: restoring wake, reason=" + reason);
                prefs(c).edit().remove(DIMMED_PATH).commit();
                PanelLink.panelPower(c, false);
                return;
            }
            PanelLink.panelPower(c, true);
            Log.i(TAG, "HOME + IDSL applied, reason=" + reason + ", path=" + path);
        }
    }

    static void cancelPending() {
        if (pendingSleep != null) {
            MAIN.removeCallbacks(pendingSleep);
            pendingSleep = null;
        }
    }

    private static void cancelWakeRetry() {
        if (pendingWakeRetry != null) {
            MAIN.removeCallbacks(pendingWakeRetry);
            pendingWakeRetry = null;
        }
        wakeAttempt = 0;
    }

    /**
     * The panel is back. Wake the guest if this feature dimmed it, even when a different
     * Android process owns the panel now, the option was switched off while away, or the
     * guest's generation advanced on reattach. Ownership lives in SharedPreferences keyed by
     * socket path; the generation is deliberately not a gate. Audio was never stopped, so
     * playback simply carries on through the wake.
     */
    static void onForeground(final Context c) {
        // Take the same lock applySleep holds, so "abort any sleep in flight" is atomic with
        // respect to the last gate before HOME. Advancing the generation here makes any
        // worker blocked in guestScreenOn() fail its post-block re-check.
        synchronized (ACTION_LOCK) {
            backgroundRequested = false;
            nextGeneration();
        }
        cancelPending();
        cancelPrompt(c);
        wakeAttempt = 0;
        attemptWake(c, true);
    }

    /**
     * A panel link (re)connected or the guest reported its display off. If we still own a
     * sleep for this guest, this is the chance to discharge it even though the Activity's
     * foreground callbacks were missed while the guest was momentarily unreachable.
     * Safe to call unconditionally: a no-owner guest is ignored.
     */
    static void retryWake(final Context c) {
        new Thread(() -> {
            if (backgroundRequested) return;  // user is on the Android side; keep the sleep
            attemptWake(c, false);
        }, "wake-retry-link").start();
    }

    /** Performs the owned wake on the serialized worker; optionally schedules bounded retries
     *  while the panel is visible but the guest is transiently unreachable. */
    private static void attemptWake(final Context c, final boolean scheduleRetry) {
        new Thread(() -> {
            synchronized (ACTION_LOCK) {
                final String path = currentPath(c);
                String dimmed = prefs(c).getString(DIMMED_PATH, null);
                if (path == null || !path.equals(dimmed)) return;  // not a guest we dimmed
                // ALWAYS issue a NEWER ordered wake for the outstanding sleep, even when the
                // first POWER read would say on. A sleep whose write succeeded but whose
                // confirmation timed out can still be queued on the guest's input thread; the
                // initial POWER frame predates it. The wake carries a strictly higher seq, so
                // the guest discards that late sleep. panelPower() reads the state back and
                // returns true only once the panel is on — ownership is kept until then.
                if (!PanelLink.panelPower(c, false)) {
                    Log.w(TAG, "wake not confirmed; keep owner for retry");
                    if (scheduleRetry) scheduleWakeRetry(c);
                    return;
                }
                // panelPower's readback can observe the pre-sleep "on" state before a queued
                // sleep is consumed on the guest's input thread. Settle past that input window
                // and require a SECOND independent read to still report on. A late sleep either
                // lands inside the window and is dropped by the newer wake seq, or is seen here
                // as off — in both cases ownership is only discharged once the guest is stably
                // awake. This closes the "delayed sleep darkens the visible panel" window
                // without needing a new cross-process ack field in the POWER frame.
                try {
                    Thread.sleep(WAKE_SETTLE_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                if (backgroundRequested) {
                    Log.i(TAG, "wake settle: user left again; keep owner");
                    return;
                }
                Boolean settled = PanelLink.guestScreenOn(c);
                if (settled == null || !settled) {
                    Log.w(TAG, "wake not stable after settle; keep owner for retry");
                    if (scheduleRetry) scheduleWakeRetry(c);
                    return;
                }
                Log.i(TAG, "guest woken for foreground (stable)");
                // Discharge durably only once the guest is confirmed stably awake.
                cancelWakeRetry();
                prefs(c).edit().remove(DIMMED_PATH).commit();
            }
        }, "wake-guest").start();
    }

    private static void scheduleWakeRetry(final Context c) {
        if (wakeAttempt >= WAKE_RETRY_MAX) {
            Log.w(TAG, "wake retry budget exhausted; owner kept for next panel event");
            return;
        }
        final int attempt = ++wakeAttempt;
        pendingWakeRetry = () -> {
            pendingWakeRetry = null;
            attemptWake(c, true);
        };
        MAIN.postDelayed(pendingWakeRetry, WAKE_RETRY_MS * attempt / 2 + WAKE_RETRY_MS);
    }

    /** A guest ended: forget any sleep we owned for it, across process restarts too. */
    static void onGuestEnd(Context c, int boot) {
        cancelPending();
        cancelWakeRetry();
        cancelPrompt(c);
        backgroundRequested = false;
        // Ownership is keyed by socket path, not generation, so it survives a reattach. Clear
        // it here for the guest that just ended; a later guest on the same path starts undimmed.
        clearOwner(c, currentPath(c));
    }

    /** Clear persisted ownership for the given socket path (called when that guest ends). */
    static void clearOwner(Context c, String path) {
        String dimmed = prefs(c).getString(DIMMED_PATH, null);
        if (path != null && dimmed != null && dimmed.equals(path))
            prefs(c).edit().remove(DIMMED_PATH).commit();
    }
}

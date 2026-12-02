/*
 * Copyright (C) 2026 The LineageOS Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.server.pm;

import android.app.AlarmManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Slog;

/**
 * Controls the user-toggleable "signature patches" feature.
 *
 * When enabled, the package manager stops enforcing APK signature verification
 * (signatures always compare as matching, update/integrity checks are skipped and
 * version downgrades are allowed). This is deliberately dangerous, so the feature:
 *
 *   - defaults to OFF and is always forced back to OFF on every boot, so a reboot
 *     can never leave the device in a patched state;
 *   - optionally auto-disables itself after a user-chosen timeout (1/5/15 min), or
 *     stays on until the user turns it off (which still resets at the next reboot).
 *
 * The live state is a static volatile flag so that the hot signature-check paths in
 * {@link PackageManagerServiceUtils} can read it with no IPC and no provider access
 * during early boot.
 */
public final class SignaturePatchController {
    private static final String TAG = "SignaturePatch";

    // Settings.Global keys (raw strings; not declared in Settings.java on purpose).
    public static final String KEY_ENABLED = "signature_patch_enabled";
    public static final String KEY_TIMEOUT_MS = "signature_patch_timeout_ms";

    // 0 means "until I turn it off (or reboot)".
    private static final long DEFAULT_TIMEOUT_MS = 5 * 60 * 1000L;

    private static final String ACTION_TIMEOUT =
            "com.android.server.pm.action.SIGNATURE_PATCH_TIMEOUT";
    private static final String CHANNEL_ID = "signature_patch";
    private static final int NOTE_ID = 0x51501;

    /** Live state read by the signature-check hot paths. */
    private static volatile boolean sEnabled = false;

    /** @return true when signature enforcement is currently patched off. */
    public static boolean isEnabled() {
        return sEnabled;
    }

    private static SignaturePatchController sInstance;

    private final Context mContext;
    private final Handler mHandler;
    private final AlarmManager mAlarmManager;
    private PendingIntent mTimeoutIntent;

    private SignaturePatchController(Context context) {
        mContext = context;
        mHandler = new Handler(context.getMainLooper());
        mAlarmManager = context.getSystemService(AlarmManager.class);
    }

    /** Called once from PackageManagerService#systemReady(). */
    public static void init(Context context) {
        if (sInstance != null) {
            return;
        }
        sInstance = new SignaturePatchController(context.getApplicationContext() != null
                ? context.getApplicationContext() : context);
        sInstance.start();
    }

    private void start() {
        // Fail-safe: always start disabled, and wipe any persisted "on" state from a
        // previous session so a reboot can never leave the device patched.
        sEnabled = false;
        final ContentResolver cr = mContext.getContentResolver();
        try {
            Settings.Global.putInt(cr, KEY_ENABLED, 0);
        } catch (Exception e) {
            Slog.w(TAG, "Unable to reset state on boot", e);
        }

        mContext.registerReceiver(mTimeoutReceiver, new IntentFilter(ACTION_TIMEOUT),
                Context.RECEIVER_NOT_EXPORTED);

        cr.registerContentObserver(Settings.Global.getUriFor(KEY_ENABLED), false, mObserver);

        createChannel();
        Slog.i(TAG, "SignaturePatchController ready (disabled)");
    }

    private final ContentObserver mObserver = new ContentObserver(null) {
        @Override
        public void onChange(boolean selfChange, Uri uri) {
            syncFromSettings();
        }
    };

    private void syncFromSettings() {
        final ContentResolver cr = mContext.getContentResolver();
        final boolean enable = Settings.Global.getInt(cr, KEY_ENABLED, 0) != 0;
        if (enable == sEnabled) {
            return;
        }
        if (enable) {
            enable();
        } else {
            disable(false);
        }
    }

    private void enable() {
        sEnabled = true;
        Slog.w(TAG, "Signature patches ENABLED");
        cancelAlarm();
        final long timeout = Settings.Global.getLong(mContext.getContentResolver(),
                KEY_TIMEOUT_MS, DEFAULT_TIMEOUT_MS);
        if (timeout > 0) {
            scheduleAlarm(timeout);
        }
    }

    private void disable(boolean fromTimeout) {
        sEnabled = false;
        cancelAlarm();
        try {
            Settings.Global.putInt(mContext.getContentResolver(), KEY_ENABLED, 0);
        } catch (Exception e) {
            Slog.w(TAG, "Unable to clear state", e);
        }
        Slog.w(TAG, "Signature patches DISABLED" + (fromTimeout ? " (timeout)" : ""));
        if (fromTimeout) {
            postTimeoutNotification();
        }
    }

    private void scheduleAlarm(long timeoutMs) {
        final Intent intent = new Intent(ACTION_TIMEOUT).setPackage(mContext.getPackageName());
        mTimeoutIntent = PendingIntent.getBroadcast(mContext, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        mAlarmManager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + timeoutMs, mTimeoutIntent);
    }

    private void cancelAlarm() {
        if (mTimeoutIntent != null) {
            mAlarmManager.cancel(mTimeoutIntent);
            mTimeoutIntent = null;
        }
    }

    private final BroadcastReceiver mTimeoutReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (ACTION_TIMEOUT.equals(intent.getAction())) {
                mHandler.post(() -> disable(true));
            }
        }
    };

    private void createChannel() {
        final NotificationManager nm = mContext.getSystemService(NotificationManager.class);
        if (nm == null) {
            return;
        }
        final NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                mContext.getString(com.android.internal.R.string.signature_patch_title),
                NotificationManager.IMPORTANCE_LOW);
        nm.createNotificationChannel(channel);
    }

    private void postTimeoutNotification() {
        final NotificationManager nm = mContext.getSystemService(NotificationManager.class);
        if (nm == null) {
            return;
        }
        final android.app.Notification note = new android.app.Notification.Builder(
                mContext, CHANNEL_ID)
                .setSmallIcon(com.android.internal.R.drawable.ic_lock)
                .setContentTitle(mContext.getString(
                        com.android.internal.R.string.signature_patch_title))
                .setContentText(mContext.getString(
                        com.android.internal.R.string.signature_patch_timeout_notice))
                .setAutoCancel(true)
                .build();
        nm.notify(NOTE_ID, note);
    }
}

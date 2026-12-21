/*
 * Copyright (C) 2026 AiOS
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

package com.android.systemui.aios;

import android.app.ActivityManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.role.OnRoleHoldersChangedListener;
import android.app.role.RoleManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.media.AudioAttributes;
import android.net.Uri;
import android.os.Handler;
import android.os.UserHandle;
import android.os.UserManager;
import android.provider.Settings;
import android.service.voice.VoiceInteractionService;
import android.text.TextUtils;
import android.util.Log;
import android.widget.Toast;

import com.android.systemui.R;
import com.android.systemui.SystemUI;
import com.android.systemui.dagger.SysUISingleton;
import com.android.systemui.dagger.qualifiers.Background;
import com.android.systemui.dagger.qualifiers.Main;
import com.android.systemui.shared.system.TaskStackChangeListener;
import com.android.systemui.shared.system.TaskStackChangeListeners;

import java.util.List;
import java.util.concurrent.Executor;

import javax.inject.Inject;

/**
 * Zero-overhead, purely event-driven smart tips controller for AiOS.
 * - Tip 1: Warn when opening GCam (or disguised GCam mods) without Google Photos installed.
 * - Tip 2: Guide & one-tap setup when both Google App and Gemini are installed.
 */
@SysUISingleton
public class AiosSmartTipsController extends SystemUI {
    private static final String TAG = "AiosSmartTips";

    private static final String LEGACY_CHANNEL_ID = "aios_smart_tips";
    private static final String CHANNEL_ID = "aios_smart_tips_v2";
    private static final int NOTIF_ID_GCAM_PHOTOS = 91001;
    private static final int NOTIF_ID_GEMINI_ASSIST = 91002;

    private static final String PKG_GOOGLE_PHOTOS = "com.google.android.apps.photos";
    private static final String PKG_GOOGLE_APP = "com.google.android.googlequicksearchbox";
    private static final String PKG_GEMINI = "com.google.android.apps.bard";
    private static final String PKG_PLAY_STORE = "com.android.vending";
    private static final String DEFAULT_GOOGLE_VOICE_SERVICE =
            "com.google.android.googlequicksearchbox/com.google.android.voiceinteraction.GsaVoiceInteractionService";

    private static final String SETTING_GCAM_DISMISSED = "aios_tip_gcam_photos_dismissed";
    private static final String SETTING_GEMINI_DISMISSED = "aios_tip_gemini_assist_dismissed";

    private static final String ACTION_OPEN_PHOTOS_STORE =
            "com.android.systemui.aios.ACTION_OPEN_PHOTOS_STORE";
    private static final String ACTION_DISMISS_GCAM_TIP =
            "com.android.systemui.aios.ACTION_DISMISS_GCAM_TIP";
    private static final String ACTION_SET_GEMINI_DEFAULT =
            "com.android.systemui.aios.ACTION_SET_GEMINI_DEFAULT";
    private static final String ACTION_OPEN_ASSIST_SETTINGS =
            "com.android.systemui.aios.ACTION_OPEN_ASSIST_SETTINGS";
    private static final String ACTION_DISMISS_GEMINI_TIP =
            "com.android.systemui.aios.ACTION_DISMISS_GEMINI_TIP";

    public static final String EXTRA_HIGHLIGHT_PACKAGE = "aios_highlight_package";

    private final Executor mBgExecutor;
    private final Handler mMainHandler;
    private NotificationManager mNotificationManager;
    private RoleManager mRoleManager;

    // Memory-cached states so TaskStack callbacks perform ZERO IPC / ZERO PM / ZERO Settings queries
    private volatile boolean mIsPhotosInstalled;
    private volatile boolean mIsGcamTipDismissed;
    private volatile boolean mHasShownGcamTipThisBoot;
    private volatile boolean mIsGoogleInstalled;
    private volatile boolean mIsGeminiInstalled;
    private volatile boolean mIsGeminiTipDismissed;
    private volatile boolean mTaskListenerRegistered;
    private boolean mChannelCreated;

    private final TaskStackChangeListener mTaskStackListener = new TaskStackChangeListener() {
        @Override
        public void onTaskMovedToFront(ActivityManager.RunningTaskInfo taskInfo) {
            if (taskInfo != null) {
                handleTopComponentFast(taskInfo.topActivity);
            }
        }

        @Override
        public void onTaskCreated(int taskId, ComponentName componentName) {
            handleTopComponentFast(componentName);
        }
    };

    private OnRoleHoldersChangedListener mRoleHoldersChangedListener;

    private final BroadcastReceiver mActionReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            final String action = intent.getAction();
            switch (action) {
                case ACTION_OPEN_PHOTOS_STORE:
                    mBgExecutor.execute(() -> openGooglePhotosInStore());
                    break;
                case ACTION_DISMISS_GCAM_TIP:
                    mIsGcamTipDismissed = true;
                    unregisterTaskListenerIfNeeded();
                    mBgExecutor.execute(() -> {
                        Settings.Secure.putIntForUser(mContext.getContentResolver(),
                                SETTING_GCAM_DISMISSED, 1, UserHandle.USER_CURRENT);
                        cancelNotification(NOTIF_ID_GCAM_PHOTOS);
                    });
                    break;
                case ACTION_SET_GEMINI_DEFAULT:
                    mBgExecutor.execute(() -> setGoogleAsDefaultAssistant());
                    break;
                case ACTION_OPEN_ASSIST_SETTINGS:
                    mBgExecutor.execute(() -> openAssistSettingsWithHighlight());
                    break;
                case ACTION_DISMISS_GEMINI_TIP:
                    mIsGeminiTipDismissed = true;
                    mBgExecutor.execute(() -> {
                        Settings.Secure.putIntForUser(mContext.getContentResolver(),
                                SETTING_GEMINI_DISMISSED, 1, UserHandle.USER_CURRENT);
                        cancelNotification(NOTIF_ID_GEMINI_ASSIST);
                    });
                    break;
                case Intent.ACTION_USER_UNLOCKED:
                    mBgExecutor.execute(AiosSmartTipsController.this::refreshAllStatesOnBg);
                    break;
                default:
                    break;
            }
        }
    };

    private final BroadcastReceiver mPackageReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getData() == null) return;
            final String action = intent.getAction();
            final String pkg = intent.getData().getSchemeSpecificPart();
            if (TextUtils.isEmpty(pkg)) return;

            final boolean replacing = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false);
            if (Intent.ACTION_PACKAGE_ADDED.equals(action)) {
                if (PKG_GOOGLE_PHOTOS.equals(pkg)) {
                    mIsPhotosInstalled = true;
                    unregisterTaskListenerIfNeeded();
                    mBgExecutor.execute(() -> cancelNotification(NOTIF_ID_GCAM_PHOTOS));
                } else if (PKG_GOOGLE_APP.equals(pkg)) {
                    mIsGoogleInstalled = true;
                    mBgExecutor.execute(AiosSmartTipsController.this::evaluateGeminiTipOnBg);
                } else if (PKG_GEMINI.equals(pkg)) {
                    mIsGeminiInstalled = true;
                    mBgExecutor.execute(AiosSmartTipsController.this::evaluateGeminiTipOnBg);
                }
            } else if (Intent.ACTION_PACKAGE_REMOVED.equals(action) && !replacing) {
                if (PKG_GOOGLE_PHOTOS.equals(pkg)) {
                    mIsPhotosInstalled = false;
                    if (!mIsGcamTipDismissed && !mHasShownGcamTipThisBoot) {
                        registerTaskListenerIfNeeded();
                    }
                } else if (PKG_GOOGLE_APP.equals(pkg)) {
                    mIsGoogleInstalled = false;
                    mBgExecutor.execute(() -> cancelNotification(NOTIF_ID_GEMINI_ASSIST));
                } else if (PKG_GEMINI.equals(pkg)) {
                    mIsGeminiInstalled = false;
                    mBgExecutor.execute(() -> cancelNotification(NOTIF_ID_GEMINI_ASSIST));
                }
            }
        }
    };

    @Inject
    public AiosSmartTipsController(
            Context context,
            @Background Executor bgExecutor,
            @Main Handler mainHandler) {
        super(context);
        mBgExecutor = bgExecutor;
        mMainHandler = mainHandler;
    }

    @Override
    public void start() {
        try {
            mNotificationManager = mContext.getSystemService(NotificationManager.class);
            mRoleManager = mContext.getSystemService(RoleManager.class);

            IntentFilter actionFilter = new IntentFilter();
            actionFilter.addAction(ACTION_OPEN_PHOTOS_STORE);
            actionFilter.addAction(ACTION_DISMISS_GCAM_TIP);
            actionFilter.addAction(ACTION_SET_GEMINI_DEFAULT);
            actionFilter.addAction(ACTION_OPEN_ASSIST_SETTINGS);
            actionFilter.addAction(ACTION_DISMISS_GEMINI_TIP);
            actionFilter.addAction(Intent.ACTION_USER_UNLOCKED);
            mContext.registerReceiverAsUser(mActionReceiver, UserHandle.ALL, actionFilter, null, null);

            IntentFilter pkgFilter = new IntentFilter();
            pkgFilter.addAction(Intent.ACTION_PACKAGE_ADDED);
            pkgFilter.addAction(Intent.ACTION_PACKAGE_REMOVED);
            pkgFilter.addDataScheme("package");
            mContext.registerReceiverAsUser(mPackageReceiver, UserHandle.ALL, pkgFilter, null, null);

            if (mRoleManager != null) {
                try {
                    mRoleHoldersChangedListener = (roleName, user) -> {
                        if (RoleManager.ROLE_ASSISTANT.equals(roleName)) {
                            mBgExecutor.execute(this::evaluateGeminiTipOnBg);
                        }
                    };
                    mRoleManager.addOnRoleHoldersChangedListenerAsUser(
                            mBgExecutor, mRoleHoldersChangedListener, UserHandle.ALL);
                } catch (Throwable t) {
                    Log.w(TAG, "Unable to observe role holders", t);
                }
            }

            mBgExecutor.execute(this::refreshAllStatesOnBg);
        } catch (Throwable t) {
            Log.e(TAG, "Failed to start AiosSmartTipsController safely", t);
        }
    }

    private void refreshAllStatesOnBg() {
        try {
            ensureChannelOnBg();
            mIsPhotosInstalled = isPackageInstalled(PKG_GOOGLE_PHOTOS);
            mIsGoogleInstalled = isPackageInstalled(PKG_GOOGLE_APP);
            mIsGeminiInstalled = isPackageInstalled(PKG_GEMINI);
            mIsGcamTipDismissed = Settings.Secure.getIntForUser(
                    mContext.getContentResolver(), SETTING_GCAM_DISMISSED, 0,
                    UserHandle.USER_CURRENT) == 1;
            mIsGeminiTipDismissed = Settings.Secure.getIntForUser(
                    mContext.getContentResolver(), SETTING_GEMINI_DISMISSED, 0,
                    UserHandle.USER_CURRENT) == 1;

            if (!mIsPhotosInstalled && !mIsGcamTipDismissed && !mHasShownGcamTipThisBoot) {
                registerTaskListenerIfNeeded();
            } else {
                unregisterTaskListenerIfNeeded();
            }

            UserManager um = mContext.getSystemService(UserManager.class);
            if (um == null || um.isUserUnlocked()) {
                evaluateGeminiTipOnBg();
            }
        } catch (Throwable t) {
            Log.e(TAG, "refreshAllStatesOnBg failed safely", t);
        }
    }

    /**
     * Pure in-memory nanosecond check on task switch — ZERO IPC, ZERO PM, ZERO Settings calls.
     */
    private void handleTopComponentFast(ComponentName comp) {
        if (mIsPhotosInstalled || mIsGcamTipDismissed || mHasShownGcamTipThisBoot) {
            unregisterTaskListenerIfNeeded();
            return;
        }
        if (comp == null) return;
        final String pkg = comp.getPackageName();
        final String cls = comp.getClassName();
        if (isGcamComponent(pkg, cls)) {
            mHasShownGcamTipThisBoot = true;
            unregisterTaskListenerIfNeeded();
            mBgExecutor.execute(this::postGcamPhotosTipNotification);
        }
    }

    private static boolean isGcamComponent(String pkg, String cls) {
        if (pkg == null) return false;
        if (pkg.startsWith("com.google.android.GoogleCamera")
                || pkg.startsWith("com.android.MGC")) {
            return true;
        }
        if (cls != null) {
            // Covers BSG / LMC / AGC / Shamim disguised under snapcam, scan3d, aweme, etc.
            if (cls.contains("com.google.android.apps.camera.")
                    || cls.contains("com.android.camera.CameraLauncher")) {
                return true;
            }
        }
        return false;
    }

    private synchronized void registerTaskListenerIfNeeded() {
        if (!mTaskListenerRegistered) {
            try {
                TaskStackChangeListeners.getInstance().registerTaskStackListener(mTaskStackListener);
                mTaskListenerRegistered = true;
            } catch (Throwable t) {
                Log.w(TAG, "registerTaskStackListener failed", t);
            }
        }
    }

    private synchronized void unregisterTaskListenerIfNeeded() {
        if (mTaskListenerRegistered) {
            try {
                TaskStackChangeListeners.getInstance().unregisterTaskStackListener(mTaskStackListener);
            } catch (Throwable t) {
                Log.w(TAG, "unregisterTaskStackListener failed", t);
            } finally {
                mTaskListenerRegistered = false;
            }
        }
    }

    private boolean isPackageInstalled(String pkg) {
        try {
            mContext.getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private void ensureChannelOnBg() {
        if (mChannelCreated || mNotificationManager == null) return;
        try {
            mNotificationManager.deleteNotificationChannel(LEGACY_CHANNEL_ID);
        } catch (Throwable ignored) {
        }
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                mContext.getString(R.string.aios_smart_tips_channel_name),
                NotificationManager.IMPORTANCE_HIGH);
        channel.setDescription(mContext.getString(R.string.aios_smart_tips_channel_desc));
        AudioAttributes audioAttrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build();
        channel.setSound(Settings.System.DEFAULT_NOTIFICATION_URI, audioAttrs);
        channel.enableVibration(true);
        mNotificationManager.createNotificationChannel(channel);
        mChannelCreated = true;
    }

    private void cancelNotification(int id) {
        if (mNotificationManager != null) {
            mNotificationManager.cancel(id);
        }
    }

    private void postGcamPhotosTipNotification() {
        if (mIsPhotosInstalled || mIsGcamTipDismissed || mNotificationManager == null) return;
        ensureChannelOnBg();

        PendingIntent openStorePi = PendingIntent.getBroadcast(
                mContext, 101, new Intent(ACTION_OPEN_PHOTOS_STORE).setPackage(mContext.getPackageName()),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent dismissPi = PendingIntent.getBroadcast(
                mContext, 102, new Intent(ACTION_DISMISS_GCAM_TIP).setPackage(mContext.getPackageName()),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        String title = mContext.getString(R.string.aios_tip_gcam_photos_title);
        String body = mContext.getString(R.string.aios_tip_gcam_photos_body);
        String dismissLabel = mContext.getString(R.string.aios_tip_action_dont_show);

        Notification notif = new Notification.Builder(mContext, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(new Notification.BigTextStyle().bigText(body))
                .setContentIntent(openStorePi)
                .setAutoCancel(true)
                .addAction(new Notification.Action.Builder(null, dismissLabel, dismissPi).build())
                .build();
        mNotificationManager.notify(NOTIF_ID_GCAM_PHOTOS, notif);
    }

    private void openGooglePhotosInStore() {
        cancelNotification(NOTIF_ID_GCAM_PHOTOS);
        try {
            Intent marketIntent = new Intent(Intent.ACTION_VIEW,
                    Uri.parse("market://details?id=" + PKG_GOOGLE_PHOTOS));
            marketIntent.setPackage(PKG_PLAY_STORE);
            marketIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (marketIntent.resolveActivity(mContext.getPackageManager()) != null) {
                mContext.startActivityAsUser(marketIntent, UserHandle.CURRENT);
                return;
            }
        } catch (Throwable t) {
            Log.w(TAG, "Play Store launch failed, falling back to browser", t);
        }
        try {
            Intent webIntent = new Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://play.google.com/store/apps/details?id=" + PKG_GOOGLE_PHOTOS));
            webIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            mContext.startActivityAsUser(webIntent, UserHandle.CURRENT);
        } catch (Throwable t) {
            Log.w(TAG, "Browser fallback launch failed", t);
        }
    }

    private void evaluateGeminiTipOnBg() {
        if (!mIsGoogleInstalled || !mIsGeminiInstalled || mIsGeminiTipDismissed) {
            cancelNotification(NOTIF_ID_GEMINI_ASSIST);
            return;
        }
        if (isGoogleDefaultAssistant()) {
            cancelNotification(NOTIF_ID_GEMINI_ASSIST);
            return;
        }
        postGeminiAssistTipNotification();
    }

    private boolean isGoogleDefaultAssistant() {
        boolean roleMatched = false;
        if (mRoleManager != null) {
            try {
                List<String> holders = mRoleManager.getRoleHoldersAsUser(
                        RoleManager.ROLE_ASSISTANT,
                        UserHandle.of(ActivityManager.getCurrentUser()));
                if (holders != null && holders.contains(PKG_GOOGLE_APP)) {
                    roleMatched = true;
                }
            } catch (Throwable t) {
                Log.w(TAG, "Failed querying ROLE_ASSISTANT", t);
            }
        }
        String secureAssist = Settings.Secure.getStringForUser(
                mContext.getContentResolver(), Settings.Secure.ASSISTANT, UserHandle.USER_CURRENT);
        boolean settingMatched = secureAssist != null && secureAssist.startsWith(PKG_GOOGLE_APP + "/");
        return roleMatched && settingMatched;
    }

    private void postGeminiAssistTipNotification() {
        if (mNotificationManager == null) return;
        ensureChannelOnBg();

        PendingIntent openSettingsPi = PendingIntent.getBroadcast(
                mContext, 201, new Intent(ACTION_OPEN_ASSIST_SETTINGS).setPackage(mContext.getPackageName()),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent setDefaultPi = PendingIntent.getBroadcast(
                mContext, 202, new Intent(ACTION_SET_GEMINI_DEFAULT).setPackage(mContext.getPackageName()),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent dismissPi = PendingIntent.getBroadcast(
                mContext, 203, new Intent(ACTION_DISMISS_GEMINI_TIP).setPackage(mContext.getPackageName()),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        String title = mContext.getString(R.string.aios_tip_gemini_title);
        String body = mContext.getString(R.string.aios_tip_gemini_body);
        String setDefaultLabel = mContext.getString(R.string.aios_tip_gemini_action_set_default);
        String dismissLabel = mContext.getString(R.string.aios_tip_action_dont_show);

        Notification notif = new Notification.Builder(mContext, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(new Notification.BigTextStyle().bigText(body))
                .setContentIntent(openSettingsPi)
                .setAutoCancel(true)
                .addAction(new Notification.Action.Builder(null, setDefaultLabel, setDefaultPi).build())
                .addAction(new Notification.Action.Builder(null, dismissLabel, dismissPi).build())
                .build();
        mNotificationManager.notify(NOTIF_ID_GEMINI_ASSIST, notif);
    }

    private String resolveGoogleVoiceInteractionComponent() {
        try {
            Intent query = new Intent(VoiceInteractionService.SERVICE_INTERFACE)
                    .setPackage(PKG_GOOGLE_APP);
            List<ResolveInfo> services = mContext.getPackageManager().queryIntentServicesAsUser(
                    query, PackageManager.GET_META_DATA, ActivityManager.getCurrentUser());
            if (services != null && !services.isEmpty() && services.get(0).serviceInfo != null) {
                return new ComponentName(
                        services.get(0).serviceInfo.packageName,
                        services.get(0).serviceInfo.name).flattenToShortString();
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed resolving Google VoiceInteractionService", t);
        }
        return DEFAULT_GOOGLE_VOICE_SERVICE;
    }

    private String resolveGoogleRecognitionComponent(String voiceComponent) {
        try {
            ComponentName cn = ComponentName.unflattenFromString(voiceComponent);
            if (cn != null) {
                android.content.pm.ServiceInfo si = mContext.getPackageManager()
                        .getServiceInfo(cn, PackageManager.GET_META_DATA);
                android.service.voice.VoiceInteractionServiceInfo info =
                        new android.service.voice.VoiceInteractionServiceInfo(
                                mContext.getPackageManager(), si);
                if (info.getParseError() == null && !TextUtils.isEmpty(info.getRecognitionService())) {
                    return new ComponentName(cn.getPackageName(),
                            info.getRecognitionService()).flattenToShortString();
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed resolving Google RecognitionService", t);
        }
        return null;
    }

    private void syncGoogleAssistantSecureSettings(String voiceComponent) {
        try {
            ComponentName cn = ComponentName.unflattenFromString(voiceComponent);
            final String normalized = cn != null ? cn.flattenToShortString() : voiceComponent;
            Settings.Secure.putStringForUser(mContext.getContentResolver(),
                    Settings.Secure.ASSISTANT, normalized, UserHandle.USER_CURRENT);
            Settings.Secure.putStringForUser(mContext.getContentResolver(),
                    Settings.Secure.VOICE_INTERACTION_SERVICE, normalized, UserHandle.USER_CURRENT);
            String curRecog = Settings.Secure.getStringForUser(mContext.getContentResolver(),
                    Settings.Secure.VOICE_RECOGNITION_SERVICE, UserHandle.USER_CURRENT);
            if (TextUtils.isEmpty(curRecog)) {
                String recogComponent = resolveGoogleRecognitionComponent(normalized);
                if (!TextUtils.isEmpty(recogComponent)) {
                    Settings.Secure.putStringForUser(mContext.getContentResolver(),
                            Settings.Secure.VOICE_RECOGNITION_SERVICE,
                            recogComponent, UserHandle.USER_CURRENT);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed updating secure assistant settings", t);
        }
    }

    private void setGoogleAsDefaultAssistant() {
        final String voiceComponent = resolveGoogleVoiceInteractionComponent();
        final UserHandle currentUser = UserHandle.of(ActivityManager.getCurrentUser());
        syncGoogleAssistantSecureSettings(voiceComponent);

        if (mRoleManager != null) {
            try {
                mRoleManager.addRoleHolderAsUser(
                        RoleManager.ROLE_ASSISTANT,
                        PKG_GOOGLE_APP,
                        0,
                        currentUser,
                        mBgExecutor,
                        successful -> {
                            syncGoogleAssistantSecureSettings(voiceComponent);
                            cancelNotification(NOTIF_ID_GEMINI_ASSIST);
                            mMainHandler.post(() -> Toast.makeText(
                                    mContext,
                                    R.string.aios_tip_gemini_set_success_toast,
                                    Toast.LENGTH_SHORT).show());
                        });
                return;
            } catch (Throwable t) {
                Log.w(TAG, "RoleManager.addRoleHolderAsUser failed", t);
            }
        }

        cancelNotification(NOTIF_ID_GEMINI_ASSIST);
        mMainHandler.post(() -> Toast.makeText(
                mContext,
                R.string.aios_tip_gemini_set_success_toast,
                Toast.LENGTH_SHORT).show());
    }

    private void openAssistSettingsWithHighlight() {
        try {
            Intent roleIntent = new Intent(Intent.ACTION_MANAGE_DEFAULT_APP);
            roleIntent.putExtra(Intent.EXTRA_ROLE_NAME, RoleManager.ROLE_ASSISTANT);
            roleIntent.putExtra(Intent.EXTRA_USER, UserHandle.of(ActivityManager.getCurrentUser()));
            roleIntent.putExtra(EXTRA_HIGHLIGHT_PACKAGE, PKG_GOOGLE_APP);
            roleIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            if (roleIntent.resolveActivity(mContext.getPackageManager()) != null) {
                mContext.startActivityAsUser(roleIntent, UserHandle.CURRENT);
                return;
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed launching DefaultAppActivity, falling back to voice settings", t);
        }
        try {
            Intent fallback = new Intent(Settings.ACTION_VOICE_INPUT_SETTINGS);
            fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            mContext.startActivityAsUser(fallback, UserHandle.CURRENT);
        } catch (Throwable t) {
            Log.w(TAG, "Failed launching voice settings fallback", t);
        }
    }
}

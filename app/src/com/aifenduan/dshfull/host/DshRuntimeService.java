package com.aifenduan.dshfull.host;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

import com.aifenduan.dshfull.R;
import com.aifenduan.dshfull.hostapi.HostApiClient;
import com.aifenduan.dshfull.runtime.RuntimeManager;
import com.aifenduan.dshfull.sdk.SdkEvents;

/**
 * 前台服务：持有运行时进程的存活期，提供 start/stop 命令与状态广播。
 *
 * <p>只做三件事：拉起/停止本机运行时、常驻通知展示状态、把状态变化广播给 UI。
 * 不启动任何其它 App，也不读取 DSH Go 的数据。</p>
 */
public class DshRuntimeService extends Service {

    public static final String ACTION_START = "com.aifenduan.dshfull.action.START";
    public static final String ACTION_STOP = "com.aifenduan.dshfull.action.STOP";
    public static final String ACTION_STATUS = "com.aifenduan.dshfull.action.STATUS";
    public static final String EXTRA_STATE = "state";
    public static final String EXTRA_MESSAGE = "message";
    /** Host 通道（host/1，Channel B）状态；与 SDK 通道并行展示，不共用连接。 */
    public static final String EXTRA_HOST_STATE = "host_state";
    public static final String EXTRA_HOST_DETAIL = "host_detail";

    private static final String CHANNEL_ID = "dsh_full_runtime";
    private static final int NOTIFICATION_ID = 1001;

    private RuntimeManager runtime;
    private RuntimeManager.Listener listener;
    private HostApiClient hostClient;
    private HostApiClient.StateListener hostListener;
    private boolean foregroundStarted;

    public static void start(Context context) {
        Intent intent = new Intent(context, DshRuntimeService.class);
        intent.setAction(ACTION_START);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    public static void stop(Context context) {
        Intent intent = new Intent(context, DshRuntimeService.class);
        intent.setAction(ACTION_STOP);
        context.startService(intent);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        DshApp app = (DshApp) getApplication();
        runtime = app.runtime();
        // 单实例：HostApiClient 由 DshApp 创建并 start()（与 SDK 初始化并行重试），
        // 服务只订阅它的状态并广播，绝不另起第二条连接。
        hostClient = app.hostClient();
        if (hostClient != null) {
            hostListener = new HostApiClient.StateListener() {
                @Override
                public void onStateChanged(HostApiClient.State state, String detail) {
                    broadcastHost(state.wire(), detail);
                    updateNotification(runtime.state().wire() + " · host " + state.wire());
                }
            };
            hostClient.addStateListener(hostListener);
        }
        listener = new RuntimeManager.Listener() {
            @Override
            public void onStateChanged(RuntimeManager.State state, String detail) {
                updateNotification(state.wire() + " · " + detail);
                broadcast(state.wire(), detail);
                if (state == RuntimeManager.State.STOPPED && foregroundStarted) {
                    stopForegroundCompat();
                    stopSelf();
                }
            }

            @Override
            public void onSessionEvent(SdkEvents.Event event) {
                // 冒烟：只广播状态页能用的信息，不缓存对话内容
            }
        };
        runtime.addListener(listener);
    }

    private android.os.PowerManager.WakeLock wakeLock;

    /** 保活：持有部分唤醒锁，避免息屏后 node 进程被挂起。 */
    private void acquireWakeLock() {
        try {
            if (wakeLock != null) return;
            android.os.PowerManager power = (android.os.PowerManager) getSystemService(POWER_SERVICE);
            if (power == null) return;
            wakeLock = power.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK,
                    getPackageName() + ":dsh-runtime");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire();
            LogFile.write("keepalive", "已持有唤醒锁");
        } catch (Throwable error) {
            LogFile.write("keepalive", "唤醒锁失败：" + error.getMessage());
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        HomeSeeder.ensure(this);
            HomeSeeder.ensureProfile(this, "web");
        WebUiHolder.warm(this);
        acquireWakeLock();
        LogFile.write("service", "onStartCommand action=" + (intent == null ? "null" : intent.getAction()));
        startForegroundCompat(runtime.state().wire());
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            runtime.stop();
            return START_STICKY;
        }
        if (ACTION_START.equals(action)) {
            runtime.refresh();
            if (runtime.state() == RuntimeManager.State.NOT_INSTALLED) {
                broadcast(runtime.state().wire(), runtime.detail());
                return START_STICKY;
            }
            DshApp app = (DshApp) getApplication();
            runtime.start(app.launchOptions());
            return START_STICKY;
        }
        // 没有命令（例如系统重建服务）：只展示当前状态，不自动拉起
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Throwable ignored) {
        }
        if (runtime != null && listener != null) {
            runtime.removeListener(listener);
        }
        if (hostClient != null && hostListener != null) {
            hostClient.removeStateListener(hostListener);
            hostListener = null;
        }
        stopForegroundCompat();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager manager =
                    (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null && manager.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel channel = new NotificationChannel(
                        CHANNEL_ID, getString(R.string.runtime_channel),
                        NotificationManager.IMPORTANCE_LOW);
                channel.setDescription("DSH 完整版运行时状态");
                channel.setShowBadge(false);
                manager.createNotificationChannel(channel);
            }
        }
    }

    private Notification buildNotification(String text) {
        Intent launch = new Intent(this, MainActivity.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pendingIntent = PendingIntent.getActivity(this, 0, launch, flags);
        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder = new Notification.Builder(this, CHANNEL_ID);
        } else {
            builder = new Notification.Builder(this);
        }
        return builder
                .setSmallIcon(R.drawable.ic_notify)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(pendingIntent)
                .build();
    }

    private void startForegroundCompat(String text) {
        if (!foregroundStarted) {
            startForeground(NOTIFICATION_ID, buildNotification(text));
            foregroundStarted = true;
        } else {
            updateNotification(text);
        }
    }

    private void updateNotification(String text) {
        NotificationManager manager =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null && foregroundStarted) {
            manager.notify(NOTIFICATION_ID, buildNotification(text));
        }
    }

    private void stopForegroundCompat() {
        if (foregroundStarted) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
            foregroundStarted = false;
        }
    }

    private void broadcast(String state, String message) {
        Intent intent = new Intent(ACTION_STATUS);
        intent.setPackage(getPackageName());
        intent.putExtra(EXTRA_STATE, state);
        intent.putExtra(EXTRA_MESSAGE, message);
        HostApiClient host = hostClient;
        if (host != null) {
            intent.putExtra(EXTRA_HOST_STATE, host.state().wire());
            intent.putExtra(EXTRA_HOST_DETAIL, host.detail());
        }
        sendBroadcast(intent);
    }

    /** Host 通道状态变化：带上当前运行时状态一起广播，UI 一次刷新两行。 */
    private void broadcastHost(String hostState, String hostDetail) {
        Intent intent = new Intent(ACTION_STATUS);
        intent.setPackage(getPackageName());
        intent.putExtra(EXTRA_STATE, runtime == null ? null : runtime.state().wire());
        intent.putExtra(EXTRA_MESSAGE, runtime == null ? null : runtime.detail());
        intent.putExtra(EXTRA_HOST_STATE, hostState);
        intent.putExtra(EXTRA_HOST_DETAIL, hostDetail);
        sendBroadcast(intent);
    }
}

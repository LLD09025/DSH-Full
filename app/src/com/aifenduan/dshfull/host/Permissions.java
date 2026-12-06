package com.aifenduan.dshfull.host;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;

import com.aifenduan.dshfull.phone.DshPhoneService;

/**
 * 权限与系统开关的统一入口：首次运行就一次性把需要的权限要到，并如实显示哪项没开。
 *
 * <p>全部是标准 Android 权限/设置页跳转，没有绕过，也不申请与功能无关的权限。</p>
 */
final class Permissions {

    static final int REQ_NOTIFICATIONS = 4201;
    static final int REQ_STORAGE = 4202;
    static final int REQ_AUDIO = 4203;

    private Permissions() {
    }

    // ---------------- 状态 ----------------

    static boolean notifications(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return true;
        }
        return context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
    }

    static boolean overlay(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return true;
        }
        return Settings.canDrawOverlays(context);
    }

    static boolean batteryUnrestricted(Context context) {
        PowerManager manager = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        if (manager == null) return true;
        return manager.isIgnoringBatteryOptimizations(context.getPackageName());
    }

    /** 无障碍服务是否已在本 App 的已启用列表里。 */
    static boolean accessibility(Context context) {
        String expected = context.getPackageName() + "/" + DshPhoneService.class.getName();
        String enabled = Settings.Secure.getString(
                context.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (enabled == null || enabled.isEmpty()) {
            return false;
        }
        for (String item : enabled.split(":")) {
            if (item.equalsIgnoreCase(expected) || item.startsWith(context.getPackageName())) {
                return true;
            }
        }
        return false;
    }

    static boolean allFiles(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return android.os.Environment.isExternalStorageManager();
    }

    static boolean microphone(Context context) {
        return context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    // ---------------- 请求 ----------------

    static void requestNotifications(Activity activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            activity.requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS},
                    REQ_NOTIFICATIONS);
        }
    }

    static void requestOverlay(Activity activity) {
        try {
            activity.startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + activity.getPackageName())));
        } catch (RuntimeException error) {
            activity.startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION));
        }
    }

    static void requestBatteryUnrestricted(Activity activity) {
        try {
            activity.startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + activity.getPackageName())));
        } catch (RuntimeException error) {
            activity.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        }
    }

    static void openAccessibilitySettings(Activity activity) {
        activity.startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
    }

    static void requestAllFiles(Activity activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                activity.startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + activity.getPackageName())));
                return;
            } catch (RuntimeException ignored) {
            }
            activity.startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
        } else {
            activity.requestPermissions(new String[] {
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_STORAGE);
        }
    }

    static void requestMicrophone(Activity activity) {
        activity.requestPermissions(new String[] {Manifest.permission.RECORD_AUDIO}, REQ_AUDIO);
    }

    /** 已开启项数 / 总项数，用于向导进度提示。 */
    static int grantedCount(Context context) {
        int count = 0;
        if (notifications(context)) count++;
        if (accessibility(context)) count++;
        if (overlay(context)) count++;
        if (batteryUnrestricted(context)) count++;
        if (allFiles(context)) count++;
        if (microphone(context)) count++;
        return count;
    }

    static int totalCount() {
        return 6;
    }

    /** 一行摘要，给向导展示。 */
    static String summary(Context context) {
        return "通知：" + mark(notifications(context))
                + " · 手机操控：" + mark(accessibility(context))
                + " · 悬浮窗：" + mark(overlay(context))
                + " · 后台保活：" + mark(batteryUnrestricted(context))
                + " · 文件访问：" + mark(allFiles(context))
                + " · 麦克风：" + mark(microphone(context));
    }

    private static String mark(boolean granted) {
        return granted ? "✓" : "✗";
    }
}

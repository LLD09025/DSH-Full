package com.aifenduan.dshfull.host;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 开机自启：系统启动完成或本 App 更新后，如果运行时已安装且有凭据，直接拉起前台引擎服务。
 *
 * <p>受 Android 限制，用户必须先手动打开过一次 App（否则收不到/不允许后台启动）；
 * 服务本身是前台服务并常驻通知，系统清理后台时优先级更高。</p>
 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? "" : intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                && !"android.intent.action.QUICKBOOT_POWERON".equals(action)) {
            return;
        }
        try {
            LogFile.init(context);
            LogFile.write("boot", "收到开机/更新广播：" + action);
            boolean enabled = ((DshApp) context.getApplicationContext()).autoStartEnabled();
            if (!enabled) {
                LogFile.write("boot", "自动启动已关闭，跳过");
                return;
            }
            if (((DshApp) context.getApplicationContext()).runtime().state() == com.aifenduan.dshfull.runtime.RuntimeManager.State.NOT_INSTALLED) {
                LogFile.write("boot", "运行时未安装，跳过");
                return;
            }
            HomeSeeder.ensure(context);
            HomeSeeder.ensureProfile(context, "web");
            DshRuntimeService.start(context);
            LogFile.write("boot", "已拉起前台引擎服务");
        } catch (Throwable error) {
            LogFile.write("boot", "开机自启失败：" + error.getMessage());
        }
    }
}

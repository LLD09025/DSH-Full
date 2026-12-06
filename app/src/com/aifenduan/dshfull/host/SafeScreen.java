package com.aifenduan.dshfull.host;

import android.app.Activity;
import android.graphics.Color;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;

/**
 * 页面兜底：布局 inflate 或初始化失败时，不闪退、不白屏，而是显示可读的错误页。
 *
 * <p>错误页包含异常摘要、崩溃日志路径与「重试」按钮，用户可以把文字念给开发者或截图反馈。</p>
 */
final class SafeScreen {

    private SafeScreen() {
    }

    /** 在 Activity 上安装兜底视图。返回 false 表示已显示错误页（调用方应 return）。 */
    static boolean guard(Activity activity, Throwable error, String where) {
        try {
            StringWriter trace = new StringWriter();
            error.printStackTrace(new PrintWriter(trace));
            Log.e("DshFull", where + " 初始化失败", error);
            LogFile.crash(activity, where + ".onCreate", error);
            activity.setContentView(build(activity, error, where, trace.toString()));
        } catch (Throwable ignored) {
            // 连兜底都失败：只能交给系统
            return false;
        }
        return true;
    }

    private static View build(final Activity activity, Throwable error, String where, String trace) {
        ScrollView scroll = new ScrollView(activity);
        scroll.setBackgroundColor(Color.parseColor("#08080b"));
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * activity.getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad * 2, pad, pad);

        TextView title = new TextView(activity);
        title.setText("这个页面没能打开");
        title.setTextColor(Color.parseColor("#f4f4f7"));
        title.setTextSize(20);
        box.addView(title);

        TextView sub = new TextView(activity);
        sub.setText("\n位置：" + where
                + "\n错误：" + (error.getClass().getSimpleName() + ": " + error.getMessage())
                + "\n\n崩溃日志：" + crashLog(activity).getAbsolutePath()
                + "\n\n详情：\n" + shorten(trace));
        sub.setTextColor(Color.parseColor("#9aa0b0"));
        sub.setTextSize(12);
        sub.setTextIsSelectable(true);
        box.addView(sub);

        TextView retry = new TextView(activity);
        retry.setText("\n点这里重试");
        retry.setTextColor(Color.parseColor("#4fd1c5"));
        retry.setTextSize(15);
        retry.setGravity(Gravity.CENTER_VERTICAL);
        retry.setPadding(0, pad, 0, pad);
        retry.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                activity.recreate();
            }
        });
        box.addView(retry);

        scroll.addView(box);
        return scroll;
    }

    private static String shorten(String trace) {
        int cut = trace.length();
        int at = trace.indexOf("\n\tat com.aifenduan", trace.indexOf("\n\tat "));
        if (at > 0) cut = Math.min(cut, at);
        return trace.length() > 1600 ? trace.substring(0, 1600) : trace.substring(0, cut);
    }

    static File crashLog(Activity activity) {
        return new File(activity.getFilesDir(), "crash.log");
    }

    /** 读崩溃日志尾部（供设置页展示）。 */
    static String readCrashLog(Activity activity, int maxChars) {
        File file = crashLog(activity);
        if (!file.isFile()) {
            return "还没有崩溃记录（文件不存在：" + file.getAbsolutePath() + "）。";
        }
        try {
            byte[] all = readAll(file);
            String text = new String(all, "UTF-8");
            if (text.length() <= maxChars) return text;
            return "…（只显示最后 " + maxChars + " 字）\n" + text.substring(text.length() - maxChars);
        } catch (IOException error) {
            return "读取崩溃日志失败：" + error.getMessage();
        }
    }

    private static byte[] readAll(File file) throws IOException {
        java.io.FileInputStream in = new java.io.FileInputStream(file);
        try {
            byte[] buffer = new byte[(int) Math.min(file.length(), 256 * 1024)];
            int read = 0;
            while (read < buffer.length) {
                int n = in.read(buffer, read, buffer.length - read);
                if (n <= 0) break;
                read += n;
            }
            if (read == buffer.length) return buffer;
            byte[] out = new byte[read];
            System.arraycopy(buffer, 0, out, 0, read);
            return out;
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
    }
}

package com.aifenduan.dshfull.phone;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Bundle;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayList;
import java.util.List;

/**
 * 手机操控：本 App 自己的无障碍服务。
 *
 * <p>能力刻意做小：读当前界面的文字与可点元素、按文字点击、按坐标点击、滑动、输入文字、
 * 全局返回/主页/最近任务、打开 App。不做截图、不读通知、不监听密码框。</p>
 *
 * <p>用户随时可在系统设置里关掉；服务断开后所有操作立即失败，不会排队重放。</p>
 */
public class DshPhoneService extends AccessibilityService {

    private static volatile DshPhoneService instance;

    public static DshPhoneService get() {
        return instance;
    }

    public static boolean ready() {
        DshPhoneService service = instance;
        return service != null && service.getRootInActiveWindow() != null;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // 只在被显式调用时读屏；不持续采集事件内容。
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        instance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        instance = null;
        super.onDestroy();
    }

    // ---------------- 读屏 ----------------

    /** 当前界面元素（限条数与深度，避免超大页面拖死）。 */
    public List<Element> snapshot(int maxElements) {
        List<Element> out = new ArrayList<Element>();
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            return out;
        }
        walk(root, out, 0, maxElements <= 0 ? 120 : maxElements);
        return out;
    }

    private void walk(AccessibilityNodeInfo node, List<Element> out, int depth, int max) {
        if (node == null || out.size() >= max || depth > 24) {
            return;
        }
        String text = text(node);
        boolean clickable = node.isClickable();
        if (text != null && !text.isEmpty()) {
            Rect rect = new Rect();
            node.getBoundsInScreen(rect);
            out.add(new Element(text, node.getClassName() == null ? "" : node.getClassName().toString(),
                    clickable, rect.left, rect.top, rect.right, rect.bottom));
        }
        for (int i = 0; i < node.getChildCount() && out.size() < max; i++) {
            walk(node.getChild(i), out, depth + 1, max);
        }
    }

    private static String text(AccessibilityNodeInfo node) {
        CharSequence value = node.getText();
        if (value == null || value.length() == 0) {
            value = node.getContentDescription();
        }
        return value == null ? null : value.toString();
    }

    public static final class Element {
        public final String text;
        public final String className;
        public final boolean clickable;
        public final int left;
        public final int top;
        public final int right;
        public final int bottom;

        Element(String text, String className, boolean clickable, int left, int top, int right, int bottom) {
            this.text = text;
            this.className = className;
            this.clickable = clickable;
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }
    }

    // ---------------- 操作 ----------------

    /** 找到文字匹配（包含、忽略大小写）的最深可点节点并点击。 */
    public boolean tapText(String query) {
        if (query == null || query.trim().isEmpty()) return false;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return false;
        AccessibilityNodeInfo hit = find(root, query.trim().toLowerCase(), 0);
        if (hit == null) return false;
        AccessibilityNodeInfo target = hit;
        while (target != null && !target.isClickable()) {
            target = target.getParent();
        }
        if (target == null) target = hit;
        try {
            return target.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        } catch (RuntimeException error) {
            return false;
        }
    }

    private AccessibilityNodeInfo find(AccessibilityNodeInfo node, String query, int depth) {
        if (node == null || depth > 24) return null;
        String value = text(node);
        if (value != null && value.toLowerCase().contains(query)) {
            return node;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo found = find(node.getChild(i), query, depth + 1);
            if (found != null) return found;
        }
        return null;
    }

    /** 在输入框里输入文字：优先 ACTION_SET_TEXT，其次聚焦后粘贴。 */
    public boolean inputText(String text) {
        if (text == null) return false;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return false;
        AccessibilityNodeInfo focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (focused == null) return false;
        Bundle arguments = new Bundle();
        arguments.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        try {
            return focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments);
        } catch (RuntimeException error) {
            return false;
        }
    }

    /** 按屏幕坐标点击（手势注入，API 24+）。 */
    public boolean tap(int x, int y) {
        return gestureTap(x, y, 60);
    }

    private boolean gestureTap(int x, int y, long durationMs) {
        try {
            Path path = new Path();
            path.moveTo(x, y);
            GestureDescription description = new GestureDescription.Builder()
                    .addStroke(new GestureDescription.StrokeDescription(path, 0, durationMs))
                    .build();
            return dispatchGesture(description, null, null);
        } catch (RuntimeException error) {
            return false;
        }
    }

    /** 滑动：从 (x1,y1) 到 (x2,y2)，durationMs 毫秒。 */
    public boolean swipe(int x1, int y1, int x2, int y2, long durationMs) {
        try {
            Path path = new Path();
            path.moveTo(x1, y1);
            path.lineTo(x2, y2);
            GestureDescription description = new GestureDescription.Builder()
                    .addStroke(new GestureDescription.StrokeDescription(path, 0, Math.max(80, durationMs)))
                    .build();
            return dispatchGesture(description, null, null);
        } catch (RuntimeException error) {
            return false;
        }
    }

    /** 全局按键：back / home / recents / notifications。 */
    public boolean key(String name) {
        if (name == null) return false;
        try {
            switch (name.toLowerCase(java.util.Locale.ROOT)) {
                case "back":
                    return performGlobalAction(GLOBAL_ACTION_BACK);
                case "home":
                    return performGlobalAction(GLOBAL_ACTION_HOME);
                case "recents":
                    return performGlobalAction(GLOBAL_ACTION_RECENTS);
                case "notifications":
                    return performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS);
                default:
                    return false;
            }
        } catch (RuntimeException error) {
            return false;
        }
    }
}

package com.aifenduan.dshfull.host;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;

import com.aifenduan.dshfull.R;

import java.util.ArrayList;
import java.util.List;

/**
 * 原生页公共基类：卡片列表、加载/空/错误状态、底部导航、错误文案与 unavailable 跳转。
 *
 * <p>数据全部来自 Host API（{@link HostApiProvider}）或本机 RuntimeManager；
 * 通道未就绪/方法缺失时显示结构化错误卡片，不用空列表或假数据糊弄。</p>
 */
public abstract class HostPageActivity extends Activity {

    protected static final int STATE_CONTENT = 0;
    protected static final int STATE_LOADING = 1;
    protected static final int STATE_EMPTY = 2;
    protected static final int STATE_ERROR = 3;

    protected final Handler mainHandler = new Handler(Looper.getMainLooper());

    /** 卡片行数据（标题 + 副标题 + 可选图标）。 */
    protected static final class CardItem {
        final String title;
        final String subtitle;
        final int iconRes;
        final Object payload;

        CardItem(String title, String subtitle, int iconRes, Object payload) {
            this.title = title;
            this.subtitle = subtitle;
            this.iconRes = iconRes;
            this.payload = payload;
        }
    }

    protected interface Job<T> {
        T run() throws Exception;
    }

    protected interface Done<T> {
        void onResult(T value);
    }

    protected interface Failed {
        void onError(Throwable error);
    }

    protected CardAdapter cardAdapter;

    // ---------------- 卡片列表 ----------------

    protected final class CardAdapter extends BaseAdapter {
        private final List<CardItem> items = new ArrayList<CardItem>();

        void setItems(List<CardItem> next) {
            items.clear();
            if (next != null) {
                items.addAll(next);
            }
            notifyDataSetChanged();
        }

        CardItem item(int position) {
            return items.get(position);
        }

        @Override
        public int getCount() {
            return items.size();
        }

        @Override
        public Object getItem(int position) {
            return items.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View view = convertView;
            if (view == null) {
                view = getLayoutInflater().inflate(R.layout.item_card, parent, false);
            }
            CardItem item = items.get(position);
            TextView title = view.findViewById(R.id.tv_item_title);
            TextView subtitle = view.findViewById(R.id.tv_item_subtitle);
            ImageView icon = view.findViewById(R.id.iv_item_icon);
            title.setText(item.title);
            if (item.subtitle == null || item.subtitle.isEmpty()) {
                subtitle.setVisibility(View.GONE);
            } else {
                subtitle.setVisibility(View.VISIBLE);
                subtitle.setText(item.subtitle);
            }
            if (item.iconRes == 0) {
                icon.setVisibility(View.GONE);
            } else {
                icon.setVisibility(View.VISIBLE);
                icon.setImageResource(item.iconRes);
            }
            bindPressFeedback(view);
            return view;
        }
    }

    /** 卡片行的按压反馈：轻微缩小 + 回弹，接近原生 Material 手感（不引入 AndroidX）。 */
    protected void bindPressFeedback(final View view) {
        if (view == null || view.getTag(R.id.tag_press) != null) return;
        view.setTag(R.id.tag_press, Boolean.TRUE);
        view.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View target, android.view.MotionEvent event) {
                switch (event.getActionMasked()) {
                    case android.view.MotionEvent.ACTION_DOWN:
                        target.animate().scaleX(0.975f).scaleY(0.975f).setDuration(90).start();
                        break;
                    case android.view.MotionEvent.ACTION_UP:
                    case android.view.MotionEvent.ACTION_CANCEL:
                        target.animate().scaleX(1f).scaleY(1f).setDuration(140).start();
                        break;
                    default:
                        break;
                }
                return false;
            }
        });
    }

    /** 加载态呼吸动画：让"正在加载"看得出在动。 */
    protected void pulseLoading(View view) {
        if (view == null) return;
        view.animate().alpha(0.45f).setDuration(650).withEndAction(new Runnable() {
            @Override
            public void run() {
                // 反向，形成循环
            }
        }).start();
        view.animate().alpha(1f).setStartDelay(660).setDuration(650).start();
    }

    /** 列表/卡片淡入：轻微上移 + 透明度。 */
    protected void animateIn(View view, long delayMs) {
        if (view == null) return;
        view.setAlpha(0f);
        view.setTranslationY(18f);
        view.animate().alpha(1f).translationY(0f).setStartDelay(delayMs)
                .setDuration(220).setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
    }

    /** 底部导航选中项轻微放大回弹。 */
    protected void animateNavSelect(View item) {
        if (item == null) return;
        item.animate().scaleX(1.08f).scaleY(1.08f).setDuration(120)
                .withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        // 回弹
                    }
                }).start();
        item.animate().scaleX(1f).scaleY(1f).setStartDelay(140).setDuration(160).start();
    }

    protected void bindCardList(ListView listView) {
        cardAdapter = new CardAdapter();
        listView.setAdapter(cardAdapter);
    }

    /** 统一状态切换：列表 / 加载骨架 / 空态 / 错误卡片（带重试）。 */
    protected void setListState(int state, String emptyTitle, String emptyHint,
                                String errorText, final Runnable retry) {
        View list = findViewById(R.id.list_items);
        View loading = findViewById(R.id.state_loading);
        View empty = findViewById(R.id.state_empty);
        View error = findViewById(R.id.state_error);
        if (list != null) {
            list.setVisibility(state == STATE_CONTENT ? View.VISIBLE : View.GONE);
        }
        if (loading != null) {
            loading.setVisibility(state == STATE_LOADING ? View.VISIBLE : View.GONE);
        }
        if (empty != null) {
            empty.setVisibility(state == STATE_EMPTY ? View.VISIBLE : View.GONE);
        }
        if (error != null) {
            error.setVisibility(state == STATE_ERROR ? View.VISIBLE : View.GONE);
        }
        if (empty != null) {
            TextView title = empty.findViewById(R.id.tv_empty_title);
            TextView hint = empty.findViewById(R.id.tv_empty_hint);
            if (title != null && emptyTitle != null) {
                title.setText(emptyTitle);
            }
            if (hint != null && emptyHint != null) {
                hint.setText(emptyHint);
            }
        }
        if (error != null && errorText != null) {
            TextView text = error.findViewById(R.id.tv_error_text);
            if (text != null) {
                text.setText(errorText);
            }
            Button retryButton = error.findViewById(R.id.btn_error_retry);
            if (retryButton != null) {
                retryButton.setOnClickListener(retry == null ? null : new View.OnClickListener() {
                    @Override
                    public void onClick(View view) {
                        retry.run();
                    }
                });
            }
        }
    }

    // ---------------- 底部导航 ----------------

    protected void bindBottomNav(int selectedId) {
        bindNavItem(R.id.nav_chat, MainActivity.class, selectedId);
        bindNavItem(R.id.nav_sessions, SessionsActivity.class, selectedId);
        bindNavItem(R.id.nav_workbench, WorkbenchActivity.class, selectedId);
        bindNavItem(R.id.nav_settings, SettingsActivity.class, selectedId);
    }

    private void bindNavItem(int id, final Class<?> page, int selectedId) {
        View item = findViewById(id);
        if (item == null) {
            return;
        }
        item.setSelected(id == selectedId);
        if (id == selectedId) {
            animateNavSelect(item);
            return;
        }
        item.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                Intent intent = new Intent(HostPageActivity.this, page);
                intent.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
                startActivity(intent);
            }
        });
    }

    /** 子页左上角返回。 */
    protected void bindBack() {
        View back = findViewById(R.id.btn_back);
        if (back != null) {
            back.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    finish();
                }
            });
        }
        View backIcon = findViewById(R.id.btn_back_icon);
        if (backIcon != null) {
            backIcon.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    finish();
                }
            });
        }
    }

    // ---------------- 异步与文案 ----------------

    protected <T> void runAsync(final Job<T> job, final Done<T> done, final Failed failed) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    final T value = job.run();
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (!isFinishing() && !isDestroyed()) {
                                done.onResult(value);
                            }
                        }
                    });
                } catch (final Throwable error) {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (!isFinishing() && !isDestroyed()) {
                                failed.onError(error);
                            }
                        }
                    });
                }
            }
        }, "host-page").start();
    }

    protected void setCaption(String text) {
        TextView caption = findViewById(R.id.tv_caption);
        if (caption != null) {
            caption.setText(text == null ? "" : text);
        }
    }

    protected void showMessage(String title, String message) {
        // 页面可能已经被关闭（异步回调/后台线程回来晚）：此时弹窗会抛 BadTokenException 直接崩
        if (isFinishing() || isDestroyed()) {
            LogFile.write("ui", "跳过弹窗（页面已关闭）：" + title);
            return;
        }
        try {
            new AlertDialog.Builder(this)
                    .setTitle(title)
                    .setMessage(message == null ? "" : message)
                    .setPositiveButton(R.string.action_ok, null)
                    .show();
        } catch (Throwable error) {
            LogFile.write("ui", "弹窗失败：" + error.getClass().getSimpleName() + " " + error.getMessage());
        }
    }

    /** 可滚动只读文本（诊断摘要等），等宽字体、可选中复制。 */
    protected void showScrollableText(String title, String text) {
        TextView view = new TextView(this);
        view.setText(text == null ? "" : text);
        view.setTextSize(11f);
        view.setTypeface(android.graphics.Typeface.MONOSPACE);
        view.setTextColor(getResources().getColor(R.color.dsh_text));
        view.setPadding(48, 24, 48, 24);
        view.setTextIsSelectable(true);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(view);
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(scroll)
                .setPositiveButton(R.string.action_ok, null)
                .show();
    }

    protected void showUnavailable(String feature, String reason) {
        UnavailableActivity.show(this, feature, reason);
    }

    protected String errorText(Throwable error) {
        if (error instanceof HostApiException) {
            HostApiException hostError = (HostApiException) error;
            String text = hostError.userMessage();
            if (hostError.isUnavailable()) {
                text += "\n\n这是 Host API 能力缺失或通道未连接；本页不会用假数据代替。";
            }
            return text;
        }
        if (error == null) {
            return "请求失败（未知错误）";
        }
        String message = error.getMessage();
        return message == null || message.isEmpty() ? error.getClass().getSimpleName() : message;
    }

    protected void showError(String title, Throwable error) {
        showMessage(title, errorText(error));
    }
}

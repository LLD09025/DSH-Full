package com.aifenduan.dshfull.host;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;

import com.aifenduan.dshfull.R;

/**
 * 显式"不可用"页：用于 Host API 第一期缺失的能力（终端/插件/技能等）。
 *
 * <p>这一页本身就是契约的一部分：把缺什么、为什么、后续怎么补写清楚，
 * 而不是放一个什么都没有的列表、也不内嵌网页或跳转 DSH Go。</p>
 */
public class UnavailableActivity extends Activity {

    public static final String EXTRA_FEATURE = "feature";
    public static final String EXTRA_REASON = "reason";

    public static void show(Context context, String feature, String reason) {
        Intent intent = new Intent(context, UnavailableActivity.class);
        intent.putExtra(EXTRA_FEATURE, feature);
        intent.putExtra(EXTRA_REASON, reason);
        context.startActivity(intent);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        try {
            super.onCreate(savedInstanceState);
            setContentView(R.layout.activity_unavailable);

            String feature = getIntent().getStringExtra(EXTRA_FEATURE);
            String reason = getIntent().getStringExtra(EXTRA_REASON);
            if (feature == null || feature.isEmpty()) {
                feature = "该功能";
            }
            if (reason == null || reason.isEmpty()) {
                reason = "Host API 第一期没有提供这个能力。";
            }

            TextView title = findViewById(R.id.tv_title);
            title.setText(feature + " · 不可用");
            TextView message = findViewById(R.id.tv_message);
            message.setText(reason
                    + "\n\n—— 本页是显式不可用状态："
                    + "不伪造数据、不内嵌网页、不跳转其它 App（包括 DSH Go）。");
            View icon = findViewById(R.id.btn_back_icon);
            if (icon != null) {
                icon.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View view) {
                        finish();
                    }
                });
            }
            Button back = findViewById(R.id.btn_back);
            back.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    finish();
                }
            });
        } catch (Throwable error) {
            SafeScreen.guard(this, error, "UnavailableActivity");
        }
    }
}

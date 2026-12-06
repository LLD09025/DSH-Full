package com.aifenduan.dshfull.host;

import android.os.Bundle;
import android.view.View;

import com.aifenduan.dshfull.R;

/** 使用教程：四步上手 + 手机操控说明 + 当前能力边界（如实）。 */
public class TutorialActivity extends HostPageActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            setContentView(R.layout.activity_tutorial);
            findViewById(R.id.btn_back).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    finish();
                }
            });
        } catch (Throwable error) {
            SafeScreen.guard(this, error, "TutorialActivity");
        }
    }
}

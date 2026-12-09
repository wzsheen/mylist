package com.sheenlee.todolist;

import android.app.Activity;
import android.os.Bundle;

/** 桌面勾选的透明跳板：只负责解冻进程并启动演出，立刻退场，不留在最近任务里 */
public class WidgetTickActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String id = getIntent().getStringExtra("id");
        if (id != null) QuickWidget.tick(this, id);
        finish();
        overridePendingTransition(0, 0);
    }
}
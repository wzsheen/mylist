package com.sheenlee.todolist;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 重启 / 覆盖安装 / 改系统时间后，系统会把已排的闹钟全部丢掉。
 * 这里把页面存下来的批次表重新排一遍，否则重启之后提醒就彻底哑了。
 */
public class ReminderBootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (action == null) return;
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                && !Intent.ACTION_TIME_CHANGED.equals(action)
                && !Intent.ACTION_TIMEZONE_CHANGED.equals(action)) {
            return;
        }
        ReminderScheduler.reconcile(context);
    }
}

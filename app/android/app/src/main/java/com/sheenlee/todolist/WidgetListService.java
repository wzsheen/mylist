package com.sheenlee.todolist;

import android.content.Context;
import android.content.Intent;
import android.view.View;
import android.widget.RemoteViews;
import android.widget.RemoteViewsService;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 小组件滚动列表的数据源：直接读 WidgetStore 镜像。
 *
 * 每个位置一套独立 id 的槽行布局：演出帧的 partial 更新才能只打中被点的那一行；
 * 适配器按布局 id 复用/重inflate，回收不会把演出串到别的行上。
 */
public final class WidgetListService extends RemoteViewsService {

    static final int[] SLOT_LAYOUTS = {
            R.layout.quick_widget_slot1, R.layout.quick_widget_slot2,
            R.layout.quick_widget_slot3, R.layout.quick_widget_slot4,
            R.layout.quick_widget_slot5, R.layout.quick_widget_slot6,
            R.layout.quick_widget_slot7, R.layout.quick_widget_slot8,
            R.layout.quick_widget_slot9, R.layout.quick_widget_slot10,
            R.layout.quick_widget_slot11, R.layout.quick_widget_slot12,
            R.layout.quick_widget_slot13, R.layout.quick_widget_slot14,
            R.layout.quick_widget_slot15, R.layout.quick_widget_slot16};

    /** 重绑会把 ListView 滚动归零：视口由 QuickWidget.scrollAnchor 用 setScrollPosition 锚回 */

    @Override
    public RemoteViewsFactory onGetViewFactory(Intent intent) {
        return new Factory(getApplicationContext());
    }

    private static final class Factory implements RemoteViewsFactory {
        private final Context context;
        private JSONArray tasks = new JSONArray();

        Factory(Context context) {
            this.context = context;
        }

        @Override
        public void onCreate() {
        }

        @Override
        public void onDataSetChanged() {
            tasks = WidgetStore.tasks(context);
        }

        @Override
        public void onDestroy() {
        }

        @Override
        public int getCount() {
            return tasks.length();
        }

        @Override
        public RemoteViews getViewAt(int position) {
            int slot = Math.min(position, SLOT_LAYOUTS.length - 1);
            RemoteViews row = new RemoteViews(context.getPackageName(), SLOT_LAYOUTS[slot]);
            JSONObject task = tasks.optJSONObject(position);
            if (task == null) return row;
            row.setTextViewText(QuickWidget.S_TEXTS[slot], QuickWidget.title(task));
            row.setTextColor(QuickWidget.S_TEXTS[slot], QuickWidget.rowColor(task));
            int dot = QuickWidget.dotColor(task);
            if (dot != 0) {
                row.setViewVisibility(QuickWidget.S_DOTS[slot], View.VISIBLE);
                row.setInt(QuickWidget.S_DOTS[slot], "setColorFilter", dot);
            } else {
                row.setViewVisibility(QuickWidget.S_DOTS[slot], View.GONE);
            }
            row.setOnClickFillInIntent(QuickWidget.S_ROWS[slot],
                    new Intent().putExtra("id", task.optString("id", "")));
            WidgetTick.applySlot(context, row, slot, task.optString("id", ""));
            return row;
        }

        @Override
        public RemoteViews getLoadingView() {
            return null;
        }

        @Override
        public int getViewTypeCount() {
            return SLOT_LAYOUTS.length;
        }

        @Override
        public long getItemId(int position) {
            JSONObject task = tasks.optJSONObject(position);
            return task == null ? position : task.optString("id", "").hashCode();
        }

        @Override
        public boolean hasStableIds() {
            return true;
        }
    }
}
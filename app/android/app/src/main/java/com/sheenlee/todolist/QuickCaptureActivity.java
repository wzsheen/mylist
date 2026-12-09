package com.sheenlee.todolist;

import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;

/**
 * 小组件的「就地输入」窗口。
 *
 * 全屏透明窗 + 页面上只画一颗贴在顶部的小胶囊（CSS 负责定位），
 * 背景完全透明、不压暗、无转场动画，所以看上去就是桌面上小组件那一行被点亮了，
 * 没有跳到别的页面。点卡片外任何位置、或者按返回，都会收起。
 */
public final class QuickCaptureActivity extends MainActivity {

@Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        Window window = getWindow();
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false);

        if (getBridge() != null && getBridge().getWebView() != null) {
            getBridge().getWebView().setBackgroundColor(Color.TRANSPARENT);
        }
        overridePendingTransition(0, 0);

        /* Capacitor 根布局自带底色，会在卡片外露白，这里把整棵视图树底色清掉 */
        final View decor = window.getDecorView();
        decor.post(() -> clearBackgrounds(decor));
        decor.postDelayed(() -> clearBackgrounds(decor), 350);
    }

    private void clearBackgrounds(View view) {
        try {
            if (view instanceof android.view.ViewGroup) {
                android.view.ViewGroup group = (android.view.ViewGroup) view;
                for (int i = 0; i < group.getChildCount(); i++) {
                    clearBackgrounds(group.getChildAt(i));
                }
            }
            view.setBackgroundColor(Color.TRANSPARENT);
        } catch (Exception ignored) {
        }
    }

    @Override
    public void finish() {
        try {
            android.view.inputmethod.InputMethodManager imm =
                    getSystemService(android.view.inputmethod.InputMethodManager.class);
            if (imm != null && getWindow() != null && getWindow().getDecorView() != null) {
                imm.hideSoftInputFromWindow(getWindow().getDecorView().getWindowToken(), 0);
            }
        } catch (Exception ignored) {
        }
        super.finish();
        overridePendingTransition(0, 0);
    }
}

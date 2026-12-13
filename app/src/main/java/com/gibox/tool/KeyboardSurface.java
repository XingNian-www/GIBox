package com.gibox.tool;

import android.content.Context;
import android.graphics.Color;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

/** Keep the same window and buffer across key presses. Both keyboard hosts use this view. */
final class KeyboardSurface extends FrameLayout {
    static final class Opacity {
        private int percent = 92;
        void apply(View content, boolean panel) {
            content.setAlpha((panel ? percent : Math.max(60, percent)) / 100f);
        }
        void addSlider(LinearLayout panel, Context context) {
            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            TextView label = new TextView(context);
            label.setTextColor(Color.WHITE);
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            label.setText("不透明度 " + percent + "%");
            row.addView(label);
            SeekBar slider = new SeekBar(context);
            slider.setMax(80);
            slider.setProgress(percent - 20);
            slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                public void onStartTrackingTouch(SeekBar bar) {}
                public void onStopTrackingTouch(SeekBar bar) {}
                public void onProgressChanged(SeekBar bar, int progress, boolean user) {
                    percent = 20 + progress;
                    label.setText("不透明度 " + percent + "%");
                    apply(panel, true);
                }
            });
            row.addView(slider, new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
            panel.addView(row, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        }
    }
    KeyboardSurface(Context context) { super(context); }
    void replace(View content, boolean panel, Opacity opacity) {
        opacity.apply(content, panel);
        removeAllViews();
        addView(content, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                panel ? ViewGroup.LayoutParams.WRAP_CONTENT : ViewGroup.LayoutParams.MATCH_PARENT, Gravity.TOP));
    }
    void resize(WindowManager wm, WindowManager.LayoutParams old, WindowManager.LayoutParams next) {
        if (old.width == next.width && old.height == next.height && old.x == next.x && old.y == next.y) return;
        old.width = next.width; old.height = next.height; old.x = next.x; old.y = next.y;
        wm.updateViewLayout(this, old);
    }
}

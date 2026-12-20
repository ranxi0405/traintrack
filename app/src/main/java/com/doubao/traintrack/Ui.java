package com.doubao.traintrack;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 界面通用：尺寸、颜色、控件工厂、格式化 */
class Ui {
    static final int BG = 0xFF0B0F14;
    static final int CARD = 0xFF151A21;
    static final int CARD2 = 0xFF1C232C;
    static final int TEXT = 0xFFE6EDF3;
    static final int SUB = 0xFF7D8590;
    static final int ACCENT = 0xFF22E3D0;
    static final int ACCENT_DIM = 0xFF12A79A;
    static final int GREEN = 0xFF3FB950;
    static final int WARN = 0xFFFF6B6B;

    static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    static GradientDrawable round(int color, float radiusPx) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(color);
        g.setCornerRadius(radiusPx);
        return g;
    }

    static GradientDrawable roundStroke(int color, float radiusPx, int strokeColor, int strokePx) {
        GradientDrawable g = round(color, radiusPx);
        g.setStroke(strokePx, strokeColor);
        return g;
    }

    static TextView tv(Context c, String text, float sp, int color, boolean bold) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) {
            t.setTypeface(Typeface.DEFAULT_BOLD);
        }
        return t;
    }

    static LinearLayout card(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setBackground(round(CARD, dp(c, 16)));
        int p = dp(c, 16);
        l.setPadding(p, p, p, p);
        return l;
    }

    static LinearLayout.LayoutParams lp(int w, int h) {
        return new LinearLayout.LayoutParams(w, h);
    }

    static LinearLayout.LayoutParams lp(int w, int h, float weight) {
        return new LinearLayout.LayoutParams(w, h, weight);
    }

    static void margin(View v, int l, int t, int r, int b) {
        ViewGroup.MarginLayoutParams mp = (ViewGroup.MarginLayoutParams) v.getLayoutParams();
        if (mp == null) {
            return;
        }
        mp.setMargins(l, t, r, b);
        v.setLayoutParams(mp);
    }

    static String duration(long ms) {
        if (ms < 0) {
            ms = 0;
        }
        long total = ms / 1000;
        long h = total / 3600;
        long m = (total % 3600) / 60;
        long s = total % 60;
        return String.format(Locale.CHINA, "%02d:%02d:%02d", h, m, s);
    }

    static String km(double meters) {
        return String.format(Locale.CHINA, "%.2f", meters / 1000.0);
    }

    static String kmh(float v) {
        if (v > 1200f) {
            return "—";                 // 明显异常的均值（跳点/数据缺口）不展示；飞机档 900 上下是正常值
        }
        return String.format(Locale.CHINA, "%.0f", v);
    }

    /** 带单位的速度文字：10 km/h 以下留一位小数，别把 3 km/h 写成 0 */
    static String kmhText(float v) {
        if (v > 1200f) {
            return "—";
        }
        return v < 9.95f
                ? String.format(Locale.CHINA, "%.1f km/h", v)
                : String.format(Locale.CHINA, "%.0f km/h", v);
    }

    static String clock(long ts) {
        return new SimpleDateFormat("HH:mm", Locale.CHINA).format(new Date(ts));
    }

    static String clockSec(long ts) {
        return new SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(new Date(ts));
    }

    static String dayTime(long ts) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(new Date(ts));
    }

    static int alpha(int color, int a) {
        return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color));
    }
}

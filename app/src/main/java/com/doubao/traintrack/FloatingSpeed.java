package com.doubao.traintrack;

import android.content.Context;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Locale;

/**
 * 悬浮小窗：切到桌面或别的 App，也能瞄一眼"现在多快、还在不在记"。
 * 只读 RecordService 的静态字段，不额外申请定位、不联网。
 */
class FloatingSpeed {

    private static final Object LOCK = new Object();
    private static final Handler UI = new Handler(Looper.getMainLooper());

    private static View root;
    private static WindowManager wm;
    private static WindowManager.LayoutParams lp;
    private static TextView big;
    private static TextView aside;
    private static Runnable tick;

    private static float downX, downY;
    private static int startX, startY;
    private static boolean moved;

    private static Context appCtx;
    private static int fg;      // 自己界面在前台的层数（MainActivity / TripDetail 进出配对）

    /**
     * 自己的界面回到前台：App 里本来就有表盘，小窗先收起来，
     * 免得它盖住"结束并存档"这类按钮和确认弹窗。
     */
    static void onActivityStart(Context c) {
        if (c != null) {
            appCtx = c.getApplicationContext();
        }
        fg++;
        hide();
    }

    /** 自己的界面退到后台：全退干净了再挂出来 */
    static void onActivityStop() {
        if (fg > 0) {
            fg--;
        }
        if (fg == 0) {
            UI.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (fg == 0) {
                        showIfEnabled(appCtx);
                    }
                }
            }, 300);
        }
    }

    static boolean canShow(Context c) {
        if (c == null) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= 23) {
            try {
                return Settings.canDrawOverlays(c);
            } catch (Throwable t) {
                return false;
            }
        }
        return true;
    }

    static boolean isShowing() {
        return root != null;
    }

    /** 录制开始时调用：设置里开着、系统也给了权限，就挂上 */
    static void showIfEnabled(Context c) {
        if (c == null) {
            return;
        }
        appCtx = c.getApplicationContext();
        if (fg > 0 || !RecordService.running) {
            return;             // 已经回到 App 里了 / 没在记录，都不该挂小窗
        }
        boolean want;
        try {
            want = c.getSharedPreferences("tt", 0).getBoolean("floatWin", true);
        } catch (Throwable t) {
            want = true;
        }
        if (!want || !canShow(c)) {
            return;
        }
        show(c);
    }

    static void show(final Context c) {
        if (c == null) {
            return;
        }
        UI.post(new Runnable() {
            @Override
            public void run() {
                attach(c.getApplicationContext());
            }
        });
    }

    static void hide() {
        UI.post(new Runnable() {
            @Override
            public void run() {
                detach();
            }
        });
    }

    private static void attach(Context app) {
        if (root != null || app == null) {
            return;
        }
        if (!canShow(app)) {
            return;
        }
        WindowManager m = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
        if (m == null) {
            return;
        }

        LinearLayout box = new LinearLayout(app);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(Ui.dp(app, 12), Ui.dp(app, 8), Ui.dp(app, 12), Ui.dp(app, 8));
        box.setBackground(Ui.roundStroke(0xE60E141B, Ui.dp(app, 12), 0x3322E3D0, Ui.dp(app, 1)));

        LinearLayout row = new LinearLayout(app);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        big = Ui.tv(app, "0", 26f, Ui.ACCENT, true);
        big.setIncludeFontPadding(false);
        TextView unit = Ui.tv(app, " km/h", 11f, Ui.SUB, false);
        row.addView(big);
        row.addView(unit);
        box.addView(row);

        aside = Ui.tv(app, "在记", 10f, Ui.SUB, false);
        aside.setPadding(0, Ui.dp(app, 2), 0, 0);
        aside.setGravity(Gravity.CENTER);
        box.addView(aside);

        int type = Build.VERSION.SDK_INT >= 26
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_SYSTEM_ALERT;
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        p.gravity = Gravity.TOP | Gravity.START;
        int[] xy = readPos(app);
        p.x = xy[0];
        p.y = xy[1];

        box.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = e.getRawX();
                        downY = e.getRawY();
                        startX = lp == null ? 0 : lp.x;
                        startY = lp == null ? 0 : lp.y;
                        moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        if (lp != null && wm != null) {
                            int dx = (int) (e.getRawX() - downX);
                            int dy = (int) (e.getRawY() - downY);
                            if (!moved && (Math.abs(dx) > Ui.dp(getCtx(v), 6) || Math.abs(dy) > Ui.dp(getCtx(v), 6))) {
                                moved = true;
                            }
                            if (moved) {
                                lp.x = Math.max(0, startX + dx);
                                lp.y = Math.max(0, startY + dy);
                                try {
                                    wm.updateViewLayout(root, lp);
                                } catch (Throwable ignored) {
                                }
                            }
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        if (!moved) {
                            openApp(v.getContext());
                        } else {
                            savePos(v.getContext());
                        }
                        return true;
                }
                return false;
            }
        });

        try {
            m.addView(box, p);
            root = box;
            wm = m;
            lp = p;
            refresh();
            tick = new Runnable() {
                @Override
                public void run() {
                    if (root == null) {
                        return;
                    }
                    refresh();
                    UI.postDelayed(this, 1000);
                }
            };
            UI.postDelayed(tick, 1000);
        } catch (Throwable t) {
            android.util.Log.w("TT", "floating add failed: " + t);
            root = null;
            wm = null;
            lp = null;
        }
    }

    private static void detach() {
        if (tick != null) {
            UI.removeCallbacks(tick);
            tick = null;
        }
        if (root != null && wm != null) {
            try {
                wm.removeView(root);
            } catch (Throwable ignored) {
            }
        }
        root = null;
        wm = null;
        lp = null;
    }

    private static void refresh() {
        if (big == null || aside == null) {
            return;
        }
        boolean rec = RecordService.running;
        float kmh = 0;
        long lost = 0;
        if (rec) {
            kmh = RecordService.speedKmh;
            if (RecordService.lastFixTs > 0) {
                lost = (System.currentTimeMillis() - RecordService.lastFixTs) / 1000;
            }
            if (lost >= 8) {
                kmh = 0;          // 定位断了就别挂旧速度，跟主界面一致
            }
        }
        big.setText(String.format(Locale.CHINA, "%.0f", kmh));
        big.setTextColor(rec ? (lost >= 20 ? Ui.WARN : Ui.ACCENT) : Ui.SUB);
        String s;
        if (!rec) {
            s = "没在记";
        } else if (lost >= 20) {
            s = "无定位 " + lost + " 秒";
        } else {
            int gaps = RecordService.gapSegs;
            s = gaps > 0 ? "在记 · 断档 " + gaps + " 段" : "在记";
        }
        aside.setText(s);
        aside.setTextColor(rec ? (lost >= 20 ? Ui.WARN : Ui.SUB) : Ui.SUB);
    }

    private static Context getCtx(View v) {
        return v.getContext();
    }

    private static void openApp(Context c) {
        try {
            Intent it = new Intent(c, MainActivity.class);
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            c.startActivity(it);
        } catch (Throwable ignored) {
        }
    }

    private static int[] readPos(Context c) {
        int w = c.getResources().getDisplayMetrics().widthPixels;
        int h = c.getResources().getDisplayMetrics().heightPixels;
        int defX = Math.max(Ui.dp(c, 8), w - Ui.dp(c, 104));
        int defY = Math.max(Ui.dp(c, 96), (int) (h * 0.55f));   // 默认靠右侧、偏下，避开桌面图标
        try {
            android.content.SharedPreferences sp = c.getSharedPreferences("tt", 0);
            return new int[]{sp.getInt("floatX", defX), sp.getInt("floatY", defY)};
        } catch (Throwable t) {
            return new int[]{defX, defY};
        }
    }

    private static void savePos(Context c) {
        if (lp == null) {
            return;
        }
        try {
            c.getSharedPreferences("tt", 0).edit()
                    .putInt("floatX", lp.x).putInt("floatY", lp.y).apply();
        } catch (Throwable ignored) {
        }
    }
}

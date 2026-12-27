package dev.yg.lancast;

import android.content.Context;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.util.DisplayMetrics;
import android.view.Display;

/** Real (rotated) display size, shared by capture and input injection so coordinates agree. */
public final class DisplayUtil {
    private DisplayUtil() {
    }

    @SuppressWarnings("deprecation")
    public static Point getRealSize(Context context) {
        Point p = new Point();
        try {
            DisplayManager dm = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
            Display d = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
            if (d != null) {
                d.getRealSize(p);
            }
        } catch (Exception ignored) {
            // fall through to metrics fallback
        }
        if (p.x <= 0 || p.y <= 0) {
            DisplayMetrics m = context.getResources().getDisplayMetrics();
            p.set(Math.max(1, m.widthPixels), Math.max(1, m.heightPixels));
        }
        return p;
    }
}

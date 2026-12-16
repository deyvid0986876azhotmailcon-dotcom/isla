// SPDX-License-Identifier: GPL-3.0-or-later

package local.isla.panel;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;

/**
 * Isla: what the panel shows while iOS is not there yet. A sun comes up behind a small
 * island with a palm tree, and waves roll in front of it. (Isla is based on iDroid; its
 * picture is Isla's own, as iDroid's TRADEMARKS.md asks of a changed version.)
 *
 * The picture is a function of the time alone and is drawn in its own units: WIDTH wide,
 * its middle at x = 0, y grows downwards, from TOP to BOTTOM.
 */
final class BootAnimation {
    /** Seconds after which the picture has come in; from then on it only idles. */
    static final float INTRO = 2.2f;
    /** The picture's width and how far it reaches above and below the origin. */
    static final float WIDTH = 232, TOP = -150, BOTTOM = 74;

    private static final int SUN = 0xFFFFC83D, SAND = 0xFFF2D49B, TRUNK = 0xFF9A6A3A,
            LEAF = 0xFF2EBD59, WAVE = 0xFF5AB8F0, FOAM = 0xFFF5F5F7;
    private static final float TAU = (float) (2 * Math.PI);

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF oval = new RectF();

    BootAnimation() {
        fill.setStyle(Paint.Style.FILL);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
    }

    /** Draws the picture at time t (seconds), its origin at (cx, cy), one unit being `unit` pixels. */
    void draw(Canvas c, float cx, float cy, float unit, float t) {
        c.save();
        c.translate(cx, cy);
        c.scale(unit, unit);
        float in = cubicOut(seg(t, 0, 0.6f));
        float rise = cubicOut(seg(t, 0.2f, 1.6f));
        float idle = t < INTRO ? 0 : t - INTRO;

        // The sun, rising behind the island, then glowing a little.
        float glow = 0.5f - 0.5f * cos(TAU * idle / 3f);
        fill.setColor(withAlpha(SUN, 0.25f * in * (0.6f + 0.4f * glow)));
        c.drawCircle(46, -70 + 40 * (1 - rise), 52 + 4 * glow, fill);
        fill.setColor(withAlpha(SUN, in));
        c.drawCircle(46, -70 + 40 * (1 - rise), 38, fill);

        // The island: a low hill of sand.
        fill.setColor(withAlpha(SAND, in));
        oval.set(-96, -6, 70, 58);
        c.drawArc(oval, 180, 180, true, fill);

        // The palm: a curved trunk and five leaves, swaying slowly.
        float sway = 3 * sin(TAU * idle / 2.6f);
        stroke.setColor(withAlpha(TRUNK, in));
        stroke.setStrokeWidth(9);
        path.reset();
        path.moveTo(-26, 22);
        path.quadTo(-34, -40, -4 + sway, -96);
        c.drawPath(path, stroke);
        float tx = -4 + sway, ty = -96;
        fill.setColor(withAlpha(LEAF, in));
        float grow = cubicOut(seg(t, 0.5f, 1.4f));
        float[] angles = {-170, -130, -80, -35, 5};
        for (float a : angles) leaf(c, tx, ty, a + sway * 2, 62 * grow);

        // The waves: three rows rolling to the right.
        for (int row = 0; row < 3; row++) {
            float y = 30 + row * 16, phase = idle * (0.6f + 0.2f * row) + row * 0.7f;
            stroke.setColor(withAlpha(row == 0 ? FOAM : WAVE, in * (1 - 0.22f * row)));
            stroke.setStrokeWidth(6 - row);
            path.reset();
            for (int i = 0; i <= 48; i++) {
                float x = -116 + i * (WIDTH / 48f);
                float wy = y + 4 * sin(TAU * (x / 58f) - TAU * phase);
                if (i == 0) path.moveTo(x, wy); else path.lineTo(x, wy);
            }
            c.drawPath(path, stroke);
        }
        c.restore();
    }

    /** A leaf: a pointed, slightly bent blade from (x, y) at angle a (degrees), `length` long. */
    private void leaf(Canvas c, float x, float y, float a, float length) {
        if (length <= 0) return;
        c.save();
        c.translate(x, y);
        c.rotate(a);
        path.reset();
        path.moveTo(0, 0);
        path.quadTo(length * 0.45f, -length * 0.28f, length, length * 0.12f);
        path.quadTo(length * 0.5f, length * 0.02f, 0, 0);
        c.drawPath(path, fill);
        c.restore();
    }

    private static int withAlpha(int color, float a) {
        int alpha = Math.round(((color >>> 24) & 0xFF) * Math.max(0, Math.min(1, a)));
        return (alpha << 24) | (color & 0x00FFFFFF);
    }

    private static float seg(float t, float from, float to) {
        return Math.max(0, Math.min(1, (t - from) / (to - from)));
    }

    private static float cubicOut(float u) {
        float v = 1 - u;
        return 1 - v * v * v;
    }

    private static float sin(float x) { return (float) Math.sin(x); }

    private static float cos(float x) { return (float) Math.cos(x); }
}

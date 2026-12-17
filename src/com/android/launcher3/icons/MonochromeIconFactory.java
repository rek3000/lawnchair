/*
 * Copyright (C) 2022 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.android.launcher3.icons;

import static android.graphics.Paint.FILTER_BITMAP_FLAG;

import android.annotation.TargetApi;
import android.graphics.Bitmap;
import android.graphics.Bitmap.Config;
import android.graphics.BlendMode;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.AdaptiveIconDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;

import androidx.annotation.WorkerThread;

import com.android.launcher3.icons.BaseIconFactory.ClippedMonoDrawable;

import java.nio.ByteBuffer;

/**
 * Utility class to generate monochrome icons version for a given drawable.
 */
@TargetApi(Build.VERSION_CODES.TIRAMISU)
public class MonochromeIconFactory extends Drawable {

    private final Bitmap mFlatBitmap;
    private final Canvas mFlatCanvas;
    private final Paint mCopyPaint;

    private final Bitmap mAlphaBitmap;
    private final Canvas mAlphaCanvas;
    private final byte[] mPixels;

    private final int mBitmapSize;
    private final int mEdgePixelLength;

    private final Paint mDrawPaint;
    private final Rect mSrcRect;

    public MonochromeIconFactory(int iconBitmapSize) {
        float extraFactor = AdaptiveIconDrawable.getExtraInsetFraction();
        float viewPortScale = 1 / (1 + 2 * extraFactor);
        mBitmapSize = Math.round(iconBitmapSize * 2 * viewPortScale);
        mPixels = new byte[mBitmapSize * mBitmapSize];
        mEdgePixelLength = mBitmapSize * (mBitmapSize - iconBitmapSize) / 2;

        mFlatBitmap = Bitmap.createBitmap(mBitmapSize, mBitmapSize, Config.ARGB_8888);
        mFlatCanvas = new Canvas(mFlatBitmap);

        mAlphaBitmap = Bitmap.createBitmap(mBitmapSize, mBitmapSize, Config.ALPHA_8);
        mAlphaCanvas = new Canvas(mAlphaBitmap);

        mDrawPaint = new Paint(FILTER_BITMAP_FLAG);
        mDrawPaint.setColor(Color.WHITE);
        mSrcRect = new Rect(0, 0, mBitmapSize, mBitmapSize);

        mCopyPaint = new Paint(FILTER_BITMAP_FLAG);
        mCopyPaint.setBlendMode(BlendMode.SRC);

        // Crate a color matrix which converts the icon to grayscale and then uses the average
        // of RGB components as the alpha component.
        ColorMatrix satMatrix = new ColorMatrix();
        satMatrix.setSaturation(0);
        float[] vals = satMatrix.getArray();
        vals[15] = vals[16] = vals[17] = .3333f;
        vals[18] = vals[19] = 0;
        mCopyPaint.setColorFilter(new ColorMatrixColorFilter(vals));
    }

    private void drawDrawable(Drawable drawable) {
        if (drawable != null) {
            drawable.setBounds(0, 0, mBitmapSize, mBitmapSize);
            drawable.draw(mFlatCanvas);
        }
    }

    /**
     * Creates a monochrome version of the provided drawable
     */
    @WorkerThread
    public Drawable wrap(AdaptiveIconDrawable icon) {
        mFlatCanvas.drawColor(Color.BLACK);
        drawDrawable(icon.getBackground());
        drawDrawable(icon.getForeground());
        generateMono();
        return new ClippedMonoDrawable(this);
    }

    /**
     * Nothing Lucent: generate the glyph and return this drawable directly, sized to the full
     * adaptive-icon canvas so it can be used as an adaptive foreground layer.
     */
    @WorkerThread
    public Drawable generateForeground(AdaptiveIconDrawable icon) {
        mFlatCanvas.drawColor(Color.BLACK);
        drawDrawable(icon.getBackground());
        drawDrawable(icon.getForeground());
        generateMono();
        return this;
    }

    /**
     * Nothing Lucent: extract the app's mark instead of a grayscale copy.
     * 1. background colour = median of a ring just inside the visible icon edge; pixels that
     *    differ enough from it form the "plate" mask.
     * 2. if that mask is a solid blob (a coloured plate with a logo on it), look inside it: the
     *    logo is whatever differs from the plate colour. Big logos are kept as the glyph, tiny
     *    details (eyes, dots) are knocked out of the plate instead.
     * 3. the glyph is cropped and re-centred into a fixed box so it matches Lawnicons in size.
     */
    @WorkerThread
    private void generateMono() {
        final int n = mBitmapSize;
        final int[] argb = new int[n * n];
        mFlatBitmap.getPixels(argb, 0, n, 0, 0, n, n);

        final float vps = 1 / (1 + 2 * AdaptiveIconDrawable.getExtraInsetFraction());
        final float c = (n - 1) / 2f;
        final float visHalf = n * vps / 2f;
        final int ring = Math.round(c - visHalf * 0.80f);

        int[] hr = new int[256], hg = new int[256], hb = new int[256];
        int cnt = 0;
        for (int i = ring; i < n - ring; i++) {
            int[] idx = {ring * n + i, (n - 1 - ring) * n + i, i * n + ring, i * n + (n - 1 - ring)};
            for (int k : idx) {
                int px = argb[k];
                hr[(px >> 16) & 0xFF]++; hg[(px >> 8) & 0xFF]++; hb[px & 0xFF]++; cnt++;
            }
        }
        final int[] bgc = {median(hr, cnt), median(hg, cnt), median(hb, cnt)};

        final float cut = visHalf * 0.86f;
        final int[] m = new int[n * n];
        for (int y = 0; y < n; y++) {
            for (int x = 0; x < n; x++) {
                float dx = (x - c) / cut, dy = (y - c) / cut;
                if (dx * dx + dy * dy > 1f) continue;
                int i = y * n + x;
                m[i] = ramp(dist(argb[i], bgc), 40f, 4f);
            }
        }

        int[] bb = bbox(m, n);
        if (bb != null) {
            int solid = 0;
            int[] pr = new int[256], pg = new int[256], pb = new int[256];
            for (int y = bb[1]; y <= bb[3]; y++) {
                for (int x = bb[0]; x <= bb[2]; x++) {
                    int i = y * n + x;
                    if (m[i] > 250) {
                        solid++;
                        int px = argb[i];
                        pr[(px >> 16) & 0xFF]++; pg[(px >> 8) & 0xFF]++; pb[px & 0xFF]++;
                    }
                }
            }
            float area = (bb[2] - bb[0] + 1f) * (bb[3] - bb[1] + 1f);
            if (solid > 0.60f * area) {
                int[] pc = {median(pr, solid), median(pg, solid), median(pb, solid)};
                int[] mark = new int[n * n];
                int markArea = 0;
                for (int i = 0; i < m.length; i++) {
                    if (m[i] <= 250) continue;
                    mark[i] = ramp(dist(argb[i], pc), 60f, 4f);
                    if (mark[i] > 128) markArea++;
                }
                float frac = markArea / (float) solid;
                if (frac >= 0.12f) {
                    System.arraycopy(mark, 0, m, 0, m.length);        // logo on a plate
                } else if (frac >= 0.01f) {
                    for (int i = 0; i < m.length; i++) {               // small cut-outs
                        m[i] = m[i] * (255 - mark[i]) / 255;
                    }
                }
                bb = bbox(m, n);
            }
        }

        for (int i = 0; i < m.length; i++) mPixels[i] = (byte) m[i];
        ByteBuffer buffer = ByteBuffer.wrap(mPixels);
        buffer.rewind();
        mAlphaBitmap.copyPixelsFromBuffer(buffer);
        if (bb == null) return;

        Bitmap src = mAlphaBitmap.copy(Config.ALPHA_8, false);
        float gw = bb[2] - bb[0] + 1, gh = bb[3] - bb[1] + 1;
        float box = 2 * visHalf * GLYPH_BOX;
        float aspect = Math.max(1f, gw / gh);
        float f = Math.min(box * Math.min(1.35f, (float) Math.sqrt(aspect)) / gw, box / gh);
        float w = gw * f, h = gh * f;
        mAlphaBitmap.eraseColor(0);
        android.graphics.RectF dst =
                new android.graphics.RectF(c - w / 2, c - h / 2, c + w / 2, c + h / 2);
        mAlphaCanvas.drawBitmap(src, new Rect(bb[0], bb[1], bb[2] + 1, bb[3] + 1), dst,
                new Paint(FILTER_BITMAP_FLAG));
        src.recycle();
    }

    private static float dist(int px, int[] c) {
        float r = ((px >> 16) & 0xFF) - c[0], g = ((px >> 8) & 0xFF) - c[1], b = (px & 0xFF) - c[2];
        return (float) Math.sqrt(r * r + g * g + b * b);
    }

    private static int ramp(float d, float threshold, float gain) {
        return Math.max(0, Math.min(255, Math.round((d - threshold) * gain)));
    }

    /** {x0, y0, x1, y1} of pixels above 24, or null when empty. */
    private static int[] bbox(int[] m, int n) {
        int x0 = n, y0 = n, x1 = -1, y1 = -1;
        for (int y = 0; y < n; y++) {
            for (int x = 0; x < n; x++) {
                if (m[y * n + x] > 24) {
                    if (x < x0) x0 = x;
                    if (x > x1) x1 = x;
                    if (y < y0) y0 = y;
                    if (y > y1) y1 = y;
                }
            }
        }
        return x1 < x0 ? null : new int[] {x0, y0, x1, y1};
    }

    private static final float GLYPH_BOX = 0.50f;

    private static int median(int[] hist, int total) {
        int acc = 0;
        for (int i = 0; i < 256; i++) {
            acc += hist[i];
            if (acc * 2 >= total) return i;
        }
        return 0;
    }

    @Override
    public void draw(Canvas canvas) {
        canvas.drawBitmap(mAlphaBitmap, mSrcRect, getBounds(), mDrawPaint);
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }

    @Override
    public void setAlpha(int i) {
        mDrawPaint.setAlpha(i);
    }

    @Override
    public void setColorFilter(ColorFilter colorFilter) {
        mDrawPaint.setColorFilter(colorFilter);
    }
}

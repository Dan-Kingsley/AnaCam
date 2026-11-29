package net.sourceforge.opencamera.looks;

import android.graphics.Bitmap;

/** Applies a Look to a bitmap (in place, multi-threaded).
 */
public class LookApplier {
    /** @param bitmap Must be mutable and ARGB_8888. Alpha is left alone.
     */
    public static void apply(final Bitmap bitmap, final Look look) {
        final int width = bitmap.getWidth();
        final int height = bitmap.getHeight();
        final int n = look.size;
        final float s = n - 1;
        final float [] tone = look.toneTable();
        // per 8 bit input value: the base cell index in the LUT, and the fraction within it
        final int [] idx = new int[256];
        final float [] frac = new float[256];
        for(int i=0;i<256;i++) {
            float t = tone[i] * s;
            int i0 = Math.min((int)t, n - 2);
            idx[i] = i0;
            frac[i] = t - i0;
        }
        final float intensity = look.intensity;
        final float [] lut = look.lut;
        final int n_threads = Math.max(1, Math.min(Runtime.getRuntime().availableProcessors(), 8));
        Thread [] threads = new Thread[n_threads];
        final Throwable [] error = new Throwable[1];
        for(int t=0;t<n_threads;t++) {
            final int y_start = (int)((long)height * t / n_threads);
            final int y_end = (int)((long)height * (t + 1) / n_threads);
            threads[t] = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        int rows_per_band = Math.max(1, (1 << 20) / Math.max(1, width));
                        int [] pixels = new int[rows_per_band * width];
                        final int dr = 3;
                        final int dg = 3 * n;
                        final int db = 3 * n * n;
                        for(int by=y_start;by<y_end;by+=rows_per_band) {
                            int rows = Math.min(rows_per_band, y_end - by);
                            int count = rows * width;
                            // (getPixels/setPixels on different row ranges from several threads is fine)
                            synchronized( bitmap ) {
                                bitmap.getPixels(pixels, 0, width, 0, by, width, rows);
                            }
                            for(int i=0;i<count;i++) {
                                int p = pixels[i];
                                int r = (p >> 16) & 255;
                                int g = (p >> 8) & 255;
                                int b = p & 255;
                                float fr = frac[r], fg = frac[g], fb = frac[b];
                                int base = idx[b] * db + idx[g] * dg + idx[r] * dr;
                                float or, og, ob;
                                {
                                    int o000 = base, o100 = base + dr, o010 = base + dg, o110 = o010 + dr;
                                    int o001 = base + db, o101 = o001 + dr, o011 = o001 + dg, o111 = o011 + dr;
                                    float r00 = lut[o000] + (lut[o100] - lut[o000]) * fr;
                                    float r10 = lut[o010] + (lut[o110] - lut[o010]) * fr;
                                    float r01 = lut[o001] + (lut[o101] - lut[o001]) * fr;
                                    float r11 = lut[o011] + (lut[o111] - lut[o011]) * fr;
                                    float a0 = r00 + (r10 - r00) * fg;
                                    float a1 = r01 + (r11 - r01) * fg;
                                    or = a0 + (a1 - a0) * fb;
                                    o000++; o100++; o010++; o110++; o001++; o101++; o011++; o111++;
                                    r00 = lut[o000] + (lut[o100] - lut[o000]) * fr;
                                    r10 = lut[o010] + (lut[o110] - lut[o010]) * fr;
                                    r01 = lut[o001] + (lut[o101] - lut[o001]) * fr;
                                    r11 = lut[o011] + (lut[o111] - lut[o011]) * fr;
                                    a0 = r00 + (r10 - r00) * fg;
                                    a1 = r01 + (r11 - r01) * fg;
                                    og = a0 + (a1 - a0) * fb;
                                    o000++; o100++; o010++; o110++; o001++; o101++; o011++; o111++;
                                    r00 = lut[o000] + (lut[o100] - lut[o000]) * fr;
                                    r10 = lut[o010] + (lut[o110] - lut[o010]) * fr;
                                    r01 = lut[o001] + (lut[o101] - lut[o001]) * fr;
                                    r11 = lut[o011] + (lut[o111] - lut[o011]) * fr;
                                    a0 = r00 + (r10 - r00) * fg;
                                    a1 = r01 + (r11 - r01) * fg;
                                    ob = a0 + (a1 - a0) * fb;
                                }
                                if( intensity != 1.0f ) {
                                    float tr = tone[r], tg = tone[g], tb = tone[b];
                                    or = tr + (or - tr) * intensity;
                                    og = tg + (og - tg) * intensity;
                                    ob = tb + (ob - tb) * intensity;
                                }
                                int ir = (int)(or * 255.0f + 0.5f);
                                int ig = (int)(og * 255.0f + 0.5f);
                                int ib = (int)(ob * 255.0f + 0.5f);
                                ir = ir < 0 ? 0 : (ir > 255 ? 255 : ir);
                                ig = ig < 0 ? 0 : (ig > 255 ? 255 : ig);
                                ib = ib < 0 ? 0 : (ib > 255 ? 255 : ib);
                                pixels[i] = (p & 0xFF000000) | (ir << 16) | (ig << 8) | ib;
                            }
                            synchronized( bitmap ) {
                                bitmap.setPixels(pixels, 0, width, 0, by, width, rows);
                            }
                        }
                    }
                    catch(Throwable e) {
                        synchronized( error ) {
                            error[0] = e;
                        }
                    }
                }
            }, "LookApplier-" + t);
            threads[t].start();
        }
        for(Thread thread : threads) {
            try {
                thread.join();
            }
            catch(InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while applying look", e);
            }
        }
        synchronized( error ) {
            if( error[0] != null ) {
                if( error[0] instanceof OutOfMemoryError )
                    throw (OutOfMemoryError)error[0];
                throw new IllegalStateException("failed to apply look", error[0]);
            }
        }
    }
}

package net.sourceforge.opencamera.cameracontroller;

import android.graphics.Bitmap;

/** Edge preserving noise reduction for the developed 8 bit image: a 5x5 luma-guided bilateral filter whose strength
 *  grows in the shadows (where lifted sensor noise is worst), followed by a wider blur of the chroma channels.
 */
public class MaxResDenoise {
    private static final int HALO = 6;
    private static final int CHUNK = 64;
    private static final int SIGMA_LEVELS = 16;

    /** @param strength 0 disables; 1 is the default strength. */
    public static void apply(final Bitmap bitmap, final float strength, final float sharpen) {
        if( strength <= 0.0f && sharpen <= 0.0f )
            return;
        final int width = bitmap.getWidth(), height = bitmap.getHeight();
        // range weights: [sigma level][|luma difference|]
        final float [][] range = new float[SIGMA_LEVELS][256];
        for(int s=0;s<SIGMA_LEVELS;s++) {
            float dark = 1.0f - s / (float)(SIGMA_LEVELS - 1); // 1 = darkest
            float sigma = Math.max(0.01f, (4.0f + 16.0f * dark) * strength);
            for(int d=0;d<256;d++)
                range[s][d] = (float)Math.exp(-0.5 * (d / sigma) * (d / sigma));
        }
        final float [] spatial = new float[25];
        for(int dy=-2;dy<=2;dy++)
            for(int dx=-2;dx<=2;dx++)
                spatial[(dy + 2) * 5 + dx + 2] = (float)Math.exp(-(dx * dx + dy * dy) / (2.0 * 1.4 * 1.4));
        final int n_chunks = (height + CHUNK - 1) / CHUNK;
        final int n_threads = Math.max(1, Math.min(Runtime.getRuntime().availableProcessors(), 8));
        final int [] next = new int[1];
        final Throwable [] error = new Throwable[1];
        Thread [] threads = new Thread[n_threads];
        for(int t=0;t<n_threads;t++) {
            threads[t] = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        while( true ) {
                            int chunk;
                            synchronized( next ) {
                                chunk = next[0]++;
                            }
                            if( chunk >= n_chunks )
                                break;
                            processChunk(bitmap, width, height, chunk * CHUNK, Math.min(height, (chunk + 1) * CHUNK), range, spatial, sharpen);
                        }
                    }
                    catch(Throwable e) {
                        synchronized( error ) {
                            error[0] = e;
                        }
                    }
                }
            }, "MaxResDenoise-" + t);
            threads[t].start();
        }
        for(Thread thread : threads) {
            try {
                thread.join();
            }
            catch(InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while denoising", e);
            }
        }
        synchronized( error ) {
            if( error[0] != null )
                throw new IllegalStateException("failed to denoise", error[0]);
        }
    }

    private static void processChunk(Bitmap bitmap, int width, int height, int y0, int y1, float [][] range, float [] spatial, float sharpen) {
        int b0 = Math.max(0, y0 - HALO), b1 = Math.min(height, y1 + HALO);
        int rows = b1 - b0;
        int [] px = new int[rows * width];
        synchronized( bitmap ) {
            bitmap.getPixels(px, 0, width, 0, b0, width, rows);
        }
        float [] r = new float[rows * width], g = new float[rows * width], b = new float[rows * width];
        int [] luma = new int[rows * width];
        for(int i=0;i<px.length;i++) {
            int p = px[i];
            int pr = (p >> 16) & 255, pg = (p >> 8) & 255, pb = p & 255;
            luma[i] = (pr * 77 + pg * 150 + pb * 29) >> 8;
            r[i] = pr;
            g[i] = pg;
            b[i] = pb;
        }
        // bilateral
        float [] fr = new float[rows * width], fg = new float[rows * width], fb = new float[rows * width];
        for(int y=0;y<rows;y++) {
            for(int x=0;x<width;x++) {
                int i = y * width + x;
                int yc = luma[i];
                float [] rw = range[Math.min(SIGMA_LEVELS - 1, yc * SIGMA_LEVELS / 140)];
                float sr = 0, sg = 0, sb = 0, sw = 0;
                for(int dy=-2;dy<=2;dy++) {
                    int yy = y + dy;
                    yy = yy < 0 ? 0 : (yy >= rows ? rows - 1 : yy);
                    for(int dx=-2;dx<=2;dx++) {
                        int xx = x + dx;
                        xx = xx < 0 ? 0 : (xx >= width ? width - 1 : xx);
                        int j = yy * width + xx;
                        int d = luma[j] - yc;
                        float w = spatial[(dy + 2) * 5 + dx + 2] * rw[d < 0 ? -d : d];
                        sr += r[j] * w;
                        sg += g[j] * w;
                        sb += b[j] * w;
                        sw += w;
                    }
                }
                float inv = 1.0f / sw;
                fr[i] = sr * inv;
                fg[i] = sg * inv;
                fb[i] = sb * inv;
            }
        }
        // chroma: replace with a wide box-blurred (twice) version of the chroma, keeping the filtered luma
        float [] cr = new float[rows * width], cb = new float[rows * width], yl = new float[rows * width];
        for(int i=0;i<yl.length;i++) {
            float y = 0.299f * fr[i] + 0.587f * fg[i] + 0.114f * fb[i];
            yl[i] = y;
            cr[i] = fr[i] - y;
            cb[i] = fb[i] - y;
        }
        for(int pass=0;pass<2;pass++) {
            boxBlur(cr, width, rows, 2);
            boxBlur(cb, width, rows, 2);
        }
        if( sharpen > 0.0f ) {
            // unsharp mask on the (already denoised) luma
            float [] bl = yl.clone();
            boxBlur(bl, width, rows, 1);
            boxBlur(bl, width, rows, 1);
            for(int i=0;i<yl.length;i++) {
                float d = yl[i] - bl[i];
                float ad = d < 0 ? -d : d;
                // core out tiny differences (residual noise), and limit overshoot
                float k = ad < 1.5f ? ad / 1.5f : 1.0f;
                d *= k;
                if( d > 40.0f )
                    d = 40.0f;
                else if( d < -40.0f )
                    d = -40.0f;
                yl[i] += sharpen * d;
            }
        }
        int [] out = new int[(y1 - y0) * width];
        for(int y=y0;y<y1;y++) {
            for(int x=0;x<width;x++) {
                int i = (y - b0) * width + x;
                float yy = yl[i];
                float rr = yy + cr[i], bb = yy + cb[i];
                float gg = (yy - 0.299f * rr - 0.114f * bb) / 0.587f;
                int ir = clamp(rr), ig = clamp(gg), ib = clamp(bb);
                out[(y - y0) * width + x] = 0xFF000000 | (ir << 16) | (ig << 8) | ib;
            }
        }
        synchronized( bitmap ) {
            bitmap.setPixels(out, 0, width, 0, y0, width, y1 - y0);
        }
    }

    private static int clamp(float v) {
        int i = (int)(v + 0.5f);
        return i < 0 ? 0 : (i > 255 ? 255 : i);
    }

    /** Separable box blur of the given radius, with clamped edges. */
    private static void boxBlur(float [] a, int width, int rows, int radius) {
        float [] tmp = new float[Math.max(width, rows)];
        float inv = 1.0f / (2 * radius + 1);
        for(int y=0;y<rows;y++) {
            int base = y * width;
            float sum = 0;
            for(int k=-radius;k<=radius;k++)
                sum += a[base + Math.min(width - 1, Math.max(0, k))];
            for(int x=0;x<width;x++) {
                tmp[x] = sum * inv;
                sum += a[base + Math.min(width - 1, x + radius + 1)] - a[base + Math.max(0, x - radius)];
            }
            System.arraycopy(tmp, 0, a, base, width);
        }
        for(int x=0;x<width;x++) {
            float sum = 0;
            for(int k=-radius;k<=radius;k++)
                sum += a[Math.min(rows - 1, Math.max(0, k)) * width + x];
            for(int y=0;y<rows;y++) {
                tmp[y] = sum * inv;
                sum += a[Math.min(rows - 1, y + radius + 1) * width + x] - a[Math.max(0, y - radius) * width + x];
            }
            for(int y=0;y<rows;y++)
                a[y * width + x] = tmp[y];
        }
    }
}

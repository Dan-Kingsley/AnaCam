package net.sourceforge.opencamera.cameracontroller;

import android.util.Log;

import net.sourceforge.opencamera.MyDebug;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.List;

/** Merges several maximum resolution Bayer frames of the same scene into one - for HDR (frames with different exposures) and noise
 *  reduction (frames with the same exposure).
 *  <p>
 *  The existing HDR and noise reduction code works on bitmaps in the Java heap, which can't cope with 50 megapixels. This works
 *  directly on the (remosaiced, 16-bit) Bayer data before demosaicing: frames are aligned (a global translation, estimated on a
 *  pyramid of downsampled luminance, in whole 2x2 Bayer cells so the mosaic stays valid), then combined per pixel as a weighted
 *  average of the estimated scene radiance, ignoring clipped or noise-floor pixels (HDR) and pixels that disagree with the
 *  reference frame (moving subjects). Only one frame is loaded at a time, so memory stays bounded however many frames there
 *  are.
 */
public class MaxResMerge {
    private static final String TAG = "MaxResMerge";

    /** One of the frames to merge.
     */
    public static class Frame {
        public final MaxResJob job;
        /** Relative exposure (exposure time times sensitivity); only the ratios between frames matter. */
        public final double exposure;

        public Frame(MaxResJob job) {
            this.job = job;
            double e = (double)job.exposure_time_ns * Math.max(1, job.iso);
            this.exposure = e > 0.0 ? e : 1.0;
        }
    }

    /** Supplies the (remosaiced, tightly packed 16-bit little endian) pixels of a frame. Called once per frame, in order; the
     *  returned buffer is no longer needed (and may be reused or freed) after the next call.
     */
    public interface PixelSource {
        ByteBuffer load(Frame frame) throws java.io.IOException;
    }

    /** The merged image.
     */
    public static class Result {
        /** Tightly packed 16-bit little endian Bayer data (black level 0). */
        public ByteBuffer pixels;
        /** The data number representing a radiance of 1.0 (that of the reference frame's white level). */
        public int unit;
        public int width;
        public int height;
    }

    /** Per pixel weights, and the thresholds used, for a frame.
     */
    private static class FrameParams {
        final float [] black = new float[4];
        final float [] range = new float[4];
        final float [] noise_s = new float[4];
        final float [] noise_o = new float[4];
        final float inv_scale; // radiance = value * inv_scale
        final float scale; // exposure relative to the reference: value = radiance * scale

        FrameParams(MaxResJob job, int cfa, float scale) {
            this.scale = scale;
            this.inv_scale = 1.0f / scale;
            int [] pattern = MaxResJpeg.bayerPattern(cfa);
            for(int pos=0;pos<4;pos++) {
                black[pos] = job.black_level[pos];
                range[pos] = Math.max(1.0f, job.white_level - job.black_level[pos]);
                int colour = pattern != null ? pattern[pos] : 1;
                if( job.noise_profile != null && job.noise_profile.length >= 6 ) {
                    noise_s[pos] = (float)job.noise_profile[colour * 2];
                    noise_o[pos] = (float)job.noise_profile[colour * 2 + 1];
                }
                else {
                    noise_s[pos] = 2.0e-4f;
                    noise_o[pos] = 5.0e-7f;
                }
            }
        }
    }

    /** Allocates a buffer outside the Java heap. (On Android, ByteBuffer.allocateDirect() memory counts towards the Java heap limit,
     *  which a few 50MP buffers would exceed, so this maps an unlinked temporary file instead.)
     */
    public static ByteBuffer allocateNative(int size) throws java.io.IOException {
        java.io.File file = java.io.File.createTempFile("maxres", ".tmp");
        try {
            java.io.RandomAccessFile raf = new java.io.RandomAccessFile(file, "rw");
            try {
                raf.setLength(size);
                return raf.getChannel().map(java.nio.channels.FileChannel.MapMode.READ_WRITE, 0, size);
            }
            finally {
                raf.close();
            }
        }
        finally {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
        }
    }

    private static final float SATURATED = 0.96f; // normalised value above which a pixel is treated as clipped
    private static final float NOISE_FLOOR = 0.015f; // normalised value below which a pixel carries little information

    /** Merges the frames.
     * @param frames    The frames; the one at index reference_index is the reference (the others are aligned to it and
     *                  compared against it). For HDR it should be the middle exposure.
     * @param hdr       True for frames with different exposures (HDR); false for noise reduction (the same exposure).
     */
    public static Result merge(List<Frame> frames, int reference_index, int width, int height, int cfa, boolean hdr, PixelSource source) throws java.io.IOException {
        if( frames.isEmpty() )
            throw new IllegalArgumentException("no frames");
        long start_time = System.currentTimeMillis();
        final Frame reference = frames.get(reference_index);
        double min_scale = 1.0;
        for(Frame frame : frames) {
            if( hdr )
                min_scale = Math.min(min_scale, frame.exposure / reference.exposure);
        }
        // radiance can be up to 1/min_scale (e.g., 4 for a frame two stops darker than the reference)
        final float max_radiance = (float)Math.max(1.0, 1.0 / min_scale);
        final int unit = (int)Math.floor(65535.0 / max_radiance);

        // accumulators: weighted sum of radiance, and sum of weights
        ByteBuffer num_bytes = allocateNative(width * height * 4).order(ByteOrder.nativeOrder());
        ByteBuffer den_bytes = allocateNative(width * height * 4).order(ByteOrder.nativeOrder());
        FloatBuffer num = num_bytes.asFloatBuffer();
        FloatBuffer den = den_bytes.asFloatBuffer();

        // reference first
        ByteBuffer ref_pixels = source.load(reference);
        ShortBuffer ref = ref_pixels.duplicate().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
        FrameParams ref_params = new FrameParams(reference.job, cfa, 1.0f);
        accumulate(ref, ref_params, null, null, hdr, width, height, 0, 0, num, den, true);
        float [] [] ref_pyramid = lumaPyramid(ref, ref_params, width, height);

        // then each other frame
        for(int i=0;i<frames.size();i++) {
            if( i == reference_index )
                continue;
            Frame frame = frames.get(i);
            ByteBuffer pixels = source.load(frame);
            ShortBuffer cur = pixels.duplicate().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
            float scale = hdr ? (float)(frame.exposure / reference.exposure) : 1.0f;
            FrameParams params = new FrameParams(frame.job, cfa, scale);
            float [] [] pyramid = lumaPyramid(cur, params, width, height);
            int [] shift = align(ref_pyramid, pyramid, width / 2, height / 2);
            // the pyramid's first level is at half resolution (one pixel per 2x2 Bayer cell), so the shift in whole cells is an even
            // number of pixels, which keeps the Bayer pattern lined up
            int dx = shift[0] * 2;
            int dy = shift[1] * 2;
            if( MyDebug.LOG )
                Log.d(TAG, "frame " + i + ": scale " + scale + " shift " + dx + "," + dy);
            accumulate(cur, params, ref, ref_params, hdr, width, height, dx, dy, num, den, false);
        }

        // result: weighted average, as 16 bit data (with the data number "unit" representing a radiance of 1.0)
        final ByteBuffer out_bytes = allocateNative(width * height * 2).order(ByteOrder.LITTLE_ENDIAN);
        final ShortBuffer out = out_bytes.asShortBuffer();
        runBands(height, new BandTask() {
            @Override
            public void run(int y_start, int y_end, int width_, FloatBuffer n, FloatBuffer d, ShortBuffer o) {
                for(int y=y_start;y<y_end;y++) {
                    int base = y * width_;
                    for(int x=0;x<width_;x++) {
                        float w = d.get(base + x);
                        float r = w > 0.0f ? n.get(base + x) / w : 0.0f;
                        int dn = Math.round(r * unit);
                        o.put(base + x, (short)(dn < 0 ? 0 : (dn > 65535 ? 65535 : dn)));
                    }
                }
            }
        }, width, num, den, out);

        Result result = new Result();
        result.pixels = out_bytes;
        result.unit = unit;
        result.width = width;
        result.height = height;
        if( MyDebug.LOG )
            Log.d(TAG, "merged " + frames.size() + " frames in " + (System.currentTimeMillis() - start_time) + "ms");
        return result;
    }

    private interface BandTask {
        void run(int y_start, int y_end, int width, FloatBuffer num, FloatBuffer den, ShortBuffer out);
    }

    /** Runs a task over bands of rows on several threads.
     */
    private static void runBands(final int height, final BandTask task, final int width, final FloatBuffer num, final FloatBuffer den, final ShortBuffer out) {
        int n_threads = Math.max(1, Math.min(Runtime.getRuntime().availableProcessors(), 8));
        Thread [] threads = new Thread[n_threads];
        final Throwable [] error = new Throwable[1];
        for(int t=0;t<n_threads;t++) {
            final int y_start = (int)((long)height * t / n_threads) & ~1;
            final int y_end = t == n_threads - 1 ? height : ((int)((long)height * (t + 1) / n_threads) & ~1);
            threads[t] = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        task.run(y_start, y_end, width, num.duplicate(), den.duplicate(), out != null ? out.duplicate() : null);
                    }
                    catch(Throwable e) {
                        synchronized( error ) {
                            error[0] = e;
                        }
                    }
                }
            }, "MaxResMerge-" + t);
            threads[t].start();
        }
        for(Thread thread : threads) {
            try {
                thread.join();
            }
            catch(InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while merging", e);
            }
        }
        synchronized( error ) {
            if( error[0] instanceof OutOfMemoryError )
                throw (OutOfMemoryError)error[0];
            else if( error[0] != null )
                throw new IllegalStateException("failed to merge", error[0]);
        }
    }

    /** Adds a frame into the accumulators.
     * @param ref        The reference frame's pixels, to compare against for rejecting moving subjects (null if this is the reference).
     * @param dx         Horizontal offset in pixels (even) of this frame relative to the reference: output pixel (x, y) takes
     *                   this frame's pixel (x + dx, y + dy).
     */
    private static void accumulate(final ShortBuffer frame, final FrameParams p, final ShortBuffer ref, final FrameParams ref_params, final boolean hdr,
                                   final int width, final int height, final int dx, final int dy, final FloatBuffer num, final FloatBuffer den, final boolean is_reference) {
        runBands(height, new BandTask() {
            @Override
            public void run(int y_start, int y_end, int width_, FloatBuffer n, FloatBuffer d, ShortBuffer ignored) {
                ShortBuffer f = frame.duplicate();
                ShortBuffer rf = ref != null ? ref.duplicate() : null;
                for(int y=y_start;y<y_end;y++) {
                    int sy = y + dy;
                    if( sy < 0 || sy >= height )
                        continue;
                    int row_pos = (y & 1) * 2;
                    for(int x=0;x<width_;x++) {
                        int sx = x + dx;
                        if( sx < 0 || sx >= width_ )
                            continue;
                        int pos = row_pos + (x & 1);
                        float v = ((f.get(sy * width_ + sx) & 0xFFFF) - p.black[pos]) / p.range[pos];
                        float w;
                        if( hdr ) {
                            if( v >= SATURATED ) {
                                // clipped: no information (but the reference still contributes a little, so there's always a result)
                                w = is_reference ? 1.0e-3f : 0.0f;
                            }
                            else {
                                // favour mid-tones, and longer exposures (which have a better signal to noise ratio)
                                float t = 2.0f * v - 1.0f;
                                t *= t;
                                t *= t * t; // |2v-1|^6
                                w = Math.max(1.0e-3f, 1.0f - t) * p.scale;
                                if( v < NOISE_FLOOR )
                                    w *= 0.05f;
                            }
                        }
                        else {
                            w = 1.0f;
                        }
                        float r = v * p.inv_scale;
                        if( !is_reference && w > 0.0f ) {
                            // reject pixels that disagree with the reference, e.g., because something moved
                            float vr = ((rf.get(y * width_ + x) & 0xFFFF) - ref_params.black[pos]) / ref_params.range[pos];
                            boolean valid = v > NOISE_FLOOR && v < SATURATED - 0.03f && vr > NOISE_FLOOR && vr < SATURATED - 0.03f;
                            if( valid || !hdr ) {
                                float rr = vr; // reference radiance (the reference has scale 1)
                                float var = (p.noise_s[pos] * Math.max(v, 0.0f) + p.noise_o[pos]) * p.inv_scale * p.inv_scale
                                        + ref_params.noise_s[pos] * Math.max(vr, 0.0f) + ref_params.noise_o[pos];
                                float sigma = (float)Math.sqrt(var);
                                float diff = Math.abs(r - rr);
                                if( diff > 3.5f * sigma + 0.08f * Math.max(r, rr) ) {
                                    w = 0.0f;
                                }
                            }
                        }
                        if( w > 0.0f ) {
                            int index = y * width_ + x;
                            if( is_reference ) {
                                n.put(index, w * r);
                                d.put(index, w);
                            }
                            else {
                                n.put(index, n.get(index) + w * r);
                                d.put(index, d.get(index) + w);
                            }
                        }
                    }
                }
            }
        }, width, num, den, null);
    }

    // alignment

    /** Builds a pyramid of luminance images (level 0 is one pixel per 2x2 Bayer cell, each further level half the size). The
     *  luminance is the scene radiance, compressed with a square root so that exposures can be compared.
     */
    private static float [] [] lumaPyramid(ShortBuffer m, FrameParams p, int width, int height) {
        final int levels = 4;
        float [] [] pyramid = new float[levels][];
        int w = width / 2;
        int h = height / 2;
        float [] level0 = new float[w * h];
        ShortBuffer s = m.duplicate();
        for(int cy=0;cy<h;cy++) {
            int row0 = (cy * 2) * width;
            int row1 = row0 + width;
            for(int cx=0;cx<w;cx++) {
                int x = cx * 2;
                float sum = 0.0f;
                sum += Math.max(0.0f, ((s.get(row0 + x) & 0xFFFF) - p.black[0]) / p.range[0]);
                sum += Math.max(0.0f, ((s.get(row0 + x + 1) & 0xFFFF) - p.black[1]) / p.range[1]);
                sum += Math.max(0.0f, ((s.get(row1 + x) & 0xFFFF) - p.black[2]) / p.range[2]);
                sum += Math.max(0.0f, ((s.get(row1 + x + 1) & 0xFFFF) - p.black[3]) / p.range[3]);
                float radiance = 0.25f * sum * p.inv_scale;
                level0[cy * w + cx] = (float)Math.sqrt(Math.min(radiance, 8.0f));
            }
        }
        pyramid[0] = level0;
        int lw = w;
        int lh = h;
        for(int l=1;l<levels;l++) {
            float [] src = pyramid[l - 1];
            int nw = lw / 2;
            int nh = lh / 2;
            float [] dst = new float[nw * nh];
            for(int y=0;y<nh;y++) {
                for(int x=0;x<nw;x++) {
                    dst[y * nw + x] = 0.25f * (src[(2*y) * lw + 2*x] + src[(2*y) * lw + 2*x + 1] + src[(2*y+1) * lw + 2*x] + src[(2*y+1) * lw + 2*x + 1]);
                }
            }
            pyramid[l] = dst;
            lw = nw;
            lh = nh;
        }
        return pyramid;
    }

    /** Estimates the translation of cur relative to ref (so that ref(x, y) matches cur(x + dx, y + dy)), in units of level 0
     *  pixels, coarse to fine.
     */
    static int [] align(float [] [] ref, float [] [] cur, int w0, int h0) {
        int levels = ref.length;
        int sx = 0;
        int sy = 0;
        for(int l=levels-1;l>=0;l--) {
            int lw = w0 >> l;
            int lh = h0 >> l;
            int radius = l == levels - 1 ? 6 : 2;
            int [] best = search(ref[l], cur[l], lw, lh, sx, sy, radius);
            sx = best[0];
            sy = best[1];
            if( l > 0 ) {
                sx *= 2;
                sy *= 2;
            }
        }
        return new int[]{ sx, sy };
    }

    private static int [] search(float [] ref, float [] cur, int w, int h, int cx, int cy, int radius) {
        double best_cost = Double.MAX_VALUE;
        int best_x = cx;
        int best_y = cy;
        // compare over the central region only (so that every shift being tried has data), sampling sparsely at large sizes
        int margin = Math.max(radius + Math.abs(cx), radius + Math.abs(cy)) + 2;
        int x_start = Math.max(margin, w / 8);
        int x_end = Math.min(w - margin, w - w / 8);
        int y_start = Math.max(margin, h / 8);
        int y_end = Math.min(h - margin, h - h / 8);
        if( x_end - x_start < 8 || y_end - y_start < 8 )
            return new int[]{ cx, cy };
        int step = Math.max(1, Math.min(w, h) / 400);
        for(int dy=cy-radius;dy<=cy+radius;dy++) {
            for(int dx=cx-radius;dx<=cx+radius;dx++) {
                double cost = 0.0;
                long count = 0;
                for(int y=y_start;y<y_end;y+=step) {
                    int ry = y * w;
                    int cyy = (y + dy) * w;
                    for(int x=x_start;x<x_end;x+=step) {
                        float diff = ref[ry + x] - cur[cyy + x + dx];
                        cost += diff < 0 ? -diff : diff;
                        count++;
                    }
                }
                cost /= Math.max(1, count);
                // prefer smaller shifts when it's a tie
                cost += 1.0e-6 * (Math.abs(dx) + Math.abs(dy));
                if( cost < best_cost ) {
                    best_cost = cost;
                    best_x = dx;
                    best_y = dy;
                }
            }
        }
        return new int[]{ best_x, best_y };
    }
}

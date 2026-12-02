package net.sourceforge.opencamera.cameracontroller;

import android.graphics.Bitmap;
import android.util.Log;

import net.sourceforge.opencamera.MyDebug;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;

/** Develops a full resolution Bayer RAW image (as output by MaxResRaw.convert()) into a JPEG.
 *  <p>
 *  Camera2 can't output JPEG at the sensor's maximum resolution on devices such as the Pixel 9 Pro (only RAW is
 *  offered), so for "RAW + JPEG" photos at maximum resolution we make the JPEG ourselves: black level subtraction,
 *  white balance, bilinear demosaic, colour matrix to sRGB and an sRGB tone curve. It's a basic conversion, with none
 *  of the manufacturer's multi-frame processing, noise reduction or lens shading correction.
 */
public class MaxResJpeg {
    private static final String TAG = "MaxResJpeg";

    private static final int COLOUR_R = 0;
    private static final int COLOUR_G = 1;
    private static final int COLOUR_B = 2;

    /** Colours of a 2x2 Bayer cell (row-major) for SENSOR_INFO_COLOR_FILTER_ARRANGEMENT; null if unsupported.
     */
    static int [] bayerPattern(int cfa) {
        switch( cfa ) {
            case 0: // RGGB
                return new int[]{COLOUR_R, COLOUR_G, COLOUR_G, COLOUR_B};
            case 1: // GRBG
                return new int[]{COLOUR_G, COLOUR_R, COLOUR_B, COLOUR_G};
            case 2: // GBRG
                return new int[]{COLOUR_G, COLOUR_B, COLOUR_R, COLOUR_G};
            case 3: // BGGR
                return new int[]{COLOUR_B, COLOUR_G, COLOUR_G, COLOUR_R};
        }
        return null;
    }

    /** No tone mapping: a plain linear to sRGB conversion (values above 1.0 are clipped). */
    public static final int TONE_NONE = 0;
    /** For merged HDR frames: lifts the shadows and holds back the highlights strongly. */
    public static final int TONE_HDR = 1;
    /** Dynamic range optimisation of a single frame. */
    public static final int TONE_DRO = 2;
    /** The default: sets the exposure to suit the scene, lifts the shadows moderately, and rolls off the highlights. See MaxResTone. */
    public static final int TONE_AUTO = 3;

    /** Parameters for developing an image.
     */
    public static class Params {
        public int cfa; // SENSOR_INFO_COLOR_FILTER_ARRANGEMENT
        public float [] black_level = new float[]{0, 0, 0, 0}; // in 2x2 raster order (row 0 col 0, row 0 col 1, row 1 col 0, row 1 col 1)
        public float white_level = 1023.0f;
        /** The largest raw value that can occur, if it can be higher than white_level (merged HDR data holds values above 1.0 radiance). 0 to use white_level. */
        public float max_value;
        public float [] wb_gains = new float[]{1, 1, 1, 1}; // R, G_even, G_odd, B (COLOR_CORRECTION_GAINS)
        public float [] ccm = new float[]{1, 0, 0, 0, 1, 0, 0, 0, 1}; // row-major sensor (after white balance) to linear sRGB
        public int jpeg_quality = 90;
        public int exif_orientation = 1; // ExifInterface.ORIENTATION_*
        public float desqueeze = 1.0f; // anamorphic desqueeze: the output is this many times wider
        /** 0 for none (values above 1.0 are clipped), TONE_HDR to compress a wide dynamic range (merged HDR frames), or
         *  TONE_DRO to lift the shadows of a single frame. */
        public int tone_mode = TONE_AUTO;
        public float sharpen = 1.4f; // unsharp mask amount applied with the noise reduction
        public float denoise = 1.0f; // strength of the shadow-weighted noise reduction; 0 disables
        public float tone_white = 1.0f; // for TONE_HDR: the largest radiance (relative to the reference frame's white) that can occur
        public net.sourceforge.opencamera.looks.Look look; // look to apply, or null
        public byte [] exif_segment; // complete EXIF APP1 segment to put in the JPEG (if null, only the orientation is put in)
    }

    /** The width of the developed JPEG, taking into account anamorphic desqueeze.
     */
    public static int outputWidth(int width, float desqueeze) {
        return desqueeze != 1.0f ? Math.max(width, Math.round(width * desqueeze)) : width;
    }

    /** Develops the image into JPEG data.
     * @param pixels Tightly packed little endian 16-bit Bayer data (width*height*2 bytes).
     * @throws IllegalArgumentException for unsupported CFAs.
     * @throws OutOfMemoryError if the bitmap can't be allocated.
     */
    public static byte [] develop(ByteBuffer pixels, final int width, final int height, final Params params) {
        final int [] pattern = bayerPattern(params.cfa);
        if( pattern == null )
            throw new IllegalArgumentException("unsupported CFA " + params.cfa);
        if( width < 4 || height < 4 )
            throw new IllegalArgumentException("image too small");
        long start_time = System.currentTimeMillis();

        // lookup tables: raw value -> normalised, black subtracted, white balanced value, for each position in the 2x2 cell
        // (sized to the white level, so they stay in the CPU cache; larger values are clamped)
        final int lut_len = (int)Math.max(2.0f, Math.min(65535.0f, Math.ceil(Math.max(params.white_level, params.max_value)))) + 1;
        final float [][] lut = new float[4][lut_len];
        for(int pos=0;pos<4;pos++) {
            float black = params.black_level[pos];
            float range = Math.max(1.0f, params.white_level - black);
            int colour = pattern[pos];
            float gain;
            if( colour == COLOUR_R )
                gain = params.wb_gains[0];
            else if( colour == COLOUR_B )
                gain = params.wb_gains[3] * 1.03f; // slight warm bias, closer to the camera app's rendering
            else // the two green gains are normally equal
                gain = 0.5f * (params.wb_gains[1] + params.wb_gains[2]);
            for(int v=0;v<lut_len;v++) {
                float f = (v - black) / range * gain;
                lut[pos][v] = f < 0.0f ? 0.0f : f;
            }
        }
        final MaxResTone.Settings tone_settings = params.tone_mode == TONE_NONE ? null :
                (params.tone_mode == TONE_HDR ? MaxResTone.HDR : (params.tone_mode == TONE_DRO ? MaxResTone.DRO : MaxResTone.STANDARD));
        // output tone curve: linear [0,1] -> 8 bit sRGB
        final int tone_size = 4096;
        final byte [] tone = new byte[tone_size + 1];
        for(int i=0;i<=tone_size;i++) {
            double l = i / (double)tone_size;
            double s = l <= 0.0031308 ? 12.92 * l : 1.055 * Math.pow(l, 1.0 / 2.4) - 0.055;
            double v = Math.min(1.0, Math.max(0.0, s));
            if( tone_settings != null )
                v = MaxResTone.finish((float)v, tone_settings);
            tone[i] = (byte)Math.round(v * 255.0);
        }

        final int out_width = outputWidth(width, params.desqueeze);
        final Bitmap bitmap = Bitmap.createBitmap(out_width, height, Bitmap.Config.ARGB_8888);
        final ShortBuffer src_base = pixels.duplicate().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
        final float [] ccm = params.ccm;
        final MaxResTone.Map tone_map;
        if( params.tone_mode == TONE_NONE ) {
            tone_map = null;
        }
        else {
            tone_map = MaxResTone.build(src_base, width, height, pattern, lut, ccm, tone_settings);
        }
        final int n_threads = Math.max(1, Math.min(Runtime.getRuntime().availableProcessors(), 8));
        Thread [] threads = new Thread[n_threads];
        final Throwable [] error = new Throwable[1];
        for(int t=0;t<n_threads;t++) {
            final int y_start = (int)((long)height * t / n_threads) & ~1;
            final int y_end = t == n_threads-1 ? height : ((int)((long)height * (t+1) / n_threads) & ~1);
            threads[t] = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        developRows(src_base.duplicate(), width, out_width, height, pattern, lut, tone, tone_size, ccm, tone_map, bitmap, y_start, y_end);
                    }
                    catch(Throwable e) {
                        synchronized( error ) {
                            error[0] = e;
                        }
                    }
                }
            }, "MaxResJpeg-" + t);
            threads[t].start();
        }
        for(Thread thread : threads) {
            try {
                thread.join();
            }
            catch(InterruptedException e) {
                Thread.currentThread().interrupt();
                bitmap.recycle();
                throw new IllegalStateException("interrupted while developing RAW", e);
            }
        }
        synchronized( error ) {
            if( error[0] != null ) {
                bitmap.recycle();
                if( error[0] instanceof OutOfMemoryError )
                    throw (OutOfMemoryError)error[0];
                throw new IllegalStateException("failed to develop RAW", error[0]);
            }
        }
        if( MyDebug.LOG )
            Log.d(TAG, "time to demosaic: " + (System.currentTimeMillis() - start_time));

        if( params.denoise > 0.0f || params.sharpen > 0.0f ) {
            MaxResDenoise.apply(bitmap, params.denoise, params.sharpen);
            if( MyDebug.LOG )
                Log.d(TAG, "time after denoise: " + (System.currentTimeMillis() - start_time));
        }
        if( params.look != null ) {
            net.sourceforge.opencamera.looks.LookApplier.apply(bitmap, params.look);
            if( MyDebug.LOG )
                Log.d(TAG, "time after look: " + (System.currentTimeMillis() - start_time));
        }
        ByteArrayOutputStream stream = new ByteArrayOutputStream(width * height / 2);
        boolean ok = bitmap.compress(Bitmap.CompressFormat.JPEG, params.jpeg_quality, stream);
        bitmap.recycle();
        if( !ok )
            throw new IllegalStateException("failed to compress JPEG");
        byte [] jpeg = stream.toByteArray();
        jpeg = params.exif_segment != null ? insertSegment(jpeg, params.exif_segment) : insertExifOrientation(jpeg, params.exif_orientation);
        if( MyDebug.LOG )
            Log.d(TAG, "total time to develop: " + (System.currentTimeMillis() - start_time) + " size: " + jpeg.length);
        return jpeg;
    }

    /** Reads a row of 16 bit samples (reflecting row indices at the top/bottom edges), clamping to the LUT size.
     */
    private static void readRow(ShortBuffer src, int width, int height, int y, short [] row) {
        if( y < 0 )
            y = -y;
        else if( y >= height )
            y = 2 * (height - 1) - y;
        src.position(y * width);
        src.get(row, 0, width);
    }

    private static void developRows(ShortBuffer src, int width, int out_width, int height, int [] pattern, float [][] lut, byte [] tone, int tone_size, float [] ccm,
                                    MaxResTone.Map tone_map, Bitmap bitmap, int y_start, int y_end) {
        // for interpolating the tone map's gain across the row
        final int [] gain_x0 = tone_map != null ? new int[width] : null;
        final float [] gain_fx = tone_map != null ? new float[width] : null;
        final float [] gain_row = tone_map != null ? new float[width] : null;
        if( tone_map != null ) {
            for(int x=0;x<width;x++) {
                float f = (x + 0.5f) / tone_map.cell - 0.5f;
                if( f < 0.0f )
                    f = 0.0f;
                if( f > tone_map.gw - 1 )
                    f = tone_map.gw - 1;
                int x0 = Math.min((int)f, Math.max(0, tone_map.gw - 2));
                gain_x0[x] = x0;
                gain_fx[x] = tone_map.gw > 1 ? f - x0 : 0.0f;
            }
        }
        final int band_rows = 16;
        final int lut_max = lut[0].length - 1;
        final int [] out = new int[band_rows * width];
        // for horizontal resampling (anamorphic desqueeze): for each output pixel, the left source pixel and the weight (out of 256) of the right one
        final int [] resampled = out_width != width ? new int[band_rows * out_width] : null;
        int [] resample_left = null;
        int [] resample_weight = null;
        if( resampled != null ) {
            resample_left = new int[out_width];
            resample_weight = new int[out_width];
            double step = (width - 1) / (double)(out_width - 1);
            for(int x=0;x<out_width;x++) {
                double fx = x * step;
                int left = (int)fx;
                if( left >= width - 1 )
                    left = width - 2;
                resample_left[x] = left;
                resample_weight[x] = (int)Math.round((fx - left) * 256.0);
                if( resample_weight[x] > 256 )
                    resample_weight[x] = 256;
            }
        }
        final float m0 = ccm[0], m1 = ccm[1], m2 = ccm[2], m3 = ccm[3], m4 = ccm[4], m5 = ccm[5], m6 = ccm[6], m7 = ccm[7], m8 = ccm[8];
        final float tone_scale = tone_size;
        // 3 rows of source data, rotated as we go
        short [] row_m = new short[width];
        short [] row_c = new short[width];
        short [] row_p = new short[width];
        // for each position in the 2x2 cell: kind 0 = green with red horizontal neighbours, 1 = green with blue horizontal
        // neighbours, 2 = red, 3 = blue
        final int [] kind = new int[4];
        for(int pos=0;pos<4;pos++) {
            int colour = pattern[pos];
            if( colour == COLOUR_G ) {
                int horizontal_pos = (pos & 2) + ((pos + 1) & 1);
                kind[pos] = pattern[horizontal_pos] == COLOUR_R ? 0 : 1;
            }
            else {
                kind[pos] = colour == COLOUR_R ? 2 : 3;
            }
        }
        final float [] lut0 = lut[0], lut1 = lut[1], lut2 = lut[2], lut3 = lut[3];
        final float [][] lut_by_pos = new float[][]{ lut0, lut1, lut2, lut3 };
        readRow(src, width, height, y_start - 1, row_m);
        readRow(src, width, height, y_start, row_c);
        for(int by=y_start;by<y_end;by+=band_rows) {
            int rows = Math.min(band_rows, y_end - by);
            for(int r=0;r<rows;r++) {
                int y = by + r;
                readRow(src, width, height, y + 1, row_p);
                int row_pos = (y & 1) * 2;
                int row_pos_n = ((y + 1) & 1) * 2; // position row of the vertical neighbours
                int out_base = r * width;
                if( tone_map != null ) {
                    float fy = (y + 0.5f) / tone_map.cell - 0.5f;
                    if( fy < 0.0f )
                        fy = 0.0f;
                    if( fy > tone_map.gh - 1 )
                        fy = tone_map.gh - 1;
                    int y0 = Math.min((int)fy, Math.max(0, tone_map.gh - 2));
                    int y1 = Math.min(y0 + 1, tone_map.gh - 1);
                    float wy = tone_map.gh > 1 ? fy - y0 : 0.0f;
                    int row0 = y0 * tone_map.gw, row1 = y1 * tone_map.gw;
                    for(int x=0;x<width;x++) {
                        int x0 = gain_x0[x];
                        int x1 = Math.min(x0 + 1, tone_map.gw - 1);
                        float wx = gain_fx[x];
                        float top = tone_map.gain[row0 + x0] + (tone_map.gain[row0 + x1] - tone_map.gain[row0 + x0]) * wx;
                        float bottom = tone_map.gain[row1 + x0] + (tone_map.gain[row1 + x1] - tone_map.gain[row1 + x0]) * wx;
                        gain_row[x] = top + (bottom - top) * wy;
                    }
                }
                for(int x=0;x<width;x++) {
                    // reflect at the left/right edges (reflecting by one keeps the Bayer colour of neighbours consistent)
                    int xm = x > 0 ? x - 1 : 1;
                    int xp = x < width - 1 ? x + 1 : width - 2;
                    int pos = row_pos + (x & 1);
                    int pos_h = row_pos + ((x + 1) & 1); // horizontal neighbours' position
                    int pos_v = row_pos_n + (x & 1); // vertical neighbours' position
                    int pos_d = row_pos_n + ((x + 1) & 1); // diagonal neighbours' position
                    float [] l = lut_by_pos[pos];
                    float [] lh = lut_by_pos[pos_h];
                    float [] lv = lut_by_pos[pos_v];
                    int c = row_c[x] & 0xFFFF;
                    int hl = row_c[xm] & 0xFFFF;
                    int hr = row_c[xp] & 0xFFFF;
                    int vu = row_m[x] & 0xFFFF;
                    int vd = row_p[x] & 0xFFFF;
                    float centre = l[c > lut_max ? lut_max : c];
                    float horiz = 0.5f * (lh[hl > lut_max ? lut_max : hl] + lh[hr > lut_max ? lut_max : hr]);
                    float vert = 0.5f * (lv[vu > lut_max ? lut_max : vu] + lv[vd > lut_max ? lut_max : vd]);
                    float rr, gg, bb;
                    switch( kind[pos] ) {
                        case 0: // green, red horizontally and blue vertically
                            gg = centre;
                            rr = horiz;
                            bb = vert;
                            break;
                        case 1: // green, blue horizontally and red vertically
                            gg = centre;
                            bb = horiz;
                            rr = vert;
                            break;
                        default: {
                            float [] ld = lut_by_pos[pos_d];
                            int d0 = row_m[xm] & 0xFFFF, d1 = row_m[xp] & 0xFFFF, d2 = row_p[xm] & 0xFFFF, d3 = row_p[xp] & 0xFFFF;
                            float diag = 0.25f * (ld[d0 > lut_max ? lut_max : d0] + ld[d1 > lut_max ? lut_max : d1]
                                    + ld[d2 > lut_max ? lut_max : d2] + ld[d3 > lut_max ? lut_max : d3]);
                            {
                                // edge directed: favour the direction with the smaller gradient (reduces zipper artefacts)
                                float h1 = lh[hl > lut_max ? lut_max : hl], h2 = lh[hr > lut_max ? lut_max : hr];
                                float v1 = lv[vu > lut_max ? lut_max : vu], v2 = lv[vd > lut_max ? lut_max : vd];
                                float eps = 0.004f + 0.05f * (horiz + vert);
                                float wh = 1.0f / (eps + Math.abs(h1 - h2));
                                float wv = 1.0f / (eps + Math.abs(v1 - v2));
                                gg = (horiz * wh + vert * wv) / (wh + wv);
                            }
                            if( kind[pos] == 2 ) {
                                rr = centre;
                                bb = diag;
                            }
                            else {
                                bb = centre;
                                rr = diag;
                            }
                            break;
                        }
                    }
                    float lr = m0 * rr + m1 * gg + m2 * bb;
                    float lg = m3 * rr + m4 * gg + m5 * bb;
                    float lb = m6 * rr + m7 * gg + m8 * bb;
                    if( tone_map != null ) {
                        float gain = gain_row[x];
                        lr = MaxResTone.shoulder(lr * gain);
                        lg = MaxResTone.shoulder(lg * gain);
                        lb = MaxResTone.shoulder(lb * gain);
                    }
                    int ir = (int)(lr * tone_scale + 0.5f);
                    int ig = (int)(lg * tone_scale + 0.5f);
                    int ib = (int)(lb * tone_scale + 0.5f);
                    ir = ir < 0 ? 0 : (ir > tone_size ? tone_size : ir);
                    ig = ig < 0 ? 0 : (ig > tone_size ? tone_size : ig);
                    ib = ib < 0 ? 0 : (ib > tone_size ? tone_size : ib);
                    out[out_base + x] = 0xFF000000 | ((tone[ir] & 0xFF) << 16) | ((tone[ig] & 0xFF) << 8) | (tone[ib] & 0xFF);
                }
                // rotate the rows
                short [] tmp = row_m;
                row_m = row_c;
                row_c = row_p;
                row_p = tmp;
            }
            if( resampled != null ) {
                for(int r=0;r<rows;r++) {
                    int in_base = r * width;
                    int out_base = r * out_width;
                    for(int x=0;x<out_width;x++) {
                        int p0 = out[in_base + resample_left[x]];
                        int p1 = out[in_base + resample_left[x] + 1];
                        int w1 = resample_weight[x];
                        int w0 = 256 - w1;
                        int rr = (((p0 >> 16) & 255) * w0 + ((p1 >> 16) & 255) * w1 + 128) >> 8;
                        int gg = (((p0 >> 8) & 255) * w0 + ((p1 >> 8) & 255) * w1 + 128) >> 8;
                        int bb = ((p0 & 255) * w0 + (p1 & 255) * w1 + 128) >> 8;
                        resampled[out_base + x] = 0xFF000000 | (rr << 16) | (gg << 8) | bb;
                    }
                }
                synchronized( bitmap ) {
                    bitmap.setPixels(resampled, 0, out_width, 0, by, out_width, rows);
                }
            }
            else {
                synchronized( bitmap ) {
                    bitmap.setPixels(out, 0, width, 0, by, width, rows);
                }
            }
        }
    }

    /** Inserts a complete APP1 (EXIF) segment straight after the JPEG's SOI marker.
     */
    static byte [] insertSegment(byte [] jpeg, byte [] segment) {
        if( jpeg.length < 2 || (jpeg[0] & 0xFF) != 0xFF || (jpeg[1] & 0xFF) != 0xD8 )
            return jpeg;
        byte [] result = new byte[jpeg.length + segment.length];
        result[0] = jpeg[0];
        result[1] = jpeg[1];
        System.arraycopy(segment, 0, result, 2, segment.length);
        System.arraycopy(jpeg, 2, result, 2 + segment.length, jpeg.length - 2);
        return result;
    }

    /** Inserts an EXIF APP1 segment containing only the orientation tag, straight after the JPEG's SOI marker.
     *  (The app's JPEG saving code reads and updates the EXIF data of the JPEG it receives, like for JPEGs from the camera.)
     */
    static byte [] insertExifOrientation(byte [] jpeg, int orientation) {
        if( jpeg.length < 2 || (jpeg[0] & 0xFF) != 0xFF || (jpeg[1] & 0xFF) != 0xD8 )
            return jpeg;
        ByteBuffer seg = ByteBuffer.allocate(2 + 2 + 6 + 8 + 2 + 12 + 4).order(ByteOrder.BIG_ENDIAN);
        seg.put((byte)0xFF).put((byte)0xE1); // APP1
        seg.putShort((short)(2 + 6 + 8 + 2 + 12 + 4)); // segment length, including these two bytes
        seg.put(new byte[]{'E', 'x', 'i', 'f', 0, 0});
        // TIFF header, big endian
        seg.put(new byte[]{'M', 'M', 0, 42});
        seg.putInt(8); // offset of first IFD
        seg.putShort((short)1); // 1 entry
        seg.putShort((short)0x0112); // orientation
        seg.putShort((short)3); // SHORT
        seg.putInt(1); // count
        seg.putShort((short)orientation);
        seg.putShort((short)0);
        seg.putInt(0); // no next IFD
        byte [] result = new byte[jpeg.length + seg.capacity()];
        result[0] = jpeg[0];
        result[1] = jpeg[1];
        System.arraycopy(seg.array(), 0, result, 2, seg.capacity());
        System.arraycopy(jpeg, 2, result, 2 + seg.capacity(), jpeg.length - 2);
        return result;
    }
}

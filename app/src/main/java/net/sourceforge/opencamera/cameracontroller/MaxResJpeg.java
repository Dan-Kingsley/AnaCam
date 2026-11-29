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

    /** Parameters for developing an image.
     */
    public static class Params {
        public int cfa; // SENSOR_INFO_COLOR_FILTER_ARRANGEMENT
        public float [] black_level = new float[]{0, 0, 0, 0}; // in 2x2 raster order (row 0 col 0, row 0 col 1, row 1 col 0, row 1 col 1)
        public float white_level = 1023.0f;
        public float [] wb_gains = new float[]{1, 1, 1, 1}; // R, G_even, G_odd, B (COLOR_CORRECTION_GAINS)
        public float [] ccm = new float[]{1, 0, 0, 0, 1, 0, 0, 0, 1}; // row-major sensor (after white balance) to linear sRGB
        public int jpeg_quality = 90;
        public int exif_orientation = 1; // ExifInterface.ORIENTATION_*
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
        final float [][] lut = new float[4][65536];
        for(int pos=0;pos<4;pos++) {
            float black = params.black_level[pos];
            float range = Math.max(1.0f, params.white_level - black);
            int colour = pattern[pos];
            float gain;
            if( colour == COLOUR_R )
                gain = params.wb_gains[0];
            else if( colour == COLOUR_B )
                gain = params.wb_gains[3];
            else // the two green gains are normally equal
                gain = 0.5f * (params.wb_gains[1] + params.wb_gains[2]);
            for(int v=0;v<65536;v++) {
                float f = (v - black) / range * gain;
                lut[pos][v] = f < 0.0f ? 0.0f : f;
            }
        }
        // output tone curve: linear [0,1] -> 8 bit sRGB
        final int tone_size = 4096;
        final byte [] tone = new byte[tone_size + 1];
        for(int i=0;i<=tone_size;i++) {
            double l = i / (double)tone_size;
            double s = l <= 0.0031308 ? 12.92 * l : 1.055 * Math.pow(l, 1.0 / 2.4) - 0.055;
            tone[i] = (byte)Math.round(Math.min(1.0, Math.max(0.0, s)) * 255.0);
        }

        final Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        final ShortBuffer src_base = pixels.duplicate().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
        final float [] ccm = params.ccm;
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
                        developRows(src_base.duplicate(), width, height, pattern, lut, tone, tone_size, ccm, bitmap, y_start, y_end);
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

        ByteArrayOutputStream stream = new ByteArrayOutputStream(width * height / 2);
        boolean ok = bitmap.compress(Bitmap.CompressFormat.JPEG, params.jpeg_quality, stream);
        bitmap.recycle();
        if( !ok )
            throw new IllegalStateException("failed to compress JPEG");
        byte [] jpeg = stream.toByteArray();
        jpeg = insertExifOrientation(jpeg, params.exif_orientation);
        if( MyDebug.LOG )
            Log.d(TAG, "total time to develop: " + (System.currentTimeMillis() - start_time) + " size: " + jpeg.length);
        return jpeg;
    }

    private static int reflect(int i, int n) {
        // reflecting by one pixel (rather than clamping) keeps the Bayer colour of neighbours consistent
        if( i < 0 )
            return -i;
        if( i >= n )
            return 2 * (n - 1) - i;
        return i;
    }

    private static void developRows(ShortBuffer src, int width, int height, int [] pattern, float [][] lut, byte [] tone, int tone_size, float [] ccm, Bitmap bitmap, int y_start, int y_end) {
        final int band_rows = 16;
        int [] out = new int[band_rows * width];
        final float m0 = ccm[0], m1 = ccm[1], m2 = ccm[2], m3 = ccm[3], m4 = ccm[4], m5 = ccm[5], m6 = ccm[6], m7 = ccm[7], m8 = ccm[8];
        final float tone_scale = tone_size;
        for(int by=y_start;by<y_end;by+=band_rows) {
            int rows = Math.min(band_rows, y_end - by);
            for(int r=0;r<rows;r++) {
                int y = by + r;
                int ym = reflect(y - 1, height) * width;
                int yp = reflect(y + 1, height) * width;
                int y0 = y * width;
                int row_pos = (y & 1) * 2;
                int row_pos_n = ((y + 1) & 1) * 2; // position row of the vertical neighbours
                for(int x=0;x<width;x++) {
                    int xm = reflect(x - 1, width);
                    int xp = reflect(x + 1, width);
                    int pos = row_pos + (x & 1);
                    int pos_h = row_pos + ((x + 1) & 1); // horizontal neighbours' position
                    int pos_v = row_pos_n + (x & 1); // vertical neighbours' position
                    int pos_d = row_pos_n + ((x + 1) & 1); // diagonal neighbours' position
                    float centre = lut[pos][src.get(y0 + x) & 0xFFFF];
                    float horiz = 0.5f * (lut[pos_h][src.get(y0 + xm) & 0xFFFF] + lut[pos_h][src.get(y0 + xp) & 0xFFFF]);
                    float vert = 0.5f * (lut[pos_v][src.get(ym + x) & 0xFFFF] + lut[pos_v][src.get(yp + x) & 0xFFFF]);
                    float rr, gg, bb;
                    int colour = pattern[pos];
                    if( colour == COLOUR_G ) {
                        gg = centre;
                        if( pattern[pos_h] == COLOUR_R ) {
                            rr = horiz;
                            bb = vert;
                        }
                        else {
                            bb = horiz;
                            rr = vert;
                        }
                    }
                    else {
                        float diag = 0.25f * (lut[pos_d][src.get(ym + xm) & 0xFFFF] + lut[pos_d][src.get(ym + xp) & 0xFFFF]
                                + lut[pos_d][src.get(yp + xm) & 0xFFFF] + lut[pos_d][src.get(yp + xp) & 0xFFFF]);
                        gg = 0.5f * (horiz + vert);
                        if( colour == COLOUR_R ) {
                            rr = centre;
                            bb = diag;
                        }
                        else {
                            bb = centre;
                            rr = diag;
                        }
                    }
                    float lr = m0 * rr + m1 * gg + m2 * bb;
                    float lg = m3 * rr + m4 * gg + m5 * bb;
                    float lb = m6 * rr + m7 * gg + m8 * bb;
                    int ir = (int)(Math.min(1.0f, Math.max(0.0f, lr)) * tone_scale + 0.5f);
                    int ig = (int)(Math.min(1.0f, Math.max(0.0f, lg)) * tone_scale + 0.5f);
                    int ib = (int)(Math.min(1.0f, Math.max(0.0f, lb)) * tone_scale + 0.5f);
                    out[r * width + x] = 0xFF000000 | ((tone[ir] & 0xFF) << 16) | ((tone[ig] & 0xFF) << 8) | (tone[ib] & 0xFF);
                }
            }
            synchronized( bitmap ) {
                bitmap.setPixels(out, 0, width, 0, by, width, rows);
            }
        }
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

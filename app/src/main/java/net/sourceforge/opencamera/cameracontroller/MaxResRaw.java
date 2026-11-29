package net.sourceforge.opencamera.cameracontroller;

import android.graphics.ImageFormat;
import android.media.Image;
import android.util.Log;

import net.sourceforge.opencamera.MyDebug;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Helpers for "maximum resolution" RAW capture (e.g., the full 50MP mode of the Pixel 9 Pro main camera).
 *  <p>
 *  At maximum resolution, such sensors output a quad-Bayer mosaic (each colour of the 2x2 Bayer
 *  pattern is repeated as a 2x2 block), and Camera2 may only offer RAW10 (MIPI packed) rather than
 *  RAW_SENSOR. DngCreator only accepts tightly packed 16-bit data and writes a plain 2x2 CFA tag,
 *  so we unpack RAW10 to 16-bit ourselves and (optionally) rearrange the quad-Bayer mosaic into a
 *  standard Bayer mosaic.
 */
public class MaxResRaw {
    private static final String TAG = "MaxResRaw";

    /** Remosaic only if the data looks like quad-Bayer. */
    public static final int REMOSAIC_AUTO = 0;
    /** Always treat the data as quad-Bayer and remosaic. */
    public static final int REMOSAIC_ALWAYS = 1;
    /** Never remosaic. */
    public static final int REMOSAIC_NEVER = 2;

    private static final int COLOUR_R = 0;
    private static final int COLOUR_G = 1;
    private static final int COLOUR_B = 2;

    /** Returns the colours of a 2x2 Bayer cell (row-major) for a SENSOR_INFO_COLOR_FILTER_ARRANGEMENT value
     *  (RGGB, GRBG, GBRG, BGGR); null for unsupported values (e.g., RGB / MONO / NIR).
     */
    private static int[] bayerPattern(int cfa) {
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

    /** Builds the lookup table for rearranging a 4x4 quad-Bayer tile into a 4x4 Bayer tile.
     *  The returned table has 16 entries; entry [p] is the index (row*4+col) of the input pixel
     *  that should be placed at output index p. Each input pixel is used exactly once, and each
     *  output position receives a pixel of the colour that a standard Bayer sensor would have
     *  there, picking the nearest available pixel of that colour.
     */
    static int [] buildRemosaicTable(int cfa) {
        int [] pattern = bayerPattern(cfa);
        if( pattern == null )
            return null;
        final int n = 16;
        int [] in_colour = new int[n];
        int [] out_colour = new int[n];
        for(int r=0;r<4;r++) {
            for(int c=0;c<4;c++) {
                in_colour[r*4+c] = pattern[(r/2)*2 + (c/2)]; // quad: each colour is a 2x2 block
                out_colour[r*4+c] = pattern[(r%2)*2 + (c%2)]; // bayer: each colour alternates
            }
        }
        // all candidate (out, in) pairs of the same colour, nearest first
        class Pair {
            final int out;
            final int in;
            final int dist;
            Pair(int out, int in) {
                this.out = out;
                this.in = in;
                int dr = out/4 - in/4;
                int dc = out%4 - in%4;
                this.dist = dr*dr + dc*dc;
            }
        }
        List<Pair> pairs = new ArrayList<>();
        for(int o=0;o<n;o++) {
            for(int i=0;i<n;i++) {
                if( out_colour[o] == in_colour[i] ) {
                    pairs.add(new Pair(o, i));
                }
            }
        }
        // stable sort, so the result is deterministic
        Collections.sort(pairs, (a, b) -> Integer.compare(a.dist, b.dist));
        int [] table = new int[n];
        for(int p=0;p<n;p++)
            table[p] = -1;
        boolean [] in_used = new boolean[n];
        for(Pair pair : pairs) {
            if( table[pair.out] == -1 && !in_used[pair.in] ) {
                table[pair.out] = pair.in;
                in_used[pair.in] = true;
            }
        }
        for(int p=0;p<n;p++) {
            if( table[p] == -1 ) {
                // shouldn't happen (each colour has the same count in both arrangements), but be safe
                Log.e(TAG, "incomplete remosaic table");
                return null;
            }
        }
        return table;
    }

    /** Reads one raw sample from a row of RAW10 (MIPI packed: 4 pixels in 5 bytes).
     */
    private static int rawSample10(ByteBuffer buf, int row_offset, int x) {
        int base = row_offset + (x >> 2) * 5;
        int high = buf.get(base + (x & 3)) & 0xFF;
        int low = ((buf.get(base + 4) & 0xFF) >> ((x & 3) * 2)) & 3;
        return (high << 2) | low;
    }

    /** Reads one raw sample from a row of 16 bit data (RAW_SENSOR).
     */
    private static int rawSample16(ByteBuffer buf, int row_offset, int x) {
        return buf.getShort(row_offset + x * 2) & 0xFFFF;
    }

    private static int rawSample(boolean is_raw10, ByteBuffer buf, int row_offset, int x) {
        return is_raw10 ? rawSample10(buf, row_offset, x) : rawSample16(buf, row_offset, x);
    }

    /** Heuristic: returns true if the data looks like quad-Bayer rather than standard Bayer.
     *  <p>
     *  Raw sensor data always has a strong imbalance between the colour channels (before white balance, green is much
     *  brighter than red, which is brighter than blue). In a standard Bayer mosaic, that imbalance shows up between the
     *  pixel positions in each 2x2 cell, so the average value at the 4 positions of a 2x2 cell differ. In a quad-Bayer
     *  mosaic, each colour is a 2x2 block, so the 4 positions of a 2x2 cell average out to the same, but the averages
     *  over the 4 blocks of a 4x4 tile differ instead. This doesn't depend on the scene having detail or colour.
     */
    static boolean looksLikeQuadBayer(ByteBuffer buf, boolean is_raw10, int width, int height, int row_stride) {
        final int sample_rows = 256;
        final int sample_cols = Math.min(width - 8, 2048) & ~3;
        if( sample_cols < 16 || height < sample_rows + 8 )
            return false;
        int y0 = ((height - sample_rows) / 2) & ~3;
        int x0 = ((width - sample_cols) / 2) & ~3;
        long [] sums = new long[16]; // by (y%4)*4 + (x%4)
        long [] counts = new long[16];
        for(int y=y0;y<y0+sample_rows;y++) {
            int row_offset = y * row_stride;
            int row_index = (y & 3) * 4;
            for(int x=x0;x<x0+sample_cols;x++) {
                int index = row_index + (x & 3);
                sums[index] += rawSample(is_raw10, buf, row_offset, x);
                counts[index]++;
            }
        }
        double [] means = new double[16];
        for(int i=0;i<16;i++)
            means[i] = counts[i] > 0 ? sums[i] / (double)counts[i] : 0.0;
        // spread of the means of the 4 positions of a 2x2 cell (Bayer), and of the 4 2x2 blocks of a 4x4 tile (quad)
        double [] bayer = new double[4];
        double [] quad = new double[4];
        for(int y=0;y<4;y++) {
            for(int x=0;x<4;x++) {
                bayer[(y & 1) * 2 + (x & 1)] += means[y * 4 + x] / 4.0;
                quad[(y >> 1) * 2 + (x >> 1)] += means[y * 4 + x] / 4.0;
            }
        }
        double bayer_spread = spread(bayer);
        double quad_spread = spread(quad);
        if( MyDebug.LOG )
            Log.d(TAG, "quad bayer test: bayer_spread=" + bayer_spread + " quad_spread=" + quad_spread + " means=" + java.util.Arrays.toString(means));
        // require a clear difference, and some actual imbalance between the channels
        return quad_spread > 3.0 * bayer_spread && quad_spread > 1.0;
    }

    private static double spread(double [] values) {
        double mean = 0.0;
        for(double v : values)
            mean += v / values.length;
        double sum = 0.0;
        for(double v : values)
            sum += (v - mean) * (v - mean);
        return sum / values.length;
    }

    /** Converts a maximum resolution RAW10 or RAW_SENSOR image into a tightly packed, little
     *  endian, 16-bit buffer, suitable for DngCreator.writeByteBuffer(). If the image is quad-Bayer
     *  (or if remosaic_mode is REMOSAIC_ALWAYS) the pixels are also rearranged into a standard
     *  Bayer mosaic.
     *
     *  @param image         The RAW image.
     *  @param cfa           The value of SENSOR_INFO_COLOR_FILTER_ARRANGEMENT.
     *  @param remosaic_mode One of REMOSAIC_*.
     *  @throws IllegalArgumentException for unsupported image formats.
     *  @throws OutOfMemoryError if the output buffer can't be allocated.
     */
    public static ByteBuffer convert(Image image, int cfa, int remosaic_mode) {
        Image.Plane plane = image.getPlanes()[0];
        return convert(plane.getBuffer(), image.getFormat(), image.getWidth(), image.getHeight(), plane.getRowStride(), cfa, remosaic_mode);
    }

    /** Converts maximum resolution RAW10 or RAW_SENSOR data (e.g., read back from a file) into a tightly packed, little endian,
     *  16-bit buffer, suitable for MaxResDng. See convert(Image, int, int).
     * @param src        The RAW data.
     * @param format     ImageFormat.RAW10 or ImageFormat.RAW_SENSOR.
     * @param row_stride The number of bytes from the start of one row to the start of the next.
     */
    public static ByteBuffer convert(ByteBuffer src_buffer, int format, final int width, final int height, final int row_stride, int cfa, int remosaic_mode) {
        return convert(src_buffer, format, width, height, row_stride, cfa, remosaic_mode, null);
    }

    /** As convert(), but writes into the supplied buffer if it's not null (it must be a direct buffer of width*height*2 bytes), to avoid
     *  allocating a new one - useful when converting several images.
     */
    public static ByteBuffer convert(ByteBuffer src_buffer, int format, final int width, final int height, final int row_stride, int cfa, int remosaic_mode, ByteBuffer dst_buffer) {
        final boolean is_raw10;
        if( format == ImageFormat.RAW10 )
            is_raw10 = true;
        else if( format == ImageFormat.RAW_SENSOR )
            is_raw10 = false;
        else
            throw new IllegalArgumentException("unsupported image format: " + format);
        final ByteBuffer src = src_buffer;

        int [] table = null;
        if( remosaic_mode != REMOSAIC_NEVER && (width & 3) == 0 && (height & 3) == 0 ) {
            boolean quad = remosaic_mode == REMOSAIC_ALWAYS || looksLikeQuadBayer(src, is_raw10, width, height, row_stride);
            if( quad ) {
                table = buildRemosaicTable(cfa);
                if( table == null ) {
                    Log.e(TAG, "can't remosaic for CFA " + cfa);
                }
            }
        }
        if( MyDebug.LOG )
            Log.d(TAG, "convert " + width + "x" + height + " format " + format + " remosaic: " + (table != null));

        final ByteBuffer dst = dst_buffer != null ? dst_buffer : ByteBuffer.allocateDirect(width * height * 2).order(ByteOrder.LITTLE_ENDIAN);
        dst.clear();
        dst.order(ByteOrder.LITTLE_ENDIAN);
        final int [] final_table = table;

        // process in bands of 4 rows, so that remosaicing never needs to cross a band; spread over threads
        final int n_bands = height / 4;
        int n_threads = Math.max(1, Math.min(Runtime.getRuntime().availableProcessors(), 8));
        Thread [] threads = new Thread[n_threads];
        final Throwable [] error = new Throwable[1];
        for(int t=0;t<n_threads;t++) {
            final int band_start = (int)((long)n_bands * t / n_threads);
            final int band_end = (int)((long)n_bands * (t+1) / n_threads);
            threads[t] = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        convertBands(src.duplicate(), is_raw10, width, row_stride, dst.duplicate().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer(), final_table, band_start, band_end);
                    }
                    catch(Throwable e) {
                        synchronized( error ) {
                            error[0] = e;
                        }
                    }
                }
            }, "MaxResRaw-" + t);
            threads[t].start();
        }
        for(Thread thread : threads) {
            try {
                thread.join();
            }
            catch(InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while converting RAW", e);
            }
        }
        synchronized( error ) {
            if( error[0] instanceof OutOfMemoryError )
                throw (OutOfMemoryError)error[0];
            else if( error[0] != null )
                throw new IllegalStateException("failed to convert RAW", error[0]);
        }
        dst.rewind();
        return dst;
    }

    private static void convertBands(ByteBuffer src, boolean is_raw10, int width, int row_stride, ShortBuffer dst, int [] table, int band_start, int band_end) {
        short [] band_in = new short[4 * width];
        short [] band_out = table != null ? new short[4 * width] : band_in;
        for(int band=band_start;band<band_end;band++) {
            for(int r=0;r<4;r++) {
                int row_offset = (band * 4 + r) * row_stride;
                int out = r * width;
                if( is_raw10 ) {
                    // 4 pixels in 5 bytes: 4 bytes of high 8 bits, then a byte holding the 4 pairs of low 2 bits
                    for(int x=0;x<width;x+=4) {
                        int base = row_offset + (x >> 2) * 5;
                        int low = src.get(base + 4) & 0xFF;
                        band_in[out + x] = (short)(((src.get(base) & 0xFF) << 2) | (low & 3));
                        band_in[out + x + 1] = (short)(((src.get(base + 1) & 0xFF) << 2) | ((low >> 2) & 3));
                        band_in[out + x + 2] = (short)(((src.get(base + 2) & 0xFF) << 2) | ((low >> 4) & 3));
                        band_in[out + x + 3] = (short)(((src.get(base + 3) & 0xFF) << 2) | ((low >> 6) & 3));
                    }
                }
                else {
                    for(int x=0;x<width;x++) {
                        band_in[out + x] = src.getShort(row_offset + x * 2);
                    }
                }
            }
            if( table != null ) {
                for(int x=0;x<width;x+=4) {
                    for(int p=0;p<16;p++) {
                        int s = table[p];
                        band_out[(p >> 2) * width + x + (p & 3)] = band_in[(s >> 2) * width + x + (s & 3)];
                    }
                }
            }
            dst.position(band * 4 * width);
            dst.put(band_out, 0, 4 * width);
        }
    }
}

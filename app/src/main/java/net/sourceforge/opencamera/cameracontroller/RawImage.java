package net.sourceforge.opencamera.cameracontroller;

import android.hardware.camera2.DngCreator;
import android.media.Image;
import android.util.Log;
import android.util.Size;

import net.sourceforge.opencamera.MyDebug;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;

/** Wrapper class to store DngCreator and Image.
 */
public class RawImage {
    private static final String TAG = "RawImage";

    private final DngCreator dngCreator;
    private final Image image;
    private final boolean max_res; // whether this is a maximum resolution image that needs converting (see MaxResRaw)
    private final int cfa;
    private final int remosaic_mode;
    private MaxResDng.Metadata dng_metadata; // for maximum resolution images, which we write ourselves (DngCreator can't)
    private ByteBuffer converted_pixels; // cached result of MaxResRaw.convert(), so we only do it once if used for both JPEG and DNG

    public RawImage(DngCreator dngCreator, Image image) {
        this(dngCreator, image, false, 0, MaxResRaw.REMOSAIC_NEVER);
    }

    /** Constructor for maximum resolution images (typically RAW10 and quad-Bayer), which are
     *  converted to tightly packed 16-bit Bayer data when written.
     * @param cfa           The value of SENSOR_INFO_COLOR_FILTER_ARRANGEMENT.
     * @param remosaic_mode One of MaxResRaw.REMOSAIC_*.
     */
    public RawImage(DngCreator dngCreator, Image image, boolean max_res, int cfa, int remosaic_mode) {
        this.dngCreator = dngCreator;
        this.image = image;
        this.max_res = max_res;
        this.cfa = cfa;
        this.remosaic_mode = remosaic_mode;
    }

    /** Constructor for maximum resolution images. DngCreator can't write images of this size (it only accepts the dimensions of
     *  the camera's normal pixel array), so the DNG is written by MaxResDng, using the supplied metadata.
     */
    public RawImage(Image image, int cfa, int remosaic_mode, MaxResDng.Metadata dng_metadata) {
        this(null, image, true, cfa, remosaic_mode);
        this.dng_metadata = dng_metadata;
    }

    /** For maximum resolution images only: returns the tightly packed 16-bit Bayer pixel data (remosaiced if
     *  appropriate). The result is cached, and shouldn't be modified (use duplicate() if changing position).
     *  May be slow, and uses lots of memory.
     * @throws IllegalStateException if this isn't a maximum resolution image, or conversion fails.
     * @throws OutOfMemoryError if there isn't enough memory.
     */
    public synchronized ByteBuffer getConvertedPixels() {
        if( !max_res )
            throw new IllegalStateException("not a max res image");
        if( converted_pixels == null ) {
            converted_pixels = MaxResRaw.convert(image, cfa, remosaic_mode);
        }
        return converted_pixels;
    }

    /** Writes the dng file to the supplied output.
     */
    public void writeImage(OutputStream dngOutput) throws IOException {
        if( MyDebug.LOG )
            Log.d(TAG, "writeImage");
        try {
            if( max_res ) {
                ByteBuffer pixels;
                try {
                    pixels = getConvertedPixels();
                }
                catch(OutOfMemoryError e) {
                    MyDebug.logStackTrace(TAG, "out of memory converting max res RAW image", e);
                    throw new IOException();
                }
                catch(IllegalArgumentException | IllegalStateException e) {
                    MyDebug.logStackTrace(TAG, "failed to convert max res RAW image", e);
                    throw new IOException();
                }
                if( dng_metadata != null ) {
                    MaxResDng.write(dngOutput, pixels, image.getWidth(), image.getHeight(), dng_metadata);
                }
                else {
                    dngCreator.writeByteBuffer(dngOutput, new Size(image.getWidth(), image.getHeight()), pixels.duplicate(), 0);
                }
            }
            else {
                dngCreator.writeImage(dngOutput, image);
            }
        }
        catch(AssertionError e) {
            // have had AssertionError from OnePlus 5 on Google Play; rethrow as an IOException so it's handled
            // in the same way
            MyDebug.logStackTrace(TAG, "failed to write SNG image", e);
            throw new IOException();
        }
        catch(IllegalStateException e) {
            // have had IllegalStateException from Galaxy Note 8 on Google Play; rethrow as an IOException so it's handled
            // in the same way
            MyDebug.logStackTrace(TAG, "failed to write SNG image", e);
            throw new IOException();
        }
    }

    /** Closes the image. Must be called to free up resources when no longer needed. After calling
     *  this method, this object should not be used.
     */
    public void close() {
        if( MyDebug.LOG )
            Log.d(TAG, "close");
        converted_pixels = null;
        image.close();
        if( dngCreator != null )
            dngCreator.close();
    }
}

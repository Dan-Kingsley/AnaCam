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

    /** Writes the dng file to the supplied output.
     */
    public void writeImage(OutputStream dngOutput) throws IOException {
        if( MyDebug.LOG )
            Log.d(TAG, "writeImage");
        try {
            if( max_res ) {
                ByteBuffer pixels;
                try {
                    pixels = MaxResRaw.convert(image, cfa, remosaic_mode);
                }
                catch(OutOfMemoryError e) {
                    MyDebug.logStackTrace(TAG, "out of memory converting max res RAW image", e);
                    throw new IOException();
                }
                catch(IllegalArgumentException | IllegalStateException e) {
                    MyDebug.logStackTrace(TAG, "failed to convert max res RAW image", e);
                    throw new IOException();
                }
                dngCreator.writeByteBuffer(dngOutput, new Size(image.getWidth(), image.getHeight()), pixels, 0);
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
        image.close();
        dngCreator.close();
    }
}

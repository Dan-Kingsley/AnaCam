package net.sourceforge.opencamera;

import android.content.ContentValues;
import android.content.Context;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Date;

/** Saves the files for maximum resolution photos that are processed in the background (see MaxResService).
 *  <p>
 *  Like the rest of the app, it saves to the user's chosen location, and handles all three ways of doing so (Storage Access
 *  Framework, MediaStore with scoped storage, and plain files). Unlike ImageSaver, it doesn't need an activity - so it keeps
 *  working after the app has been closed.
 */
class MaxResSaver {
    private static final String TAG = "MaxResSaver";

    /** Writes the contents of a file.
     */
    interface Writer {
        void write(OutputStream output) throws IOException;
    }

    /** Where a file was saved.
     */
    static class Saved {
        Uri uri; // may be null (if saved as a plain file)
        File file; // may be null (if using SAF and there's no real file)
    }

    private final Context context;
    private final StorageUtils storageUtils;

    MaxResSaver(Context context) {
        this.context = context.getApplicationContext();
        // no application interface: it's only used for callbacks that we don't use (we do our own media scanning)
        this.storageUtils = new StorageUtils(this.context, null);
    }

    Saved save(String extension, String mime_type, Date date, String suffix, Writer writer) throws IOException {
        Saved saved = new Saved();
        OutputStream output = null;
        try {
            if( storageUtils.isUsingSAF() ) {
                Uri uri = storageUtils.createOutputMediaFileSAF(StorageUtils.MEDIA_TYPE_IMAGE, suffix, extension, date);
                saved.uri = uri;
                output = context.getContentResolver().openOutputStream(uri);
                if( output == null )
                    throw new IOException("can't open " + uri);
                writer.write(output);
                output.close();
                output = null;
                File real_file = storageUtils.getFileFromDocumentUriSAF(uri, false);
                if( real_file != null ) {
                    saved.file = real_file;
                    scanFile(real_file);
                }
            }
            else if( MainActivity.useScopedStorage() ) {
                Uri folder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ?
                        MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) :
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
                ContentValues values = new ContentValues();
                String name = storageUtils.createMediaFilename(StorageUtils.MEDIA_TYPE_IMAGE, suffix, 0, "." + extension, date);
                values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
                values.put(MediaStore.Images.Media.MIME_TYPE, mime_type);
                values.put(MediaStore.Images.Media.DATE_TAKEN, date.getTime());
                if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ) {
                    values.put(MediaStore.Images.Media.RELATIVE_PATH, storageUtils.getSaveRelativeFolder());
                    values.put(MediaStore.Images.Media.IS_PENDING, 1);
                }
                Uri uri;
                try {
                    uri = context.getContentResolver().insert(folder, values);
                }
                catch(IllegalArgumentException | IllegalStateException e) {
                    throw new IOException("failed to insert into MediaStore: " + e);
                }
                if( uri == null )
                    throw new IOException("failed to insert into MediaStore");
                saved.uri = uri;
                try {
                    output = context.getContentResolver().openOutputStream(uri);
                    if( output == null )
                        throw new IOException("can't open " + uri);
                    writer.write(output);
                    output.close();
                    output = null;
                }
                catch(IOException e) {
                    // don't leave a pending entry behind
                    try {
                        context.getContentResolver().delete(uri, null, null);
                    }
                    catch(Exception e2) {
                        Log.e(TAG, "failed to delete pending entry: " + e2);
                    }
                    throw e;
                }
                if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ) {
                    values.clear();
                    values.put(MediaStore.Images.Media.IS_PENDING, 0);
                    context.getContentResolver().update(uri, values, null, null);
                }
            }
            else {
                File file = storageUtils.createOutputMediaFile(StorageUtils.MEDIA_TYPE_IMAGE, suffix, extension, date);
                saved.file = file;
                output = new FileOutputStream(file);
                writer.write(output);
                output.close();
                output = null;
                scanFile(file);
            }
        }
        finally {
            if( output != null ) {
                try {
                    output.close();
                }
                catch(IOException e) {
                    Log.e(TAG, "failed to close output: " + e);
                }
            }
        }
        return saved;
    }

    /** So that the file shows up in gallery apps, and on a PC connected via MTP.
     */
    private void scanFile(File file) {
        MediaScannerConnection.scanFile(context, new String[]{ file.getAbsolutePath() }, null, null);
    }
}

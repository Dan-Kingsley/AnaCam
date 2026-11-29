package net.sourceforge.opencamera;

import android.content.Context;
import android.net.Uri;
import android.os.StatFs;
import android.util.Log;

import net.sourceforge.opencamera.cameracontroller.MaxResJob;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/** A persistent queue of maximum resolution photos waiting to be processed.
 *  <p>
 *  Taking a maximum resolution photo only needs the (packed) RAW data to be written to a file - the slow work of turning it
 *  into a JPEG and/or DNG and saving it happens afterwards, in a foreground service (see MaxResService). Each queued photo is a
 *  ".raw" file plus a ".json" file describing it (see MaxResJob); the ".json" file is written last, so a photo is only
 *  in the queue once it's complete. Because the queue is on disk, photos aren't lost if the app is closed or killed - processing
 *  resumes the next time the service runs.
 */
public class MaxResQueue {
    private static final String TAG = "MaxResQueue";

    private static final String QUEUE_FOLDER = "maxres_queue";
    private static final String FAILED_SUFFIX = ".failed";

    /** Free space to leave on the device, over and above the size of the RAW data, when queueing a photo.
     */
    private static final long MIN_FREE_BYTES = 300L * 1024L * 1024L;

    /** Receives progress, for updating the UI. Callbacks can be on any thread.
     */
    public interface Listener {
        /** The number of photos waiting to be processed (including any being processed now) has changed.
         */
        void onQueueChanged(int pending);

        /** A JPEG or DNG has been saved.
         * @param uri  The Uri of the saved file (may be null if only the file is known).
         * @param file The file (may be null if only the Uri is known, e.g., when using SAF).
         */
        void onSaved(Uri uri, File file, boolean is_raw);

        /** A photo couldn't be processed, and has been set aside.
         */
        void onFailed(MaxResJob job);
    }

    private static volatile Listener listener;

    public static void setListener(Listener new_listener) {
        listener = new_listener;
    }

    static Listener getListener() {
        return listener;
    }

    public static File dir(Context context) {
        File dir = new File(context.getFilesDir(), QUEUE_FOLDER);
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        return dir;
    }

    /** Whether there's enough free space to queue a photo of the given size.
     */
    public static boolean hasSpace(Context context, long bytes) {
        try {
            StatFs stat = new StatFs(dir(context).getAbsolutePath());
            return stat.getAvailableBytes() > bytes + MIN_FREE_BYTES;
        }
        catch(Exception e) {
            Log.e(TAG, "failed to check free space: " + e);
            return true; // don't block the photo just because we couldn't check
        }
    }

    /** Adds a photo to the queue: writes the RAW data, then the job record. May be slow (it writes tens of MB), so call from a
     *  background thread.
     * @param raw The RAW data (not modified; position and limit are ignored).
     * @throws IOException If the data couldn't be written (in which case nothing is left in the queue).
     */
    public static void enqueue(Context context, MaxResJob job, ByteBuffer raw) throws IOException {
        File dir = dir(context);
        File raw_file = job.rawFile(dir);
        File json_file = job.jsonFile(dir);
        File json_tmp = new File(dir, job.id + ".json.tmp");
        boolean ok = false;
        try {
            FileOutputStream fos = new FileOutputStream(raw_file);
            try {
                FileChannel channel = fos.getChannel();
                ByteBuffer data = raw.duplicate();
                data.rewind();
                while( data.hasRemaining() ) {
                    channel.write(data);
                }
                channel.force(false);
            }
            finally {
                fos.close();
            }
            byte [] json = job.toJson().toString().getBytes(StandardCharsets.UTF_8);
            FileOutputStream jos = new FileOutputStream(json_tmp);
            try {
                jos.write(json);
                jos.getFD().sync();
            }
            finally {
                jos.close();
            }
            if( !json_tmp.renameTo(json_file) )
                throw new IOException("failed to rename job file");
            ok = true;
        }
        catch(org.json.JSONException e) {
            throw new IOException("failed to write job: " + e);
        }
        finally {
            if( !ok ) {
                //noinspection ResultOfMethodCallIgnored
                raw_file.delete();
                //noinspection ResultOfMethodCallIgnored
                json_tmp.delete();
                //noinspection ResultOfMethodCallIgnored
                json_file.delete();
            }
        }
        notifyQueueChanged(context);
    }

    /** The photos waiting to be processed, oldest first.
     */
    public static List<MaxResJob> list(Context context) {
        File dir = dir(context);
        List<MaxResJob> jobs = new ArrayList<>();
        File [] files = dir.listFiles();
        if( files == null )
            return jobs;
        for(File file : files) {
            String name = file.getName();
            if( !name.endsWith(".json") )
                continue;
            try {
                byte [] data = new byte[(int)file.length()];
                java.io.FileInputStream fis = new java.io.FileInputStream(file);
                try {
                    int n = 0;
                    while( n < data.length ) {
                        int r = fis.read(data, n, data.length - n);
                        if( r < 0 )
                            break;
                        n += r;
                    }
                }
                finally {
                    fis.close();
                }
                MaxResJob job = MaxResJob.fromJson(new JSONObject(new String(data, StandardCharsets.UTF_8)));
                if( job.rawFile(dir).exists() ) {
                    jobs.add(job);
                }
                else {
                    Log.e(TAG, "job without raw data, deleting: " + name);
                    //noinspection ResultOfMethodCallIgnored
                    file.delete();
                }
            }
            catch(Exception e) {
                Log.e(TAG, "failed to read job " + name + ": " + e);
            }
        }
        Collections.sort(jobs, new Comparator<MaxResJob>() {
            @Override
            public int compare(MaxResJob a, MaxResJob b) {
                return Long.compare(a.created_ms, b.created_ms);
            }
        });
        return jobs;
    }

    /** How long to wait for the rest of a group of frames (HDR, noise reduction) before processing what's there. */
    private static final long GROUP_TIMEOUT_MS = 2 * 60 * 1000L;

    /** Chooses the next thing to process: a single photo, or all the frames of a group of frames that are to be merged (once they've
     *  all been queued - frames are queued as they're captured, so the rest may still be on the way).
     * @return The job(s) to process together (one job, or a group sorted by frame index), an empty list if there's nothing to process,
     *         or null if there are only incomplete groups, so we should wait.
     */
    public static List<MaxResJob> nextWork(Context context) {
        List<MaxResJob> jobs = list(context);
        if( jobs.isEmpty() )
            return jobs;
        long now = System.currentTimeMillis();
        for(MaxResJob job : jobs) {
            boolean merged = ( job.merge_mode == MaxResJob.MERGE_HDR || job.merge_mode == MaxResJob.MERGE_NR ) && job.group_size > 1 && !job.group_id.isEmpty();
            if( !merged ) {
                List<MaxResJob> single = new ArrayList<>();
                single.add(job);
                return single;
            }
            List<MaxResJob> group = new ArrayList<>();
            long newest = 0;
            for(MaxResJob other : jobs) {
                if( job.group_id.equals(other.group_id) ) {
                    group.add(other);
                    newest = Math.max(newest, other.created_ms);
                }
            }
            if( group.size() >= job.group_size || now - newest > GROUP_TIMEOUT_MS ) {
                Collections.sort(group, new Comparator<MaxResJob>() {
                    @Override
                    public int compare(MaxResJob a, MaxResJob b) {
                        return Integer.compare(a.group_index, b.group_index);
                    }
                });
                return group;
            }
            // still waiting for more frames of this group - see if there's something else to do
        }
        return null;
    }

    public static int pendingCount(Context context) {
        File [] files = dir(context).listFiles();
        int n = 0;
        if( files != null ) {
            for(File file : files) {
                if( file.getName().endsWith(".json") )
                    n++;
            }
        }
        return n;
    }

    /** Saves the job's progress (which outputs have been saved).
     */
    public static void update(Context context, MaxResJob job) {
        File dir = dir(context);
        File json_tmp = new File(dir, job.id + ".json.tmp");
        try {
            FileOutputStream jos = new FileOutputStream(json_tmp);
            try {
                jos.write(job.toJson().toString().getBytes(StandardCharsets.UTF_8));
                jos.getFD().sync();
            }
            finally {
                jos.close();
            }
            if( !json_tmp.renameTo(job.jsonFile(dir)) )
                Log.e(TAG, "failed to update job file");
        }
        catch(Exception e) {
            Log.e(TAG, "failed to update job: " + e);
        }
    }

    /** Removes a finished job.
     */
    public static void remove(Context context, MaxResJob job) {
        File dir = dir(context);
        //noinspection ResultOfMethodCallIgnored
        job.rawFile(dir).delete();
        //noinspection ResultOfMethodCallIgnored
        job.jsonFile(dir).delete();
        notifyQueueChanged(context);
    }

    /** Sets a job aside after repeated failures: it's no longer retried, but its data is kept.
     */
    public static void setAsideFailed(Context context, MaxResJob job) {
        File dir = dir(context);
        File json = job.jsonFile(dir);
        //noinspection ResultOfMethodCallIgnored
        json.renameTo(new File(dir, job.id + ".json" + FAILED_SUFFIX));
        notifyQueueChanged(context);
    }

    static void notifyQueueChanged(Context context) {
        Listener l = listener;
        if( l != null )
            l.onQueueChanged(pendingCount(context));
    }
}

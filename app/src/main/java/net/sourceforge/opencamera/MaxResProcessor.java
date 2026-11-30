package net.sourceforge.opencamera;

import android.content.Context;
import android.util.Log;

import net.sourceforge.opencamera.cameracontroller.MaxResDng;
import net.sourceforge.opencamera.cameracontroller.MaxResExif;
import net.sourceforge.opencamera.cameracontroller.MaxResJob;
import net.sourceforge.opencamera.cameracontroller.MaxResJpeg;
import net.sourceforge.opencamera.cameracontroller.MaxResMerge;
import net.sourceforge.opencamera.cameracontroller.MaxResRaw;
import net.sourceforge.opencamera.looks.Look;
import net.sourceforge.opencamera.looks.LookManager;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;

/** Turns a queued maximum resolution photo (see MaxResQueue) into a JPEG and/or DNG, and saves them.
 */
class MaxResProcessor {
    private static final String TAG = "MaxResProcessor";

    /** Merges the frames of a group (HDR or noise reduction) into one photo, saving the outputs that are wanted and haven't already been
     *  saved. Removes the jobs from the queue when done. See process().
     */
    static void processGroup(final Context context, MaxResSaver saver, List<MaxResJob> group) throws IOException {
        if( group.size() == 1 ) {
            process(context, saver, group.get(0));
            return;
        }
        final File dir = MaxResQueue.dir(context);
        final boolean hdr = group.get(0).merge_mode == MaxResJob.MERGE_HDR;
        final List<MaxResMerge.Frame> frames = new ArrayList<>();
        for(MaxResJob job : group)
            frames.add(new MaxResMerge.Frame(job));
        // for HDR, the reference (which the others are aligned to and compared against) is the middle exposure
        int ref_index = 0;
        if( hdr ) {
            List<Integer> order = new ArrayList<>();
            for(int i=0;i<frames.size();i++)
                order.add(i);
            final List<MaxResMerge.Frame> f = frames;
            Collections.sort(order, new Comparator<Integer>() {
                @Override
                public int compare(Integer a, Integer b) {
                    return Double.compare(f.get(a).exposure, f.get(b).exposure);
                }
            });
            ref_index = order.get(order.size() / 2);
        }
        final MaxResJob ref_job = frames.get(ref_index).job;
        final int width = ref_job.width;
        final int height = ref_job.height;
        final MaxResMerge.Frame ref_frame = frames.get(ref_index);
        final Date date = new Date(ref_job.created_ms);

        // the pixel data: each frame is mapped from its file and converted into one of two reusable buffers (one kept for the reference)
        final ByteBuffer [] buffers = new ByteBuffer[2];
        MaxResMerge.PixelSource source = new MaxResMerge.PixelSource() {
            @Override
            public ByteBuffer load(MaxResMerge.Frame frame) throws IOException {
                int slot = frame == ref_frame ? 0 : 1;
                if( buffers[slot] == null )
                    buffers[slot] = MaxResMerge.allocateNative(width * height * 2).order(ByteOrder.LITTLE_ENDIAN);
                RandomAccessFile file = new RandomAccessFile(frame.job.rawFile(dir), "r");
                try {
                    FileChannel channel = file.getChannel();
                    MappedByteBuffer raw = channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size());
                    return MaxResRaw.convert(raw, frame.job.format, frame.job.width, frame.job.height, frame.job.row_stride, frame.job.cfa, frame.job.remosaic_mode, buffers[slot]);
                }
                finally {
                    file.close();
                }
            }
        };
        MaxResMerge.Result merged = MaxResMerge.merge(frames, ref_index, width, height, ref_job.cfa, hdr, source);
        buffers[0] = null;
        buffers[1] = null;
        System.gc();
        final ByteBuffer pixels = merged.pixels;
        float max_radiance = 65535.0f / merged.unit;

        if( ref_job.want_jpeg && !ref_job.jpeg_done ) {
            MaxResJpeg.Params params = new MaxResJpeg.Params();
            params.cfa = ref_job.cfa;
            params.white_level = merged.unit; // the merged data has a black level of 0, and "unit" represents the reference's white
            params.wb_gains = ref_job.wb_gains;
            params.ccm = ref_job.ccm;
            params.jpeg_quality = ref_job.jpeg_quality;
            params.exif_orientation = ref_job.orientation;
            params.desqueeze = ref_job.desqueeze;
            final Look look = LookManager.get(context, ref_job.look_id);
            params.look = look;
            if( hdr ) {
                params.tone_mode = MaxResJpeg.TONE_HDR;
                params.max_value = 65535.0f; // (values above the reference's white are real highlight data)
                params.tone_white = max_radiance;
            }
            params.exif_segment = MaxResExif.buildApp1(ref_job, MaxResJpeg.outputWidth(width, ref_job.desqueeze), height);
            final byte [] jpeg = MaxResJpeg.develop(pixels, width, height, params);
            MaxResSaver.Saved saved = saver.save("jpg", "image/jpeg", date, ref_job.suffix + (look != null ? look.fileSuffix() : ""), new MaxResSaver.Writer() {
                @Override
                public void write(OutputStream output) throws IOException {
                    output.write(jpeg);
                }
            });
            ref_job.jpeg_done = true;
            MaxResQueue.update(context, ref_job);
            notifySaved(saved, false);
        }
        if( ref_job.want_dng && !ref_job.dng_done ) {
            // the merged data is linear, 16 bit, with a black level of 0; for HDR, scaled so that the extra range fits
            final MaxResJob dng_job = ref_job.copy();
            for(int i=0;i<4;i++)
                dng_job.black_level[i] = 0;
            dng_job.black_level_dyn = null;
            dng_job.white_level = 65535;
            dng_job.noise_profile = null; // no longer applies
            if( merged.unit != 65535 )
                dng_job.baseline_exposure = Math.log(65535.0 / merged.unit) / Math.log(2.0);
            MaxResSaver.Saved saved = saver.save("dng", "image/dng", date, ref_job.suffix, new MaxResSaver.Writer() {
                @Override
                public void write(OutputStream output) throws IOException {
                    MaxResDng.write(output, pixels, dng_job.width, dng_job.height, dng_job);
                }
            });
            ref_job.dng_done = true;
            MaxResQueue.update(context, ref_job);
            notifySaved(saved, true);
        }
        for(MaxResJob job : group)
            MaxResQueue.remove(context, job);
    }

    /** Processes the job, saving the outputs that are wanted and haven't already been saved. Removes the job from the queue when
     *  done. Slow (several seconds) and memory hungry - call on a background thread, one job at a time.
     * @throws IOException or other exceptions if it fails; the job is left in the queue (with its progress saved).
     */
    static void process(Context context, MaxResSaver saver, MaxResJob job) throws IOException {
        File dir = MaxResQueue.dir(context);
        File raw_file = job.rawFile(dir);
        RandomAccessFile file = new RandomAccessFile(raw_file, "r");
        try {
            FileChannel channel = file.getChannel();
            // mapped, rather than read, so it doesn't need 60MB+ of heap
            MappedByteBuffer raw = channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size());
            // n.b., this is the same pixel data for both the JPEG and the DNG, so only converted once
            ByteBuffer pixels = MaxResRaw.convert(raw, job.format, job.width, job.height, job.row_stride, job.cfa, job.remosaic_mode);
            final Date date = new Date(job.created_ms);

            if( job.want_jpeg && !job.jpeg_done ) {
                MaxResJpeg.Params params = new MaxResJpeg.Params();
                params.cfa = job.cfa;
                params.white_level = job.white_level;
                for(int i=0;i<4;i++)
                    params.black_level[i] = job.blackLevel(i);
                params.wb_gains = job.wb_gains;
                params.ccm = job.ccm;
                params.jpeg_quality = job.jpeg_quality;
                params.exif_orientation = job.orientation;
                params.desqueeze = job.desqueeze;
                final Look look = LookManager.get(context, job.look_id);
                params.look = look;
                if( job.merge_mode == MaxResJob.MERGE_DRO )
                    params.tone_mode = MaxResJpeg.TONE_DRO;
                int out_width = MaxResJpeg.outputWidth(job.width, job.desqueeze);
                params.exif_segment = MaxResExif.buildApp1(job, out_width, job.height);
                final byte [] jpeg = MaxResJpeg.develop(pixels, job.width, job.height, params);
                MaxResSaver.Saved saved = saver.save("jpg", "image/jpeg", date, job.suffix + (look != null ? look.fileSuffix() : ""), new MaxResSaver.Writer() {
                    @Override
                    public void write(OutputStream output) throws IOException {
                        output.write(jpeg);
                    }
                });
                job.jpeg_done = true;
                MaxResQueue.update(context, job);
                notifySaved(saved, false);
            }

            if( job.want_dng && !job.dng_done ) {
                final ByteBuffer dng_pixels = pixels;
                final MaxResJob dng_job = job;
                MaxResSaver.Saved saved = saver.save("dng", "image/dng", date, job.suffix, new MaxResSaver.Writer() {
                    @Override
                    public void write(OutputStream output) throws IOException {
                        MaxResDng.write(output, dng_pixels, dng_job.width, dng_job.height, dng_job);
                    }
                });
                job.dng_done = true;
                MaxResQueue.update(context, job);
                notifySaved(saved, true);
            }
        }
        finally {
            file.close();
        }
        MaxResQueue.remove(context, job);
        if( MyDebug.LOG )
            Log.d(TAG, "finished job " + job.id);
    }

    private static void notifySaved(MaxResSaver.Saved saved, boolean is_raw) {
        MaxResQueue.Listener listener = MaxResQueue.getListener();
        if( listener != null )
            listener.onSaved(saved.uri, saved.file, is_raw);
    }
}

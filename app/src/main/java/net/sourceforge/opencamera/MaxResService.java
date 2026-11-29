package net.sourceforge.opencamera;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;
import androidx.core.content.ContextCompat;

import net.sourceforge.opencamera.cameracontroller.MaxResJob;

import java.util.List;

/** Foreground service that processes the queue of maximum resolution photos (see MaxResQueue).
 *  <p>
 *  It's a foreground service so that the system keeps the app's process alive while photos are being processed - which is what
 *  lets the user close the app, or carry on taking photos, and trust that the photos queued so far will be finished. It
 *  stops itself when the queue is empty. If the process is killed anyway, the queue is on disk, so the work resumes when the
 *  service is next started (the app starts it when opened, if there's anything waiting).
 */
public class MaxResService extends Service {
    private static final String TAG = "MaxResService";

    private static final String CHANNEL_ID = "maxres_processing";
    private static final int NOTIFICATION_ID = 4101;
    private static final int RESULT_NOTIFICATION_ID = 4102;
    private static final int MAX_ATTEMPTS = 3;

    private final Object lock = new Object();
    private Thread worker; // guarded by lock
    private volatile int last_start_id;

    /** Starts processing the queue (if it's not already running). Call when photos are queued, or when the app starts. Must be
     *  called while the app is in the foreground (which is the case when taking a photo, or opening the app).
     */
    public static void start(Context context) {
        try {
            Intent intent = new Intent(context.getApplicationContext(), MaxResService.class);
            ContextCompat.startForegroundService(context.getApplicationContext(), intent);
        }
        catch(Exception e) {
            // e.g., if the system doesn't allow starting a foreground service right now; the queue is on disk, so it will be
            // processed next time the service is started
            Log.e(TAG, "failed to start service: " + e);
        }
    }

    /** Starts the service if there are photos waiting.
     */
    public static void startIfPending(Context context) {
        if( MaxResQueue.pendingCount(context) > 0 )
            start(context);
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // n.b., must call startForeground() promptly after being started with startForegroundService()
        last_start_id = startId;
        showForeground(MaxResQueue.pendingCount(this), 0);
        synchronized( lock ) {
            if( worker == null ) {
                worker = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        work();
                    }
                }, "MaxResService");
                worker.start();
            }
        }
        // if the process is killed whilst there's work to do, the system restarts the service
        return START_STICKY;
    }

    /** The system stops foreground services of this type after a time limit (Android 15+); the queue is on disk, so work
     *  continues when it's next started.
     */
    @Override
    public void onTimeout(int startId, int fgsType) {
        Log.e(TAG, "foreground service timed out");
        stopSelf();
    }

    @Override
    public void onDestroy() {
        synchronized( lock ) {
            worker = null;
        }
        super.onDestroy();
    }

    private void createChannel() {
        if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ) {
            NotificationManager manager = (NotificationManager)getSystemService(Context.NOTIFICATION_SERVICE);
            if( manager != null && manager.getNotificationChannel(CHANNEL_ID) == null ) {
                NotificationChannel channel = new NotificationChannel(CHANNEL_ID, getString(R.string.max_res_notification_channel), NotificationManager.IMPORTANCE_LOW);
                channel.setShowBadge(false);
                manager.createNotificationChannel(channel);
            }
        }
    }

    private Notification buildNotification(int pending, int done) {
        createChannel();
        String title = getResources().getQuantityString(R.plurals.max_res_processing_title, Math.max(1, pending), Math.max(1, pending));
        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_photo_camera_white_48dp)
                .setContentTitle(title)
                .setContentText(getString(R.string.max_res_processing_text))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setProgress(0, 0, true);
        return builder.build();
    }

    private void showForeground(int pending, int done) {
        Notification notification = buildNotification(pending, done);
        try {
            if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ) {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            }
            else {
                startForeground(NOTIFICATION_ID, notification);
            }
        }
        catch(Exception e) {
            Log.e(TAG, "startForeground failed: " + e);
        }
    }

    private void work() {
        MaxResSaver saver = new MaxResSaver(this);
        int n_done = 0;
        int n_failed = 0;
        while( true ) {
            List<MaxResJob> work = MaxResQueue.nextWork(this);
            if( work == null ) {
                // only incomplete groups of frames (which are still being captured, or never will be) - wait a little
                try {
                    Thread.sleep(1000);
                }
                catch(InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                continue;
            }
            if( work.isEmpty() ) {
                synchronized( lock ) {
                    // check again whilst holding the lock, as a new job may have been added (and start() called) since
                    if( MaxResQueue.pendingCount(this) == 0 ) {
                        worker = null;
                        break;
                    }
                }
                continue;
            }
            showForeground(MaxResQueue.pendingCount(this), n_done);
            try {
                for(MaxResJob job : work) {
                    job.attempts++;
                    MaxResQueue.update(this, job);
                }
                MaxResProcessor.processGroup(this, saver, work);
                n_done++;
            }
            catch(Throwable e) { // including OutOfMemoryError
                MaxResJob first = work.get(0);
                Log.e(TAG, "failed to process job " + first.id + " (attempt " + first.attempts + "): " + e);
                if( first.attempts >= MAX_ATTEMPTS ) {
                    for(MaxResJob job : work)
                        MaxResQueue.setAsideFailed(this, job);
                    n_failed++;
                    MaxResQueue.Listener listener = MaxResQueue.getListener();
                    if( listener != null )
                        listener.onFailed(first);
                }
                else {
                    // try again (after letting memory be freed)
                    System.gc();
                    try {
                        Thread.sleep(1000);
                    }
                    catch(InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
            System.gc();
            MaxResQueue.notifyQueueChanged(this);
        }
        showResult(n_done, n_failed);
        // only stops if no more start requests have arrived since we last looked (if one has, a new worker has been started)
        if( stopSelfResult(last_start_id) ) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
        }
    }

    /** Tells the user the outcome, when the queue has been processed.
     */
    private void showResult(int n_done, int n_failed) {
        if( n_done == 0 && n_failed == 0 )
            return;
        try {
            NotificationManager manager = (NotificationManager)getSystemService(Context.NOTIFICATION_SERVICE);
            if( manager == null )
                return;
            createChannel();
            String text;
            if( n_failed > 0 )
                text = getResources().getQuantityString(R.plurals.max_res_failed, n_failed, n_failed);
            else
                text = getResources().getQuantityString(R.plurals.max_res_done, n_done, n_done);
            Notification notification = new NotificationCompat.Builder(this, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_photo_camera_white_48dp)
                    .setContentTitle(text)
                    .setAutoCancel(true)
                    .setTimeoutAfter(15000)
                    .setPriority(NotificationCompat.PRIORITY_LOW)
                    .build();
            manager.notify(RESULT_NOTIFICATION_ID, notification);
        }
        catch(Exception e) {
            // e.g., SecurityException without notification permission - not important
            Log.e(TAG, "failed to show result notification: " + e);
        }
    }
}

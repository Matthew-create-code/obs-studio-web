package com.obsstudioweb.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.display.DisplayManager;
import android.graphics.PixelFormat;
import android.hardware.display.VirtualDisplay;
import android.media.ImageReader;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.util.DisplayMetrics;
import android.view.Display;
import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public class ScreenRecordService extends Service {

    public interface Cb {
        void ok(String s);
        void fail(String m);
    }

    public static final String ACTION_START = "OBS_START";
    public static final String ACTION_STOP = "OBS_STOP";
    private static final String CHANNEL = "obs_rec";

    public static volatile boolean running = false;
    public static Cb startCb;
    public static Cb stopCb;
    public static Cb stopListener;

    private MediaProjection projection;
    private MediaRecorder recorder;
    private ImageReader imageReader;
    private VirtualDisplay display;
    private ParcelFileDescriptor pfd;
    private Uri outUri;
    private boolean stopping = false;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopRecording();
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(action)) {
            startRecording(intent);
        }
        return START_NOT_STICKY;
    }

    private Notification buildNotification(boolean share) {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch =
                new NotificationChannel(CHANNEL, "Screen recording", NotificationManager.IMPORTANCE_LOW);
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).createNotificationChannel(ch);
        }
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
            ? new Notification.Builder(this, CHANNEL)
            : new Notification.Builder(this);
        b.setContentTitle("OBS Studio")
            .setContentText(share ? "Sharing your screen" : "Recording your screen")
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setOngoing(true);
        Intent si = new Intent(this, ScreenRecordService.class);
        si.setAction(ACTION_STOP);
        PendingIntent pi = PendingIntent.getService(this, 0, si,
            PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));
        b.addAction(android.R.drawable.ic_delete, "Stop", pi);
        return b.build();
    }

    private void startRecording(Intent intent) {
        final boolean mic = intent.getBooleanExtra("mic", false);
        try {
            final boolean share = intent.getBooleanExtra("share", false);
            Notification n = buildNotification(share);
            if (Build.VERSION.SDK_INT >= 29) {
                int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
                if (mic && Build.VERSION.SDK_INT >= 30) {
                    type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
                }
                startForeground(1, n, type);
            } else {
                startForeground(1, n);
            }

            int code = intent.getIntExtra("code", 0);
            Intent data = intent.getParcelableExtra("data");
            MediaProjectionManager mgr =
                (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            projection = mgr.getMediaProjection(code, data);
            projection.registerCallback(new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    stopRecording();
                }
            }, new Handler(Looper.getMainLooper()));

            DisplayMetrics dm = new DisplayMetrics();
            Display d = ((DisplayManager) getSystemService(DISPLAY_SERVICE)).getDisplay(Display.DEFAULT_DISPLAY);
            d.getRealMetrics(dm);
            float sc = Math.min(1f, 1920f / Math.max(dm.widthPixels, dm.heightPixels));
            int w = ((int) (dm.widthPixels * sc)) / 2 * 2;
            int h = ((int) (dm.heightPixels * sc)) / 2 * 2;

            if (share) {
                imageReader = ImageReader.newInstance(320, 180, PixelFormat.RGBA_8888, 2);
                display = projection.createVirtualDisplay(
                    "OBS-share", 320, 180, dm.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    imageReader.getSurface(), null, null);
                running = true;
                if (startCb != null) {
                    startCb.ok("");
                    startCb = null;
                }
                return;
            }

            recorder = new MediaRecorder();
            if (mic) recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            openOutput();
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
            if (mic) {
                recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
                recorder.setAudioEncodingBitRate(128000);
                recorder.setAudioSamplingRate(44100);
            }
            recorder.setVideoSize(w, h);
            recorder.setVideoFrameRate(30);
            recorder.setVideoEncodingBitRate(8000000);
            recorder.prepare();

            display = projection.createVirtualDisplay(
                "OBS", w, h, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                recorder.getSurface(), null, null);
            recorder.start();
            running = true;
            if (startCb != null) {
                startCb.ok("");
                startCb = null;
            }
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.toString() : e.getMessage();
            cleanup();
            running = false;
            stopForeground(true);
            stopSelf();
            if (startCb != null) {
                startCb.fail(msg);
                startCb = null;
            }
        }
    }

    private void openOutput() throws Exception {
        String name = "OBS_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".mp4";
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.Video.Media.DISPLAY_NAME, name);
            v.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
            v.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/OBS Studio");
            v.put(MediaStore.Video.Media.IS_PENDING, 1);
            outUri = getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
            pfd = getContentResolver().openFileDescriptor(outUri, "w");
            recorder.setOutputFile(pfd.getFileDescriptor());
        } else {
            File dir = new File(getExternalFilesDir(Environment.DIRECTORY_MOVIES), "OBS Studio");
            dir.mkdirs();
            File f = new File(dir, name);
            recorder.setOutputFile(f.getAbsolutePath());
            outUri = Uri.fromFile(f);
        }
    }

    private void cleanup() {
        try { if (display != null) display.release(); } catch (Exception e) { }
        try { if (recorder != null) recorder.release(); } catch (Exception e) { }
        try { if (imageReader != null) imageReader.close(); } catch (Exception e) { }
        imageReader = null;
        try { if (projection != null) projection.stop(); } catch (Exception e) { }
        try { if (pfd != null) pfd.close(); } catch (Exception e) { }
        display = null;
        recorder = null;
        projection = null;
        pfd = null;
    }

    private synchronized void stopRecording() {
        if (stopping) return;
        stopping = true;
        String result = null;
        try {
            if (recorder != null && running) recorder.stop();
        } catch (Exception e) { }
        cleanup();
        if (outUri != null) {
            if (Build.VERSION.SDK_INT >= 29) {
                try {
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.Video.Media.IS_PENDING, 0);
                    getContentResolver().update(outUri, v, null, null);
                } catch (Exception e) { }
            }
            result = outUri.toString();
        }
        outUri = null;
        running = false;
        stopForeground(true);
        stopSelf();
        stopping = false;
        if (stopCb != null) {
            stopCb.ok(result);
            stopCb = null;
        } else if (stopListener != null) {
            stopListener.ok(result);
        }
    }
}

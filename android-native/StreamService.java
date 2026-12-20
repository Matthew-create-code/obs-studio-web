package com.obsstudioweb.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.view.Display;

import com.pedro.common.ConnectChecker;
import com.pedro.encoder.input.gl.render.filters.object.ImageObjectFilterRender;
import com.pedro.encoder.utils.gl.TranslateTo;
import com.pedro.library.rtmp.RtmpDisplay;
import com.pedro.library.view.GlInterface;
import com.pedro.library.view.TakePhotoCallback;

import java.io.ByteArrayOutputStream;

/**
 * Streams the phone screen (or a "black screen" card) to an RTMP server such as YouTube Live.
 */
public class StreamService extends Service implements ConnectChecker {

    public interface Events {
        void state(String state, String reason);
        void frame(String b64);
    }

    public static final String ACTION_START = "OBS_STREAM_START";
    public static final String ACTION_STOP = "OBS_STREAM_STOP";
    private static final String CHANNEL = "obs_stream";

    public static volatile boolean running = false;
    public static volatile String mode = "screen";
    public static volatile Bitmap card = null;
    public static volatile Bitmap overlay = null;
    public static Events events;
    private static volatile StreamService instance;

    private final Handler main = new Handler(Looper.getMainLooper());
    private RtmpDisplay display;
    private ImageObjectFilterRender ovFilter;
    private HandlerThread worker;
    private Handler wh;
    private volatile boolean photoLoop = false;
    private volatile boolean photoPending = false;
    private volatile long photoAt = 0;
    private boolean stopping = false;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            teardown("stopped", "");
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(action)) {
            if (running) {
                try { startForeground(2, buildNotification()); } catch (Throwable t) { }
                return START_NOT_STICKY;
            }
            startStreaming(intent);
        }
        return START_NOT_STICKY;
    }

    private Notification buildNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Live streaming", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }
        Intent stop = new Intent(this, StreamService.class);
        stop.setAction(ACTION_STOP);
        int pf = Build.VERSION.SDK_INT >= 23 ? (PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE) : PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent sp = PendingIntent.getService(this, 7, stop, pf);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        b.setContentTitle("OBS Studio is live")
            .setContentText("Tap Stop to end the stream")
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setOngoing(true)
            .addAction(new Notification.Action.Builder(android.R.drawable.ic_media_pause, "Stop", sp).build());
        return b.build();
    }

    private void startStreaming(Intent i) {
        if (running) {
            return;
        }
        stopping = false;
        final String url = i.getStringExtra("url");
        boolean mic = i.getBooleanExtra("mic", true);
        int code = i.getIntExtra("code", 0);
        Intent data = i.getParcelableExtra("data");
        String m = i.getStringExtra("mode");
        mode = "card".equals(m) ? "card" : "screen";
        try {
            Notification n = buildNotification();
            if (Build.VERSION.SDK_INT >= 30) {
                int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
                if (mic) type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
                startForeground(2, n, type);
            } else if (Build.VERSION.SDK_INT >= 29) {
                startForeground(2, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            } else {
                startForeground(2, n);
            }
            DisplayMetrics dm = new DisplayMetrics();
            Display d = ((DisplayManager) getSystemService(Context.DISPLAY_SERVICE)).getDisplay(Display.DEFAULT_DISPLAY);
            d.getRealMetrics(dm);
            boolean land = dm.widthPixels >= dm.heightPixels;
            int w = land ? 1280 : 720;
            int h = land ? 720 : 1280;

            display = new RtmpDisplay(this, true, this);
            display.setIntentResult(code, data);
            display.getGlInterface().setForceRender(true, 15);
            boolean v = display.prepareVideo(w, h, 30, 3000 * 1000, 0, dm.densityDpi);
            boolean a = false;
            if (mic) {
                try {
                    a = display.prepareAudio(128 * 1000, 44100, true, false, false);
                } catch (Throwable t) {
                    a = false;
                }
            }
            if (!v) {
                emit("failed", "This phone could not start the video encoder");
                teardown("failed", "");
                return;
            }
            if (a && ScreenRecordService.micMuted) display.disableAudio();
            instance = this;
            display.startStream(url);
            running = true;
            applyMode();
            startPhotos();
            emit("starting", "");
        } catch (Throwable t) {
            String msg = t.getMessage() == null ? t.toString() : t.getMessage();
            emit("failed", msg);
            teardown("failed", "");
        }
    }

    private synchronized void teardown(String endState, String reason) {
        if (stopping) return;
        stopping = true;
        photoLoop = false;
        main.removeCallbacks(photoTick);
        try {
            if (display != null) display.stopStream();
        } catch (Throwable t) { }
        display = null;
        running = false;
        instance = null;
        if (worker != null) {
            try { worker.quitSafely(); } catch (Throwable t) { }
            worker = null;
            wh = null;
        }
        try { stopForeground(true); } catch (Throwable t) { }
        stopSelf();
        if (!"failed".equals(endState) || reason.length() > 0) {
            emit(endState, reason);
        }
        stopping = false;
    }

    private static void emit(String s, String r) {
        Events e = events;
        if (e != null) e.state(s, r == null ? "" : r);
    }

    // ---- what viewers see: the real screen, or the black card ----
    // The library frees a bitmap after uploading it to the GPU, so always give it a copy.
    private static Bitmap dup(Bitmap b) {
        try {
            return b.copy(Bitmap.Config.ARGB_8888, false);
        } catch (Throwable t) {
            return null;
        }
    }

    void applyMode() {
        if (display == null) return;
        try {
            GlInterface gl = display.getGlInterface();
            if (gl == null) return;
            gl.clearFilters();
            ovFilter = null;
            Bitmap c = card;
            boolean isCard = "card".equals(mode);
            if (isCard && c != null) {
                Bitmap cc = dup(c);
                if (cc != null) {
                    ImageObjectFilterRender f = new ImageObjectFilterRender();
                    gl.addFilter(f);
                    f.setImage(cc);
                    f.setScale(100f, 100f);
                    f.setPosition(TranslateTo.CENTER);
                }
            }
            if (isCard && c == null) {
                gl.muteVideo();
            } else if (gl.isVideoMuted()) {
                gl.unMuteVideo();
            }
            Bitmap ov = overlay;
            if (ov != null) {
                Bitmap oc = dup(ov);
                if (oc != null) {
                    ImageObjectFilterRender o = new ImageObjectFilterRender();
                    gl.addFilter(o);
                    o.setImage(oc);
                    o.setScale(100f, 100f);
                    o.setPosition(TranslateTo.CENTER);
                    ovFilter = o;
                }
            }
        } catch (Throwable t) { }
    }

    void applyOverlay() {
        if (display == null) return;
        try {
            Bitmap ov = overlay;
            if (ov == null || ovFilter == null) {
                applyMode();
                return;
            }
            Bitmap oc = dup(ov);
            if (oc == null) return;
            ovFilter.setImage(oc);
            ovFilter.setScale(100f, 100f);
            ovFilter.setPosition(TranslateTo.CENTER);
        } catch (Throwable t) { }
    }

    void applyMic() {
        try {
            if (display == null) return;
            if (ScreenRecordService.micMuted) display.disableAudio(); else display.enableAudio();
        } catch (Throwable t) { }
    }

    static void refresh() {
        final StreamService s = instance;
        if (s == null) return;
        s.main.post(new Runnable() {
            @Override
            public void run() {
                s.applyMode();
            }
        });
    }

    static void refreshOverlay() {
        final StreamService s = instance;
        if (s == null) return;
        s.main.post(new Runnable() {
            @Override
            public void run() {
                s.applyOverlay();
            }
        });
    }

    static void refreshMic() {
        final StreamService s = instance;
        if (s == null) return;
        s.main.post(new Runnable() {
            @Override
            public void run() {
                s.applyMic();
            }
        });
    }

    // ---- live preview frames for the app ----
    private void startPhotos() {
        worker = new HandlerThread("obs-frames");
        worker.start();
        wh = new Handler(worker.getLooper());
        photoLoop = true;
        photoPending = false;
        main.postDelayed(photoTick, 800);
    }

    private final Runnable photoTick = new Runnable() {
        @Override
        public void run() {
            if (!photoLoop) return;
            main.postDelayed(this, 450);
            if (display == null || events == null || !"screen".equals(mode)) return;
            long now = System.currentTimeMillis();
            if (photoPending && now - photoAt < 3000) return;
            photoPending = true;
            photoAt = now;
            try {
                display.getGlInterface().takePhoto(new TakePhotoCallback() {
                    @Override
                    public void onTakePhoto(final Bitmap bmp) {
                        Handler h = wh;
                        if (h == null) {
                            photoPending = false;
                            return;
                        }
                        h.post(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    sendFrame(bmp);
                                } catch (Throwable t) { }
                                photoPending = false;
                            }
                        });
                    }
                });
            } catch (Throwable t) {
                photoPending = false;
            }
        }
    };

    private void sendFrame(Bitmap bmp) {
        if (bmp == null || bmp.getWidth() <= 0) return;
        int w = 480;
        int h = Math.max(1, bmp.getHeight() * w / bmp.getWidth());
        Bitmap s = Bitmap.createScaledBitmap(bmp, w, h, true);
        ByteArrayOutputStream os = new ByteArrayOutputStream();
        s.compress(Bitmap.CompressFormat.JPEG, 55, os);
        String b64 = Base64.encodeToString(os.toByteArray(), Base64.NO_WRAP);
        if (s != bmp) s.recycle();
        Events e = events;
        if (e != null) e.frame(b64);
    }

    // ---- connection events from the RTMP client ----
    @Override
    public void onConnectionStarted(String url) { }

    @Override
    public void onConnectionSuccess() {
        emit("connected", "");
    }

    @Override
    public void onConnectionFailed(final String reason) {
        main.post(new Runnable() {
            @Override
            public void run() {
                teardown("failed", reason == null || reason.length() == 0 ? "Could not connect" : reason);
            }
        });
    }

    @Override
    public void onNewBitrate(long bitrate) { }

    @Override
    public void onDisconnect() {
        if (stopping || !running) return;
        main.post(new Runnable() {
            @Override
            public void run() {
                teardown("failed", "Connection lost");
            }
        });
    }

    @Override
    public void onAuthError() {
        main.post(new Runnable() {
            @Override
            public void run() {
                teardown("failed", "The stream key was rejected");
            }
        });
    }

    @Override
    public void onAuthSuccess() { }

    @Override
    public void onDestroy() {
        photoLoop = false;
        super.onDestroy();
    }
}

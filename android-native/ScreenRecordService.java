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
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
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
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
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
    public static volatile boolean busy = false;
    public static volatile float micGain = 1f;
    public static volatile boolean micMuted = false;
    public static Cb startCb;
    public static Cb stopCb;
    public static Cb stopListener;

    private MediaProjection projection;
    private MediaRecorder recorder;
    private ImageReader imageReader;
    private VirtualDisplay display;
    private ParcelFileDescriptor pfd;
    private boolean stopping = false;
    private File vFile;
    private File aFile;
    private AudioRecord micRec;
    private MediaCodec aEnc;
    private MediaMuxer aMux;
    private Thread aThread;
    private volatile boolean micRunning = false;
    private volatile boolean audioValid = false;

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

            stopping = false;
            audioValid = false;
            String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            vFile = new File(getCacheDir(), "obs_v_" + stamp + ".mp4");
            aFile = new File(getCacheDir(), "obs_a_" + stamp + ".m4a");
            recorder = new MediaRecorder();
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setOutputFile(vFile.getAbsolutePath());
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
            recorder.setVideoSize(w, h);
            recorder.setVideoFrameRate(30);
            recorder.setVideoEncodingBitRate(8000000);
            recorder.prepare();

            display = projection.createVirtualDisplay(
                "OBS", w, h, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                recorder.getSurface(), null, null);
            recorder.start();
            if (mic) {
                try {
                    startAudio(aFile);
                } catch (Throwable t) {
                    micRunning = false;
                }
            }
            running = true;
            if (startCb != null) {
                startCb.ok("");
                startCb = null;
            }
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.toString() : e.getMessage();
            stopAudio();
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

    private static void applyGain(byte[] b, int n) {
        float g = micMuted ? 0f : micGain;
        if (g >= 0.999f && g <= 1.001f) return;
        for (int i = 0; i + 1 < n; i += 2) {
            int v = (short) ((b[i] & 0xff) | (b[i + 1] << 8));
            v = (int) (v * g);
            if (v > 32767) v = 32767;
            if (v < -32768) v = -32768;
            b[i] = (byte) (v & 0xff);
            b[i + 1] = (byte) ((v >> 8) & 0xff);
        }
    }

    private void startAudio(File out) throws Exception {
        final int rate = 44100;
        int min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (min <= 0) throw new IllegalStateException("No microphone");
        micRec = new AudioRecord(MediaRecorder.AudioSource.MIC, rate,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min * 2, 16384));
        if (micRec.getState() != AudioRecord.STATE_INITIALIZED) {
            micRec.release();
            micRec = null;
            throw new IllegalStateException("Microphone unavailable");
        }
        MediaFormat f = MediaFormat.createAudioFormat("audio/mp4a-latm", rate, 1);
        f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        f.setInteger(MediaFormat.KEY_BIT_RATE, 128000);
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
        aEnc = MediaCodec.createEncoderByType("audio/mp4a-latm");
        aEnc.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        aEnc.start();
        aMux = new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        micRunning = true;
        micRec.startRecording();
        aThread = new Thread(new Runnable() {
            @Override
            public void run() {
                audioLoop(rate);
            }
        });
        aThread.start();
    }

    private void audioLoop(int rate) {
        byte[] buf = new byte[4096];
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long samples = 0;
        int track = -1;
        boolean muxStarted = false;
        boolean inputDone = false;
        boolean outputDone = false;
        try {
            while (!outputDone) {
                if (!inputDone) {
                    int n = micRunning ? micRec.read(buf, 0, buf.length) : -1;
                    if (micRunning && n < 0) {
                        try { Thread.sleep(20); } catch (InterruptedException e) { }
                    } else if (n > 0 || !micRunning) {
                        int ii = -1;
                        for (int tries = 0; tries < 5 && ii < 0; tries++) {
                            ii = aEnc.dequeueInputBuffer(10000);
                        }
                        if (ii >= 0) {
                            ByteBuffer ib = aEnc.getInputBuffer(ii);
                            ib.clear();
                            long pts = samples * 1000000L / rate;
                            if (n > 0) {
                                applyGain(buf, n);
                                ib.put(buf, 0, n);
                                samples += n / 2;
                                aEnc.queueInputBuffer(ii, 0, n, pts, 0);
                            } else {
                                aEnc.queueInputBuffer(ii, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inputDone = true;
                            }
                        }
                    }
                }
                int oi = aEnc.dequeueOutputBuffer(info, 0);
                while (oi != MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        track = aMux.addTrack(aEnc.getOutputFormat());
                        aMux.start();
                        muxStarted = true;
                    } else if (oi >= 0) {
                        ByteBuffer ob = aEnc.getOutputBuffer(oi);
                        if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0;
                        if (info.size > 0 && muxStarted && ob != null) {
                            ob.position(info.offset);
                            ob.limit(info.offset + info.size);
                            aMux.writeSampleData(track, ob, info);
                        }
                        aEnc.releaseOutputBuffer(oi, false);
                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true;
                            break;
                        }
                    }
                    oi = aEnc.dequeueOutputBuffer(info, 0);
                }
            }
        } catch (Throwable t) {
            // keep whatever audio was written
        } finally {
            try { micRec.stop(); } catch (Throwable t) { }
            try { micRec.release(); } catch (Throwable t) { }
            try { aEnc.stop(); } catch (Throwable t) { }
            try { aEnc.release(); } catch (Throwable t) { }
            try { if (muxStarted) aMux.stop(); } catch (Throwable t) { muxStarted = false; }
            try { aMux.release(); } catch (Throwable t) { }
            audioValid = muxStarted;
        }
    }

    private void stopAudio() {
        micRunning = false;
        Thread t = aThread;
        aThread = null;
        if (t != null) {
            try { t.join(5000); } catch (InterruptedException e) { }
        }
    }

    private static int findTrack(MediaExtractor ex, String prefix) {
        for (int i = 0; i < ex.getTrackCount(); i++) {
            String m = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
            if (m != null && m.startsWith(prefix)) return i;
        }
        return -1;
    }

    private boolean remux(File v, File a, ParcelFileDescriptor out, File dest) throws Exception {
        MediaExtractor ve = new MediaExtractor();
        MediaExtractor ae = null;
        MediaMuxer mm = null;
        boolean started = false;
        try {
            ve.setDataSource(v.getAbsolutePath());
            int vi = findTrack(ve, "video/");
            if (vi < 0) return false;
            ve.selectTrack(vi);
            MediaFormat vf = ve.getTrackFormat(vi);
            int ai = -1;
            MediaFormat af = null;
            if (a != null && a.exists() && a.length() > 0) {
                ae = new MediaExtractor();
                ae.setDataSource(a.getAbsolutePath());
                ai = findTrack(ae, "audio/");
                if (ai >= 0) {
                    ae.selectTrack(ai);
                    af = ae.getTrackFormat(ai);
                }
            }
            if (dest != null) {
                mm = new MediaMuxer(dest.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            } else {
                mm = new MediaMuxer(out.getFileDescriptor(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            }
            int vt = mm.addTrack(vf);
            int at = af != null ? mm.addTrack(af) : -1;
            mm.start();
            started = true;
            ByteBuffer bb = ByteBuffer.allocate(2 * 1024 * 1024);
            MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
            long vtm = ve.getSampleTime();
            long atm = at >= 0 ? ae.getSampleTime() : -1;
            while (vtm >= 0 || atm >= 0) {
                boolean useV = vtm >= 0 && (atm < 0 || vtm <= atm);
                MediaExtractor ex = useV ? ve : ae;
                bb.clear();
                int sz = ex.readSampleData(bb, 0);
                if (sz < 0) {
                    if (useV) vtm = -1; else atm = -1;
                    continue;
                }
                bi.set(0, sz, ex.getSampleTime(), ex.getSampleFlags());
                mm.writeSampleData(useV ? vt : at, bb, bi);
                ex.advance();
                if (useV) vtm = ve.getSampleTime(); else atm = ae.getSampleTime();
            }
            mm.stop();
            started = false;
            return true;
        } finally {
            try { if (mm != null) { if (started) mm.stop(); mm.release(); } } catch (Throwable t) { }
            try { ve.release(); } catch (Throwable t) { }
            try { if (ae != null) ae.release(); } catch (Throwable t) { }
        }
    }

    private void copyRaw(File v, Uri target, File dest) throws Exception {
        InputStream in = new FileInputStream(v);
        OutputStream os = dest != null ? new FileOutputStream(dest) : getContentResolver().openOutputStream(target, "rwt");
        try {
            byte[] b = new byte[65536];
            int n;
            while ((n = in.read(b)) > 0) os.write(b, 0, n);
        } finally {
            try { in.close(); } catch (Throwable t) { }
            try { os.close(); } catch (Throwable t) { }
        }
    }

    private String publish(File v, File a) {
        Uri target = null;
        File dest = null;
        ParcelFileDescriptor out = null;
        try {
            String name = "OBS_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".mp4";
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Video.Media.DISPLAY_NAME, name);
                cv.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
                cv.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/OBS Studio");
                cv.put(MediaStore.Video.Media.IS_PENDING, 1);
                target = getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv);
                out = getContentResolver().openFileDescriptor(target, "rw");
            } else {
                File dir = new File(getExternalFilesDir(Environment.DIRECTORY_MOVIES), "OBS Studio");
                dir.mkdirs();
                dest = new File(dir, name);
                target = Uri.fromFile(dest);
            }
            boolean ok = false;
            try {
                ok = remux(v, a, out, dest);
            } catch (Throwable t) {
                ok = false;
            }
            try { if (out != null) out.close(); } catch (Throwable t) { }
            out = null;
            if (!ok) {
                copyRaw(v, target, dest);
            }
            if (Build.VERSION.SDK_INT >= 29) {
                try {
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.Video.Media.IS_PENDING, 0);
                    getContentResolver().update(target, cv, null, null);
                } catch (Throwable t) { }
            }
            return target.toString();
        } catch (Throwable t) {
            return target == null ? null : target.toString();
        } finally {
            try { if (out != null) out.close(); } catch (Throwable t) { }
            try { v.delete(); } catch (Throwable t) { }
            try { if (a != null) a.delete(); } catch (Throwable t) { }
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

    private void finish(String result) {
        stopForeground(true);
        stopSelf();
        stopping = false;
        busy = false;
        if (stopCb != null) {
            Cb cb = stopCb;
            stopCb = null;
            cb.ok(result);
        } else if (stopListener != null) {
            stopListener.ok(result);
        }
    }

    private synchronized void stopRecording() {
        if (stopping) return;
        stopping = true;
        final File v = vFile;
        final File a = aFile;
        final boolean hadVideo = recorder != null;
        busy = true;
        try {
            if (recorder != null && running) recorder.stop();
        } catch (Exception e) { }
        stopAudio();
        cleanup();
        running = false;
        vFile = null;
        aFile = null;
        if (!hadVideo || v == null) {
            finish(null);
            return;
        }
        final boolean useAudio = audioValid;
        new Thread(new Runnable() {
            @Override
            public void run() {
                String res = publish(v, useAudio ? a : null);
                finish(res);
            }
        }).start();
    }
}

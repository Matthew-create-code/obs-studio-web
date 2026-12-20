package com.obsstudioweb.app;

import android.Manifest;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.media.AudioManager;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.view.View;
import androidx.activity.result.ActivityResult;
import androidx.core.content.ContextCompat;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;

@CapacitorPlugin(
    name = "ScreenRecorder",
    permissions = { @Permission(alias = "mic", strings = { Manifest.permission.RECORD_AUDIO }) }
)
public class ScreenRecorderPlugin extends Plugin {

    @Override
    public void load() {
        ScreenRecordService.stopListener = new ScreenRecordService.Cb() {
            @Override
            public void ok(String uri) {
                JSObject o = new JSObject();
                o.put("uri", uri == null ? "" : uri);
                notifyListeners("stopped", o);
            }

            @Override
            public void fail(String m) { }
        };
        StreamService.events = new StreamService.Events() {
            @Override
            public void state(String s, String reason) {
                JSObject o = new JSObject();
                o.put("state", s);
                o.put("reason", reason == null ? "" : reason);
                notifyListeners("streamState", o);
            }
            @Override
            public void frame(String b64) {
                JSObject o = new JSObject();
                o.put("data", b64);
                notifyListeners("frame", o);
            }
        };
    }

    @PluginMethod
    public void start(PluginCall call) {
        if (ScreenRecordService.running) {
            call.reject("Already recording");
            return;
        }
        if (ScreenRecordService.busy) {
            call.reject("Still saving the last recording");
            return;
        }
        if (StreamService.running) {
            call.reject("Stop streaming first");
            return;
        }
        boolean wantMic = call.getBoolean("mic", true);
        if (wantMic && getPermissionState("mic") != PermissionState.GRANTED) {
            requestPermissionForAlias("mic", call, "micResult");
        } else {
            launch(call);
        }
    }

    @PermissionCallback
    private void micResult(PluginCall call) {
        launch(call);
    }

    private void launch(PluginCall call) {
        MediaProjectionManager mgr =
            (MediaProjectionManager) getContext().getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        startActivityForResult(call, mgr.createScreenCaptureIntent(), "projectionResult");
    }

    @ActivityCallback
    private void projectionResult(PluginCall call, ActivityResult result) {
        if (call == null) return;
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null) {
            call.reject("Permission denied");
            return;
        }
        final boolean mic =
            getPermissionState("mic") == PermissionState.GRANTED && call.getBoolean("mic", true);
        getBridge().saveCall(call);
        ScreenRecordService.startCb = new ScreenRecordService.Cb() {
            @Override
            public void ok(String s) {
                JSObject o = new JSObject();
                o.put("recording", true);
                call.resolve(o);
                getBridge().releaseCall(call);
            }

            @Override
            public void fail(String m) {
                call.reject(m);
                getBridge().releaseCall(call);
            }
        };
        Intent i = new Intent(getContext(), ScreenRecordService.class);
        i.setAction(ScreenRecordService.ACTION_START);
        i.putExtra("code", result.getResultCode());
        i.putExtra("data", result.getData());
        i.putExtra("mic", mic);
        i.putExtra("share", call.getBoolean("share", false));
        ContextCompat.startForegroundService(getContext(), i);
    }

    @PluginMethod
    public void stop(PluginCall call) {
        if (!ScreenRecordService.running) {
            call.reject("Not recording");
            return;
        }
        getBridge().saveCall(call);
        ScreenRecordService.stopCb = new ScreenRecordService.Cb() {
            @Override
            public void ok(String uri) {
                JSObject o = new JSObject();
                o.put("uri", uri == null ? "" : uri);
                call.resolve(o);
                getBridge().releaseCall(call);
            }

            @Override
            public void fail(String m) {
                call.reject(m);
                getBridge().releaseCall(call);
            }
        };
        Intent i = new Intent(getContext(), ScreenRecordService.class);
        i.setAction(ScreenRecordService.ACTION_STOP);
        getContext().startService(i);
    }

    @PluginMethod
    public void isRecording(PluginCall call) {
        JSObject o = new JSObject();
        o.put("recording", ScreenRecordService.running);
        call.resolve(o);
    }

    static boolean immersiveOn = false;

    static void applyImmersive(Activity a) {
        int flags = View.SYSTEM_UI_FLAG_VISIBLE;
        if (immersiveOn) {
            flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
        }
        a.getWindow().getDecorView().setSystemUiVisibility(flags);
    }

    @PluginMethod
    public void setImmersive(final PluginCall call) {
        immersiveOn = call.getBoolean("enabled", true);
        final Activity a = getActivity();
        a.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                applyImmersive(a);
                call.resolve();
            }
        });
    }

    @PluginMethod
    public void setMic(PluginCall call) {
        Double g = call.getDouble("gain", 1.0);
        double gv = g == null ? 1.0 : g.doubleValue();
        if (gv < 0) gv = 0;
        if (gv > 4) gv = 4;
        ScreenRecordService.micGain = (float) gv;
        Boolean m = call.getBoolean("muted", false);
        ScreenRecordService.micMuted = m != null && m.booleanValue();
        StreamService.refreshMic();
        call.resolve();
    }

    @PluginMethod
    public void getVolume(PluginCall call) {
        try {
            AudioManager am = (AudioManager) getContext().getSystemService(Context.AUDIO_SERVICE);
            int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            JSObject o = new JSObject();
            o.put("percent", max > 0 ? Math.round(cur * 100f / max) : 0);
            call.resolve(o);
        } catch (Exception e) {
            call.reject("Volume unavailable");
        }
    }

    @PluginMethod
    public void setVolume(PluginCall call) {
        try {
            Integer p = call.getInt("percent", 50);
            int pct = p == null ? 50 : p.intValue();
            if (pct < 0) pct = 0;
            if (pct > 100) pct = 100;
            AudioManager am = (AudioManager) getContext().getSystemService(Context.AUDIO_SERVICE);
            int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            am.setStreamVolume(AudioManager.STREAM_MUSIC, Math.round(max * pct / 100f), 0);
            call.resolve();
        } catch (Exception e) {
            call.reject("Could not change the volume");
        }
    }

    @PluginMethod
    public void listRecordings(PluginCall call) {
        JSArray arr = new JSArray();
        Cursor c = null;
        try {
            ContentResolver cr = getContext().getContentResolver();
            String[] proj = {
                MediaStore.Video.Media._ID,
                MediaStore.Video.Media.DISPLAY_NAME,
                MediaStore.Video.Media.SIZE,
                MediaStore.Video.Media.DATE_ADDED,
                MediaStore.Video.Media.DURATION
            };
            String sel;
            String[] args;
            if (Build.VERSION.SDK_INT >= 29) {
                sel = MediaStore.Video.Media.RELATIVE_PATH + " LIKE ?";
                args = new String[] { "Movies/OBS Studio%" };
            } else {
                sel = MediaStore.Video.Media.DISPLAY_NAME + " LIKE ?";
                args = new String[] { "OBS_%" };
            }
            c = cr.query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, proj, sel, args,
                MediaStore.Video.Media.DATE_ADDED + " DESC");
            int n = 0;
            while (c != null && c.moveToNext() && n < 100) {
                JSObject o = new JSObject();
                long id = c.getLong(0);
                o.put("uri", ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id).toString());
                o.put("name", c.getString(1));
                o.put("size", c.getLong(2));
                o.put("added", c.getLong(3));
                o.put("duration", c.getLong(4));
                arr.put(o);
                n++;
            }
        } catch (Exception e) {
            call.reject("Could not read recordings");
            return;
        } finally {
            if (c != null) c.close();
        }
        JSObject res = new JSObject();
        res.put("recordings", arr);
        call.resolve(res);
    }

    @PluginMethod
    public void openRecording(PluginCall call) {
        String u = call.getString("uri");
        if (u == null || u.length() == 0) {
            call.reject("No file");
            return;
        }
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(Uri.parse(u), "video/mp4");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(i);
            call.resolve();
        } catch (Exception e) {
            call.reject("No video player found");
        }
    }

    // ---------------- live streaming ----------------
    @PluginMethod
    public void startStream(PluginCall call) {
        if (ScreenRecordService.running || ScreenRecordService.busy) {
            call.reject("Stop recording first");
            return;
        }
        if (StreamService.running) {
            call.reject("Already streaming");
            return;
        }
        String url = call.getString("url");
        if (url == null || url.length() < 8) {
            call.reject("No stream address");
            return;
        }
        Boolean wantMic = call.getBoolean("mic", true);
        if (wantMic != null && wantMic.booleanValue() && getPermissionState("mic") != PermissionState.GRANTED) {
            requestPermissionForAlias("mic", call, "streamMicResult");
        } else {
            launchStream(call);
        }
    }

    @PermissionCallback
    private void streamMicResult(PluginCall call) {
        launchStream(call);
    }

    private void launchStream(PluginCall call) {
        MediaProjectionManager mgr = (MediaProjectionManager) getContext().getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        startActivityForResult(call, mgr.createScreenCaptureIntent(), "streamProjectionResult");
    }

    @ActivityCallback
    private void streamProjectionResult(PluginCall call, ActivityResult result) {
        if (call == null) return;
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null) {
            call.reject("Screen sharing was cancelled");
            return;
        }
        Boolean wantMic = call.getBoolean("mic", true);
        boolean mic = getPermissionState("mic") == PermissionState.GRANTED && wantMic != null && wantMic.booleanValue();
        String mode = call.getString("mode", "screen");
        StreamService.mode = "card".equals(mode) ? "card" : "screen";
        StreamService.card = decodeCard(call.getString("card", ""));
        StreamService.overlay = decodeCard(call.getString("overlay", ""));
        Intent i = new Intent(getContext(), StreamService.class);
        i.setAction(StreamService.ACTION_START);
        i.putExtra("code", result.getResultCode());
        i.putExtra("data", result.getData());
        i.putExtra("url", call.getString("url"));
        i.putExtra("mic", mic);
        i.putExtra("mode", StreamService.mode);
        ContextCompat.startForegroundService(getContext(), i);
        JSObject o = new JSObject();
        o.put("started", true);
        call.resolve(o);
    }

    @PluginMethod
    public void stopStream(PluginCall call) {
        Intent i = new Intent(getContext(), StreamService.class);
        i.setAction(StreamService.ACTION_STOP);
        getContext().startService(i);
        call.resolve();
    }

    @PluginMethod
    public void setStreamMode(PluginCall call) {
        String m = call.getString("mode", "screen");
        StreamService.mode = "card".equals(m) ? "card" : "screen";
        StreamService.refresh();
        call.resolve();
    }

    @PluginMethod
    public void setCard(PluginCall call) {
        StreamService.card = decodeCard(call.getString("png", ""));
        StreamService.refresh();
        call.resolve();
    }

    @PluginMethod
    public void setOverlay(PluginCall call) {
        StreamService.overlay = decodeCard(call.getString("png", ""));
        StreamService.refreshOverlay();
        call.resolve();
    }

    @PluginMethod
    public void isStreaming(PluginCall call) {
        JSObject o = new JSObject();
        o.put("streaming", StreamService.running);
        call.resolve(o);
    }

    private static android.graphics.Bitmap decodeCard(String b64) {
        if (b64 == null || b64.length() < 16) return null;
        try {
            byte[] raw = android.util.Base64.decode(b64, android.util.Base64.DEFAULT);
            return android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.length);
        } catch (Throwable t) {
            return null;
        }
    }
}

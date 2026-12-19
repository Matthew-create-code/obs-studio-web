package com.obsstudioweb.app;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.view.View;
import androidx.activity.result.ActivityResult;
import androidx.core.content.ContextCompat;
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
    }

    @PluginMethod
    public void start(PluginCall call) {
        if (ScreenRecordService.running) {
            call.reject("Already recording");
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
}

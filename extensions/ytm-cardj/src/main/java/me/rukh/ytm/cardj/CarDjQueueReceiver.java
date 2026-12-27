package me.rukh.ytm.cardj;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Process;
import android.util.Log;

import org.json.JSONObject;

import java.lang.reflect.Method;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Local IPC BroadcastReceiver injected into YouTube Music for RukhOS Car DJ.
 *
 * Supported actions:
 *  - me.rukh.ytm.ACTION_PING
 *  - me.rukh.ytm.ACTION_QUEUE_ADD (extras: video_id, optional mode="add"|"next", optional request_id)
 *
 * Security:
 *  On Android 14+ (API 34+), verifies sender via BroadcastReceiver.getSentFromPackage()/getSentFromUid()
 *  (invoked via reflection so R8 never generates root-package API-outlining helper classes).
 *  Allows RukhOS (me.rukh.corollalink) and ADB shell (uid 2000 / com.android.shell), or matching sharedSecret.
 */
public final class CarDjQueueReceiver extends BroadcastReceiver {

    public static final String ACTION_QUEUE_ADD = "me.rukh.ytm.ACTION_QUEUE_ADD";
    public static final String ACTION_PING = "me.rukh.ytm.ACTION_PING";
    public static final String ACTION_RESULT = "me.rukh.corollalink.ACTION_YTM_QUEUE_RESULT";

    public static final String DEFAULT_ALLOWED_PACKAGE = "me.rukh.corollalink";
    public static final String SHELL_PACKAGE = "com.android.shell";

    /** Patched at build time by CarDjQueuePatch if overridden via patch options. */
    private static String allowedPackage() {
        return DEFAULT_ALLOWED_PACKAGE;
    }

    /** Patched at build time by CarDjQueuePatch if overridden via patch options. */
    private static String bridgeToken() {
        return "";
    }

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;

        final String action = intent.getAction();
        final String requestId = safeString(intent.getStringExtra("request_id"));

        if (!isAuthorized(intent)) {
            String err = "Unauthorized sender";
            Log.w(CarDjBridge.TAG, err + " for action=" + action);
            String json = buildJson(false, action, "", "", requestId, err, context.getPackageName());
            setResultCode(Activity.RESULT_CANCELED);
            setResultData(json);
            return;
        }

        if (ACTION_PING.equals(action)) {
            String json = buildJson(true, "ping", "", "", requestId, null, context.getPackageName());
            Log.i(CarDjBridge.TAG, "PING -> " + json);
            setResultCode(Activity.RESULT_OK);
            setResultData(json);
            sendResultBroadcast(context, true, "ping", "", "", requestId, null, json);
            return;
        }

        if (ACTION_QUEUE_ADD.equals(action)) {
            final String videoId = safeString(intent.getStringExtra("video_id")).trim();
            final String rawMode = safeString(intent.getStringExtra("mode")).trim().toLowerCase();
            final boolean playNext = "next".equals(rawMode) || "play_next".equals(rawMode);
            final String mode = playNext ? "next" : "add";
            final Context appContext = context.getApplicationContext();
            final PendingResult pending = goAsync();

            WORKER.execute(new QueueTask(appContext, pending, videoId, playNext, mode, requestId));
        }
    }

    private static final class QueueTask implements Runnable {
        private final Context appContext;
        private final PendingResult pending;
        private final String videoId;
        private final boolean playNext;
        private final String mode;
        private final String requestId;

        QueueTask(Context appContext, PendingResult pending, String videoId, boolean playNext, String mode, String requestId) {
            this.appContext = appContext;
            this.pending = pending;
            this.videoId = videoId;
            this.playNext = playNext;
            this.mode = mode;
            this.requestId = requestId;
        }

        @Override
        public void run() {
            try {
                String error = CarDjBridge.enqueue(videoId, playNext);
                boolean ok = (error == null);
                String json = buildJson(ok, "queue_add", videoId, mode, requestId, error, appContext.getPackageName());
                Log.i(CarDjBridge.TAG, "QUEUE_ADD -> " + json);
                pending.setResultCode(ok ? Activity.RESULT_OK : Activity.RESULT_CANCELED);
                pending.setResultData(json);
                sendResultBroadcast(appContext, ok, "queue_add", videoId, mode, requestId, error, json);
            } catch (Throwable t) {
                Log.e(CarDjBridge.TAG, "Receiver worker failed", t);
                String err = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                String json = buildJson(false, "queue_add", videoId, mode, requestId, err, appContext.getPackageName());
                pending.setResultCode(Activity.RESULT_CANCELED);
                pending.setResultData(json);
                sendResultBroadcast(appContext, false, "queue_add", videoId, mode, requestId, err, json);
            } finally {
                pending.finish();
            }
        }
    }

    private boolean isAuthorized(Intent intent) {
        String expectedToken = bridgeToken();
        String token = intent.getStringExtra("token");
        if (expectedToken != null && !expectedToken.isEmpty() && expectedToken.equals(token)) {
            return true;
        }
        String allowed = allowedPackage();
        if (Build.VERSION.SDK_INT >= 34) {
            int callerUid = querySentFromUid();
            String callerPkg = querySentFromPackage();
            if (callerUid == Process.SHELL_UID || callerUid == Process.ROOT_UID) {
                return true;
            }
            if ((allowed != null && allowed.equals(callerPkg)) || SHELL_PACKAGE.equals(callerPkg)) {
                return true;
            }
            Log.w(CarDjBridge.TAG, "Rejected caller pkg=" + callerPkg + " uid=" + callerUid);
            return false;
        }
        return expectedToken == null || expectedToken.isEmpty();
    }

    private String querySentFromPackage() {
        try {
            Method m = BroadcastReceiver.class.getMethod("getSentFromPackage");
            Object res = m.invoke(this);
            return res instanceof String ? (String) res : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private int querySentFromUid() {
        try {
            Method m = BroadcastReceiver.class.getMethod("getSentFromUid");
            Object res = m.invoke(this);
            return res instanceof Integer ? (Integer) res : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    private static void sendResultBroadcast(
            Context context,
            boolean ok,
            String action,
            String videoId,
            String mode,
            String requestId,
            String error,
            String json
    ) {
        try {
            Intent reply = new Intent(ACTION_RESULT);
            reply.setPackage(allowedPackage());
            reply.putExtra("ok", ok);
            reply.putExtra("action", action);
            reply.putExtra("video_id", videoId);
            reply.putExtra("mode", mode);
            reply.putExtra("request_id", requestId);
            reply.putExtra("queue_ready", CarDjBridge.isReady());
            if (error != null) reply.putExtra("error", error);
            reply.putExtra("json", json);
            context.sendBroadcast(reply);
        } catch (Throwable t) {
            Log.d(CarDjBridge.TAG, "Callback broadcast skipped: " + t.getMessage());
        }
    }

    private static String buildJson(
            boolean ok,
            String action,
            String videoId,
            String mode,
            String requestId,
            String error,
            String pkg
    ) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("ok", ok);
            obj.put("action", action);
            obj.put("queueReady", CarDjBridge.isReady());
            obj.put("package", pkg);
            if (!videoId.isEmpty()) obj.put("videoId", videoId);
            if (!mode.isEmpty()) obj.put("mode", mode);
            if (!requestId.isEmpty()) obj.put("requestId", requestId);
            if (error != null && !error.isEmpty()) obj.put("error", error);
            return obj.toString();
        } catch (Throwable t) {
            return "{\"ok\":" + ok + "}";
        }
    }

    private static String safeString(String s) {
        return s != null ? s : "";
    }
}

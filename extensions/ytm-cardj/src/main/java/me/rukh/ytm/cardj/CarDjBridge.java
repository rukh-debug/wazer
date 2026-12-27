package me.rukh.ytm.cardj;

import android.util.Log;

import java.lang.ref.WeakReference;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Bridge into YouTube Music's MusicPlaybackQueueOperationsManager.
 *
 * The Morphe bytecode patch makes MusicPlaybackQueueOperationsManager implement [QueueAccess]
 * and calls [capture] at the end of its constructor.
 */
public final class CarDjBridge {

    public static final String TAG = "RukhCarDJ";

    /** Implemented directly by YouTube Music's MusicPlaybackQueueOperationsManager via bytecode patch. */
    public interface QueueAccess {
        void patch_carDjEnqueue(byte[] commandBytes);
        Executor patch_carDjExecutor();
    }

    private static volatile WeakReference<QueueAccess> queueRef = new WeakReference<>(null);

    private CarDjBridge() {}

    /** Injection point called at the end of MusicPlaybackQueueOperationsManager.<init>. */
    public static void capture(QueueAccess access) {
        if (access == null) return;
        queueRef = new WeakReference<>(access);
        Log.i(TAG, "Captured MusicPlaybackQueueOperationsManager (" + access.getClass().getName() + ")");
    }

    public static boolean isReady() {
        return queueRef.get() != null;
    }

    /**
     * Enqueues [videoId] into YouTube Music's live playback queue.
     *
     * @return null on success, or a human-readable error message on failure.
     */
    public static String enqueue(String videoId, boolean playNext) {
        if (!CarDjProto.isValidVideoId(videoId)) {
            return "Invalid video_id (must be 11-character YouTube ID)";
        }

        QueueAccess access = queueRef.get();
        if (access == null) {
            return "YouTube Music queue not ready yet — play a song first";
        }

        final byte[] commandBytes;
        try {
            commandBytes = CarDjProto.encodeQueueAdd(videoId, playNext);
        } catch (Throwable t) {
            Log.e(TAG, "Failed to encode QueueAddEndpoint for " + videoId, t);
            return "Encode error: " + t.getMessage();
        }

        Executor executor = access.patch_carDjExecutor();
        if (executor == null) {
            return "YouTube Music queue executor is null";
        }

        FutureTask<Void> task = new FutureTask<>(new Callable<Void>() {
            @Override
            public Void call() {
                access.patch_carDjEnqueue(commandBytes);
                return null;
            }
        });

        try {
            executor.execute(task);
            task.get(6, TimeUnit.SECONDS);
            Log.i(TAG, "Enqueued videoId=" + videoId + " mode=" + (playNext ? "next" : "add"));
            return null;
        } catch (TimeoutException e) {
            task.cancel(false);
            Log.e(TAG, "Timed out enqueuing " + videoId, e);
            return "Timed out waiting for YouTube Music queue executor";
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            Log.e(TAG, "Native enqueue threw for " + videoId, cause);
            return "Native enqueue failed: " + cause.getClass().getSimpleName() + ": " + cause.getMessage();
        } catch (Throwable t) {
            Log.e(TAG, "Unexpected enqueue error for " + videoId, t);
            return "Unexpected error: " + t.getMessage();
        }
    }
}

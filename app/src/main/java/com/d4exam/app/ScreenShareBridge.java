package com.d4exam.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.WindowManager;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * MediaProjection capture for the standalone WebView app (no Capacitor).
 * Frames are pushed to the page via MainActivity.evaluateJavascript.
 */
public final class ScreenShareBridge {
  private static final String TAG = "D4ScreenShareBridge";
  private static final int REQ_CAPTURE = 9921;
  private static final long MIN_FRAME_INTERVAL_MS = 500;

  public interface Listener {
    void onFrame(String jpegDataUrl, int w, int h, long ts);
    void onStopped();
    void onStartResult(boolean active, String error);
  }

  private final Activity activity;
  private Listener listener;

  private MediaProjectionManager projectionManager;
  private MediaProjection mediaProjection;
  private VirtualDisplay virtualDisplay;
  private ImageReader imageReader;
  private HandlerThread handlerThread;
  private Handler handler;
  private final AtomicBoolean capturing = new AtomicBoolean(false);
  private final AtomicBoolean keepAlive = new AtomicBoolean(false);
  private int screenWidth = 720;
  private int screenHeight = 1280;
  private int screenDensity = 320;
  private long lastEmitMs = 0;
  private String latestJpeg = null;
  private long latestTs = 0;
  private final Handler mainHandler = new Handler(Looper.getMainLooper());

  public ScreenShareBridge(Activity activity) {
    this.activity = activity;
  }

  public void setListener(Listener listener) {
    this.listener = listener;
  }

  public boolean isActive() {
    return capturing.get() && mediaProjection != null;
  }

  public String getLatestJpeg() {
    return latestJpeg;
  }

  public long getLatestTs() {
    return latestTs;
  }

  public void setKeepAlive(boolean hold) {
    keepAlive.set(hold);
  }

  public void start() {
    if (isActive()) {
      notifyStart(true, null);
      return;
    }
    ensureMetrics();
    projectionManager =
        (MediaProjectionManager) activity.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
    if (projectionManager == null) {
      notifyStart(false, "MediaProjection not available");
      return;
    }
    try {
      Intent intent = projectionManager.createScreenCaptureIntent();
      activity.startActivityForResult(intent, REQ_CAPTURE);
    } catch (Exception e) {
      Log.e(TAG, "start intent", e);
      notifyStart(false, e.getMessage());
    }
  }

  public boolean handleActivityResult(int requestCode, int resultCode, Intent data) {
    if (requestCode != REQ_CAPTURE) return false;
    if (resultCode != Activity.RESULT_OK || data == null) {
      notifyStart(false, "Screen share permission denied");
      return true;
    }
    try {
      // Android 10+/14: FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION must be running first
      Context appCtx = activity.getApplicationContext();
      ScreenCaptureService.resetReady();
      Intent svc = new Intent(appCtx, ScreenCaptureService.class);
      try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
          appCtx.startForegroundService(svc);
        } else {
          appCtx.startService(svc);
        }
      } catch (Exception se) {
        Log.e(TAG, "startForegroundService", se);
      }
      boolean fgsReady = false;
      try {
        fgsReady = ScreenCaptureService.READY_LATCH.await(5, java.util.concurrent.TimeUnit.SECONDS)
            && ScreenCaptureService.FOREGROUND_READY.get();
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
      }
      if (!fgsReady) {
        // One more try
        try {
          ScreenCaptureService.resetReady();
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            appCtx.startForegroundService(svc);
          } else {
            appCtx.startService(svc);
          }
          fgsReady = ScreenCaptureService.READY_LATCH.await(4, java.util.concurrent.TimeUnit.SECONDS)
              && ScreenCaptureService.FOREGROUND_READY.get();
        } catch (Exception e2) {
          Log.e(TAG, "FGS retry", e2);
        }
      }
      if (!fgsReady) {
        Log.w(TAG, "FGS not ready — attempting MediaProjection anyway (may fail on API 34+)");
      }

      if (projectionManager == null) {
        projectionManager =
            (MediaProjectionManager) activity.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
      }
      try {
        mediaProjection = projectionManager.getMediaProjection(resultCode, data);
      } catch (SecurityException se) {
        Log.e(TAG, "getMediaProjection", se);
        notifyStart(false, "Screen capture requires the monitoring notification. Allow notifications and try again.");
        return true;
      }
      if (mediaProjection == null) {
        notifyStart(false, "Could not create MediaProjection");
        return true;
      }
      mediaProjection.registerCallback(new MediaProjection.Callback() {
        @Override
        public void onStop() {
          capturing.set(false);
          releaseCapture();
          if (listener != null) {
            mainHandler.post(() -> listener.onStopped());
          }
        }
      }, mainHandler);
      startCapture();
      keepAlive.set(true);
      notifyStart(capturing.get(), capturing.get() ? null : "Capture failed to start");
    } catch (Exception e) {
      Log.e(TAG, "handleActivityResult", e);
      notifyStart(false, e.getMessage());
    }
    return true;
  }

  public void stop(boolean force) {
    if (!force && keepAlive.get()) {
      Log.w(TAG, "stop ignored — keepAlive");
      return;
    }
    keepAlive.set(false);
    capturing.set(false);
    releaseCapture();
    if (mediaProjection != null) {
      try {
        mediaProjection.stop();
      } catch (Exception ignored) {
      }
      mediaProjection = null;
    }
    try {
      activity.getApplicationContext().stopService(new Intent(activity.getApplicationContext(), ScreenCaptureService.class));
      ScreenCaptureService.FOREGROUND_READY.set(false);
    } catch (Exception ignored) {
    }
  }

  private void notifyStart(boolean active, String error) {
    if (listener != null) {
      mainHandler.post(() -> listener.onStartResult(active, error));
    }
  }

  private void ensureMetrics() {
    try {
      WindowManager wm = activity.getWindowManager();
      DisplayMetrics metrics = new DisplayMetrics();
      wm.getDefaultDisplay().getRealMetrics(metrics);
      screenWidth = Math.max(360, metrics.widthPixels);
      screenHeight = Math.max(640, metrics.heightPixels);
      // Cap resolution for performance
      int maxW = 480;
      if (screenWidth > maxW) {
        float scale = maxW / (float) screenWidth;
        screenWidth = maxW;
        screenHeight = Math.max(480, Math.round(screenHeight * scale));
      }
      // Even smaller on very low-memory devices
      try {
        Runtime rt = Runtime.getRuntime();
        long free = rt.maxMemory() - (rt.totalMemory() - rt.freeMemory());
        if (free < 48L * 1024L * 1024L) {
          screenWidth = Math.min(screenWidth, 360);
          screenHeight = Math.min(screenHeight, 640);
        }
      } catch (Exception ignored) {}
      screenDensity = metrics.densityDpi;
    } catch (Exception e) {
      Log.w(TAG, "metrics", e);
    }
  }

  private void startCapture() {
    try {
    releaseDisplayOnly();
    ensureMetrics();
    if (handlerThread == null) {
      handlerThread = new HandlerThread("d4-screen-capture");
      handlerThread.start();
      handler = new Handler(handlerThread.getLooper());
    }
    imageReader =
        ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2);
    imageReader.setOnImageAvailableListener(
        reader -> {
          Image image = null;
          try {
            image = reader.acquireLatestImage();
            if (image == null) return;
            long now = System.currentTimeMillis();
            if (now - lastEmitMs < MIN_FRAME_INTERVAL_MS) return;
            lastEmitMs = now;
            Image.Plane[] planes = image.getPlanes();
            if (planes == null || planes.length == 0) return;
            ByteBuffer buffer = planes[0].getBuffer();
            int pixelStride = planes[0].getPixelStride();
            int rowStride = planes[0].getRowStride();
            int rowPadding = rowStride - pixelStride * screenWidth;
            int bmpW = screenWidth + Math.max(0, rowPadding / Math.max(1, pixelStride));
            Bitmap bitmap = null;
            Bitmap cropped = null;
            try {
              bitmap = Bitmap.createBitmap(bmpW, screenHeight, Bitmap.Config.ARGB_8888);
              buffer.rewind();
              bitmap.copyPixelsFromBuffer(buffer);
              cropped = Bitmap.createBitmap(bitmap, 0, 0, screenWidth, screenHeight);
            } catch (OutOfMemoryError oom) {
              Log.e(TAG, "OOM frame", oom);
              if (bitmap != null) try { bitmap.recycle(); } catch (Exception ignored) {}
              return;
            }
            if (cropped != bitmap && bitmap != null) {
              try { bitmap.recycle(); } catch (Exception ignored) {}
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try {
              cropped.compress(Bitmap.CompressFormat.JPEG, 40, baos);
            } finally {
              try { cropped.recycle(); } catch (Exception ignored) {}
            }
            String b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
            String dataUrl = "data:image/jpeg;base64," + b64;
            latestJpeg = dataUrl;
            latestTs = now;
            if (listener != null) {
              final int w = screenWidth;
              final int h = screenHeight;
              mainHandler.post(() -> listener.onFrame(dataUrl, w, h, now));
            }
          } catch (Exception e) {
            Log.w(TAG, "frame", e);
          } finally {
            if (image != null) {
              try {
                image.close();
              } catch (Exception ignored) {
              }
            }
          }
        },
        handler);

    virtualDisplay =
        mediaProjection.createVirtualDisplay(
            "d4exam-share",
            screenWidth,
            screenHeight,
            screenDensity,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader.getSurface(),
            null,
            handler);
    capturing.set(virtualDisplay != null);
    } catch (Throwable e) {
      Log.e(TAG, "startCapture failed", e);
      capturing.set(false);
      releaseDisplayOnly();
    }
  }

  private void releaseDisplayOnly() {
    try {
      if (virtualDisplay != null) {
        virtualDisplay.release();
        virtualDisplay = null;
      }
    } catch (Exception ignored) {
    }
    try {
      if (imageReader != null) {
        imageReader.setOnImageAvailableListener(null, null);
        imageReader.close();
        imageReader = null;
      }
    } catch (Exception ignored) {
    }
  }

  private void releaseCapture() {
    releaseDisplayOnly();
    latestJpeg = null;
  }
}

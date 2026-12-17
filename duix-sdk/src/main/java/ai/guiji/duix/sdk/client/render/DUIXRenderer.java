package ai.guiji.duix.sdk.client.render;

import android.content.Context;
import android.opengl.GLES20;
import android.os.SystemClock;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.util.Log;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

import ai.guiji.duix.sdk.client.bean.ImageFrame;
import ai.guiji.duix.sdk.client.util.OpenGLUtil;

public final class DUIXRenderer implements DUIXTextureView.Renderer, RenderSink{

    private static final String TAG = "DUIXRenderer";

    DUIXTextureView glTextureView;
    private Context mContext;

    private int mViewWidth = 0;
    private int mViewHeight = 0;
    private int mVideoWidth = 0;
    private int mVideoHeight = 0;

    protected float[] mMvpMatrix = new float[16];           // 缩放的矩阵

    private ImageFrame pendingFrame;

    private ImageDrawer mImageDrawer;

    public interface FrameCaptureListener {
        void onCaptured(Bitmap contactSheet);
        void onError(String message);
    }

    private final ExecutorService captureWorker = Executors.newSingleThreadExecutor();
    private volatile int captureRemaining = 0;
    private volatile long lastCaptureAt = 0L;
    private volatile long captureIntervalMs = 1000L;
    private volatile FrameCaptureListener captureListener;
    private final List<Bitmap> captureThumbnails = new ArrayList<>();

    private static final int SCALE_TYPE_CROP = 0;
    private static final int SCALE_TYPE_INSIDE = 1;
    private int scaleType = SCALE_TYPE_CROP;

    public DUIXRenderer(Context context, DUIXTextureView glTextureView) {
        mContext = context;
        this.glTextureView = glTextureView;
    }

    @Override
    public void onVideoFrame(ImageFrame imageFrame) {
        pendingFrame = imageFrame;
        if (mVideoWidth != imageFrame.width || mVideoHeight != imageFrame.height) {
            mVideoWidth = imageFrame.width;
            mVideoHeight = imageFrame.height;
            tryChangeScale();
        }
        glTextureView.requestRender();
    }

    public void setScaleType(int scaleType) {
        this.scaleType = scaleType;
    }

    @Override
    public void onSurfaceCreated(GL10 gl, EGLConfig config) {
        Log.e(TAG, "onSurfaceCreated");
        mImageDrawer = new ImageDrawer();
    }

    @Override
    public void onSurfaceChanged(GL10 gl, int width, int height) {
        Log.e(TAG, "onSurfaceChanged size: " + " width: " + width + " height: " + height);
        GLES20.glViewport(0, 0, width, height);
        mViewWidth = width;
        mViewHeight = height;
        tryChangeScale();
    }

    private void tryChangeScale() {
        if (mViewWidth > 0 && mViewHeight > 0 && mVideoWidth > 0 && mVideoHeight > 0) {
            if (scaleType == SCALE_TYPE_CROP){
                mMvpMatrix = OpenGLUtil.changeMvpMatrixCrop(mViewWidth, mViewHeight, mVideoWidth, mVideoHeight);
            } else {
                mMvpMatrix = OpenGLUtil.changeMvpMatrixInside(mViewWidth, mViewHeight, mVideoWidth, mVideoHeight);
            }
        }
    }

    @Override
    public void onDrawFrame(GL10 gl) {
//        Log.e(TAG, "onDrawFrame");
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);
        GLES20.glClearColor(0, 0, 0, 0);
        // 融合，不然透明会有问题
        GLES20.glEnable(GLES20.GL_BLEND);
        // 半透明会有白色边框
//        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ZERO);
        // 使用glBlendFuncSeparate为RGB和alpha通道分别设置不同的选项：照常设置了RGB分量，但让最终的alpha分量只被源颜色向量的alpha值影响。
        GLES20.glBlendFuncSeparate(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA, GLES20.GL_ONE, GLES20.GL_ZERO);

        if (pendingFrame != null) {
            mImageDrawer.draw(pendingFrame, mMvpMatrix);
            captureFrameIfDue();
        }
    }

    /** Debug-only caller controls when this is enabled. Samples the composited avatar view. */
    public synchronized void captureContactSheet(int frameCount, long intervalMs, FrameCaptureListener listener) {
        if (captureRemaining > 0) {
            listener.onError("Önceki kare kaydı hâlâ sürüyor");
            return;
        }
        if (mViewWidth <= 0 || mViewHeight <= 0 || frameCount < 1) {
            listener.onError("Avatar görüntüsü henüz hazır değil");
            return;
        }
        synchronized (captureThumbnails) { captureThumbnails.clear(); }
        captureListener = listener;
        captureIntervalMs = Math.max(250L, intervalMs);
        captureRemaining = frameCount;
        lastCaptureAt = 0L;
    }

    private void captureFrameIfDue() {
        final long now = SystemClock.elapsedRealtime();
        if (captureRemaining <= 0 || (lastCaptureAt != 0L && now - lastCaptureAt < captureIntervalMs)) return;
        final int width = mViewWidth;
        final int height = mViewHeight;
        if (width <= 0 || height <= 0) return;
        lastCaptureAt = now;
        final boolean last;
        synchronized (this) {
            if (captureRemaining <= 0) return;
            captureRemaining--;
            last = captureRemaining == 0;
        }
        try {
            ByteBuffer pixels = ByteBuffer.allocateDirect(width * height * 4);
            GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels);
            pixels.position(0);
            final byte[] rgba = new byte[width * height * 4];
            pixels.get(rgba);
            captureWorker.execute(() -> processCapturedFrame(rgba, width, height, last));
        } catch (Exception e) {
            captureRemaining = 0;
            FrameCaptureListener listener = captureListener;
            captureListener = null;
            if (listener != null) listener.onError("Kare yakalama başarısız: " + e.getMessage());
        }
    }

    private void processCapturedFrame(byte[] rgba, int width, int height, boolean last) {
        try {
            int[] argb = new int[width * height];
            for (int y = 0; y < height; y++) {
                int sourceRow = (height - 1 - y) * width * 4;
                int targetRow = y * width;
                for (int x = 0; x < width; x++) {
                    int p = sourceRow + x * 4;
                    int red = rgba[p] & 0xff;
                    int green = rgba[p + 1] & 0xff;
                    int blue = rgba[p + 2] & 0xff;
                    int alpha = rgba[p + 3] & 0xff;
                    argb[targetRow + x] = (alpha << 24) | (red << 16) | (green << 8) | blue;
                }
            }
            Bitmap full = Bitmap.createBitmap(argb, width, height, Bitmap.Config.ARGB_8888);
            int thumbWidth = 240;
            int thumbHeight = Math.max(1, Math.round(height * (thumbWidth / (float) width)));
            Bitmap thumb = Bitmap.createScaledBitmap(full, thumbWidth, thumbHeight, true);
            full.recycle();
            synchronized (captureThumbnails) { captureThumbnails.add(thumb); }
            if (last) {
                List<Bitmap> frames;
                synchronized (captureThumbnails) {
                    frames = new ArrayList<>(captureThumbnails);
                    captureThumbnails.clear();
                }
                int columns = 4;
                int rows = (frames.size() + columns - 1) / columns;
                int tileW = 240;
                int tileH = frames.get(0).getHeight();
                Bitmap sheet = Bitmap.createBitmap(columns * tileW, rows * tileH, Bitmap.Config.ARGB_8888);
                Canvas canvas = new Canvas(sheet);
                canvas.drawColor(Color.rgb(28, 30, 34));
                Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
                for (int i = 0; i < frames.size(); i++) {
                    canvas.drawBitmap(frames.get(i), (i % columns) * tileW, (i / columns) * tileH, paint);
                    frames.get(i).recycle();
                }
                FrameCaptureListener listener = captureListener;
                captureListener = null;
                if (listener != null) listener.onCaptured(sheet); else sheet.recycle();
            }
        } catch (Exception e) {
            captureRemaining = 0;
            FrameCaptureListener listener = captureListener;
            captureListener = null;
            if (listener != null) listener.onError("Kareler birleştirilemedi: " + e.getMessage());
        }
    }

    @Override
    public void onSurfaceDestroyed(GL10 gl) {
        Log.e(TAG, "onSurfaceDestroyed");
        if (mImageDrawer != null) {
            mImageDrawer.release();
        }
    }


    public void release() {

    }

}

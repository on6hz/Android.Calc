package com.on6hz.desmoscalc;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;

/**
 * Lightweight Chrome-style pull-down-to-refresh container with zero external dependencies.
 * Only activates when the child WebView's expression list is scrolled to the very top.
 */
public class PullToRefreshLayout extends FrameLayout {

    public interface OnRefreshListener {
        void onRefresh();
    }

    private final int touchSlop;
    private final float density;
    private final float triggerDistancePx;
    private final float maxPullDistancePx;
    private final SpinnerView spinnerView;

    private OnRefreshListener onRefreshListener;
    private volatile boolean childAtTop = true;
    private boolean refreshing = false;
    private boolean dragging = false;
    private float downX;
    private float downY;
    private float currentPullPx = 0f;

    public PullToRefreshLayout(Context context) {
        super(context);
        this.density = context.getResources().getDisplayMetrics().density;
        this.touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        this.triggerDistancePx = 76f * density;
        this.maxPullDistancePx = 128f * density;
        setBackgroundColor(Color.WHITE);

        this.spinnerView = new SpinnerView(context, density);
        int size = Math.round(44f * density);
        LayoutParams lp = new LayoutParams(size, size);
        lp.gravity = android.view.Gravity.TOP | android.view.Gravity.CENTER_HORIZONTAL;
        spinnerView.setLayoutParams(lp);
        spinnerView.setVisibility(View.GONE);
        addView(spinnerView);
    }

    public void setOnRefreshListener(OnRefreshListener listener) {
        this.onRefreshListener = listener;
    }

    public void setChildAtTop(boolean atTop) {
        this.childAtTop = atTop;
    }

    @Override
    public void addView(View child, int index, android.view.ViewGroup.LayoutParams params) {
        super.addView(child, index, params);
        // Keep spinner above the WebView content
        if (spinnerView != null && child != spinnerView) {
            spinnerView.bringToFront();
        }
    }

    public void setRefreshing(boolean isRefreshing) {
        this.refreshing = isRefreshing;
        if (isRefreshing) {
            spinnerView.setVisibility(View.VISIBLE);
            spinnerView.setTranslationY(28f * density);
            spinnerView.setAlpha(1f);
            spinnerView.setSpinning(true);
            spinnerView.bringToFront();
        } else {
            dragging = false;
            currentPullPx = 0f;
            spinnerView.setSpinning(false);
            spinnerView.animate()
                    .translationY(-48f * density)
                    .alpha(0f)
                    .setDuration(180)
                    .withEndAction(() -> spinnerView.setVisibility(View.GONE))
                    .start();
        }
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent ev) {
        if (refreshing || !childAtTop) {
            return false;
        }
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = ev.getX();
                downY = ev.getY();
                dragging = false;
                currentPullPx = 0f;
                break;
            case MotionEvent.ACTION_MOVE:
                float dy = ev.getY() - downY;
                float dx = ev.getX() - downX;
                if (dy > touchSlop * 1.4f && Math.abs(dy) > Math.abs(dx) * 1.3f) {
                    dragging = true;
                    return true;
                }
                break;
            case MotionEvent.ACTION_CANCEL:
            case MotionEvent.ACTION_UP:
                dragging = false;
                break;
        }
        return false;
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        if (refreshing) {
            return true;
        }
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_MOVE:
                float rawDy = Math.max(0f, ev.getY() - downY);
                currentPullPx = Math.min(maxPullDistancePx, rawDy * 0.45f);
                updatePullVisual(currentPullPx);
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (dragging && currentPullPx >= triggerDistancePx && onRefreshListener != null) {
                    setRefreshing(true);
                    onRefreshListener.onRefresh();
                } else {
                    setRefreshing(false);
                }
                dragging = false;
                return true;
        }
        return super.onTouchEvent(ev);
    }

    private void updatePullVisual(float pullPx) {
        float progress = Math.min(1f, pullPx / triggerDistancePx);
        spinnerView.setVisibility(View.VISIBLE);
        spinnerView.bringToFront();
        spinnerView.setAlpha(Math.min(1f, progress * 1.3f));
        spinnerView.setTranslationY(pullPx - 36f * density);
        spinnerView.setPullProgress(progress);
    }

    private static final class SpinnerView extends View {
        private final Paint circlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint arcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF arcBounds = new RectF();
        private final Handler handler = new Handler(Looper.getMainLooper());
        private final float density;

        private float pullProgress = 0f;
        private float spinAngle = 0f;
        private boolean spinning = false;

        private final Runnable tickRunnable = new Runnable() {
            @Override
            public void run() {
                if (!spinning) {
                    return;
                }
                spinAngle = (spinAngle + 10f) % 360f;
                invalidate();
                handler.postDelayed(this, 16);
            }
        };

        SpinnerView(Context context, float density) {
            super(context);
            this.density = density;

            circlePaint.setColor(Color.WHITE);
            circlePaint.setStyle(Paint.Style.FILL);

            shadowPaint.setColor(0x22000000);
            shadowPaint.setStyle(Paint.Style.STROKE);
            shadowPaint.setStrokeWidth(1.2f * density);

            arcPaint.setColor(0xFF2F72DC);
            arcPaint.setStyle(Paint.Style.STROKE);
            arcPaint.setStrokeCap(Paint.Cap.ROUND);
            arcPaint.setStrokeWidth(2.6f * density);
        }

        void setPullProgress(float progress) {
            this.pullProgress = progress;
            invalidate();
        }

        void setSpinning(boolean spinning) {
            if (this.spinning == spinning) {
                return;
            }
            this.spinning = spinning;
            handler.removeCallbacks(tickRunnable);
            if (spinning) {
                handler.post(tickRunnable);
            }
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            float radius = 17f * density;
            canvas.drawCircle(cx, cy, radius, circlePaint);
            canvas.drawCircle(cx, cy, radius, shadowPaint);

            float arcRadius = 8.5f * density;
            arcBounds.set(cx - arcRadius, cy - arcRadius, cx + arcRadius, cy + arcRadius);
            if (spinning) {
                canvas.drawArc(arcBounds, spinAngle - 90f, 260f, false, arcPaint);
            } else {
                float sweep = Math.max(25f, 270f * pullProgress);
                float start = -90f + 180f * pullProgress;
                canvas.drawArc(arcBounds, start, sweep, false, arcPaint);
            }
        }
    }
}

package com.limelight.ui;

import android.content.Context;
import android.util.AttributeSet;
import android.view.SurfaceView;

/**
 * Display-only SurfaceView supporting Fit / Fill / Stretch scaling modes.
 * Derived from Moonlight/Artemis StreamView (GPL-3.0); all input/IME forwarding removed.
 */
public class StreamView extends SurfaceView {
    public enum ScaleMode {
        FIT,
        FILL,
        STRETCH
    }

    private double desiredAspectRatio = 0.0;
    private ScaleMode scaleMode = ScaleMode.FIT;

    public StreamView(Context context) {
        super(context);
    }

    public StreamView(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    public StreamView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    public StreamView(Context context, AttributeSet attrs, int defStyleAttr, int defStyleRes) {
        super(context, attrs, defStyleAttr, defStyleRes);
    }

    public void setDesiredAspectRatio(double aspectRatio) {
        if (this.desiredAspectRatio != aspectRatio) {
            this.desiredAspectRatio = aspectRatio;
            requestLayout();
        }
    }

    public void setScaleMode(ScaleMode mode) {
        if (mode != null && this.scaleMode != mode) {
            this.scaleMode = mode;
            requestLayout();
        }
    }

    public ScaleMode getScaleMode() {
        return scaleMode;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        if (desiredAspectRatio <= 0.0 || scaleMode == ScaleMode.STRETCH) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
            return;
        }

        int widthSize = MeasureSpec.getSize(widthMeasureSpec);
        int heightSize = MeasureSpec.getSize(heightMeasureSpec);

        if (widthSize <= 0 || heightSize <= 0) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
            return;
        }

        int measuredWidth;
        int measuredHeight;
        if (scaleMode == ScaleMode.FILL) {
            if (widthSize < heightSize * desiredAspectRatio) {
                measuredHeight = heightSize;
                measuredWidth = (int) Math.round(heightSize * desiredAspectRatio);
            } else {
                measuredWidth = widthSize;
                measuredHeight = (int) Math.round(widthSize / desiredAspectRatio);
            }
        } else {
            // FIT
            if (widthSize > heightSize * desiredAspectRatio) {
                measuredHeight = heightSize;
                measuredWidth = (int) Math.round(measuredHeight * desiredAspectRatio);
            } else {
                measuredWidth = widthSize;
                measuredHeight = (int) Math.round(measuredWidth / desiredAspectRatio);
            }
        }

        setMeasuredDimension(measuredWidth, measuredHeight);
    }
}

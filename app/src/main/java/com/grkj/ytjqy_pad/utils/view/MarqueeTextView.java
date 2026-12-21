package com.grkj.ytjqy_pad.utils.view;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.AttributeSet;
import android.view.View;

/**
 * 字体横向滚动提示组件（跑马灯）
 */
public class MarqueeTextView extends View {

    private Paint mPaint;
    private String mText = "";
    private float mTextSize = 40f;              // 单位 px
    private int mTextColor = Color.RED;        // 默认警告红
    private float mSpeed = 100f;               // 滚动速度 px/s
    private float mGap = 150f;                  // 两段文字间距 px

    private float mOffsetX = 0f;               // 当前滚动偏移
    private float mTextWidth = 0f;             // 文字宽度缓存
    private boolean mRunning = false;
    private long mLastFrameTime = 0L;

    public MarqueeTextView(Context context) {
        this(context, null);
    }

    public MarqueeTextView(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public MarqueeTextView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        mPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        mPaint.setColor(mTextColor);
        mPaint.setTextSize(mTextSize);
        mPaint.setDither(true);
    }

    // ---------- 对外 API ----------

    public void setText(String text) {
        mText = (text == null) ? "" : text;
        mOffsetX = 0f;
        mTextWidth = mPaint.measureText(mText);
        requestLayout();
        updateScrollState();
        invalidate();
    }

    public void setTextColor(int color) {
        mTextColor = color;
        mPaint.setColor(color);
        invalidate();
    }

    public void setTextSize(float sizePx) {
        mTextSize = sizePx;
        mPaint.setTextSize(sizePx);
        mTextWidth = mPaint.measureText(mText);
        requestLayout();
        updateScrollState();
        invalidate();
    }

    public void setSpeed(float speedPxPerSec) {
        mSpeed = Math.max(1f, speedPxPerSec);
    }

    public void setGap(float gapPx) {
        mGap = Math.max(0f, gapPx);
    }

    // ---------- 测量 ----------

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = resolveSize(getSuggestedMinimumWidth(), widthMeasureSpec);

        Paint.FontMetrics fm = mPaint.getFontMetrics();
        int textHeight = (int) Math.ceil(fm.descent - fm.ascent);
        int desiredHeight = textHeight + getPaddingTop() + getPaddingBottom();

        int heightMode = MeasureSpec.getMode(heightMeasureSpec);
        int heightSize = MeasureSpec.getSize(heightMeasureSpec);
        int height;
        if (heightMode == MeasureSpec.EXACTLY) {
            height = heightSize;
        } else if (heightMode == MeasureSpec.AT_MOST) {
            height = Math.min(desiredHeight, heightSize);
        } else {
            height = desiredHeight;
        }
        setMeasuredDimension(width, height);
    }

    // ---------- 绘制 ----------

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (TextUtils.isEmpty(mText)) return;

        int width = getWidth();
        int height = getHeight();
        float availableWidth = width - getPaddingLeft() - getPaddingRight();
        if (availableWidth <= 0) return;

        if (mTextWidth <= 0f) {
            mTextWidth = mPaint.measureText(mText);
        }

        Paint.FontMetrics fm = mPaint.getFontMetrics();
        float contentHeight = height - getPaddingTop() - getPaddingBottom();
        float baseline = getPaddingTop()
                + (contentHeight - (fm.descent - fm.ascent)) / 2f
                - fm.ascent;

        canvas.save();
        canvas.clipRect(getPaddingLeft(), getPaddingTop(),
                width - getPaddingRight(), height - getPaddingBottom());

        if (mTextWidth <= availableWidth) {
            // 不滚动，居中静止
            float startX = getPaddingLeft() + (availableWidth - mTextWidth) / 2f;
            canvas.drawText(mText, startX, baseline, mPaint);
        } else {
            // 滚动：绘制两段，实现无缝循环
            float startX = getPaddingLeft() - mOffsetX;
            canvas.drawText(mText, startX, baseline, mPaint);

            float secondX = startX + mTextWidth + mGap;
            if (secondX < width - getPaddingRight()) {
                canvas.drawText(mText, secondX, baseline, mPaint);
            }
        }

        canvas.restore();
    }

    // ---------- 滚动逻辑 ----------

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        updateScrollState();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        updateScrollState();
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        stopScroll();
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (visibility == VISIBLE) {
            updateScrollState();
        } else {
            stopScroll();
        }
    }

    private void updateScrollState() {
        if (TextUtils.isEmpty(mText)) {
            stopScroll();
            return;
        }
        float availableWidth = getWidth() - getPaddingLeft() - getPaddingRight();
        if (availableWidth <= 0) return;

        if (mTextWidth > availableWidth) {
            startScroll();
        } else {
            stopScroll();
            mOffsetX = 0f;
            invalidate();
        }
    }

    private void startScroll() {
        if (mRunning) return;
        mRunning = true;
        mLastFrameTime = 0L;
        postOnAnimation(mRunnable);
    }

    private void stopScroll() {
        mRunning = false;
        mLastFrameTime = 0L;
        removeCallbacks(mRunnable);
    }

    private final Runnable mRunnable = new Runnable() {
        @Override
        public void run() {
            if (!mRunning) return;

            long now = SystemClock.uptimeMillis();
            if (mLastFrameTime == 0L) mLastFrameTime = now;
            float dt = (now - mLastFrameTime) / 1000f;
            mLastFrameTime = now;

            mOffsetX += mSpeed * dt;

            float cycle = mTextWidth + mGap;
            if (cycle > 0f && mOffsetX >= cycle) {
                mOffsetX -= cycle;
            }

            invalidate();
            postOnAnimation(this);
        }
    };
}

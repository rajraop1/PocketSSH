package com.pocketssh.app.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.Looper;
import android.text.TextPaint;
import android.text.format.Formatter;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.View;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import com.pocketssh.app.R;
import com.pocketssh.app.monitor.MonitorSnapshot;

import java.text.NumberFormat;
import java.util.Arrays;
import java.util.Locale;

/**
 * A compact, non-interactive graph of received and sent throughput over the last 60 samples.
 *
 * <p>The expected sampling interval is one second. Received traffic uses the app's blue series
 * color and sent traffic uses its orange series color. Partial histories are right-aligned so that
 * their newest point always represents now.</p>
 */
public final class ThroughputGraphView extends View {
    public static final int HISTORY_SECONDS = 60;

    private static final int HORIZONTAL_DIVISIONS = 6;
    private static final int VERTICAL_DIVISIONS = 4;
    private static final long[] AXIS_UNIT_FACTORS = {
            1L,
            1_000L,
            1_000_000L,
            1_000_000_000L,
            1_000_000_000_000L,
            1_000_000_000_000_000L,
            1_000_000_000_000_000_000L
    };
    private static final String[] AXIS_UNIT_LABELS = {
            "B/s", "kB/s", "MB/s", "GB/s", "TB/s", "PB/s", "EB/s"
    };

    private final Object samplesLock = new Object();
    private final long[] receivedHistory = new long[HISTORY_SECONDS];
    private final long[] sentHistory = new long[HISTORY_SECONDS];

    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint receivedLinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint receivedFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sentLinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sentFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint axisTextPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Path receivedPath = new Path();
    private final Path sentPath = new Path();
    private final Path fillPath = new Path();
    private final RectF plotBounds = new RectF();

    private int nextSampleIndex;
    private int sampleCount;
    private long latestReceivedBytesPerSecond;
    private long latestSentBytesPerSecond;
    private CharSequence accessibilityLabel;

    private float density;
    public ThroughputGraphView(Context context) {
        this(context, null);
    }

    public ThroughputGraphView(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public ThroughputGraphView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        initialisePaints();
    }

    /** Adds one second of traffic data to the rolling history. */
    public void addSample(long receivedBytesPerSecond, long sentBytesPerSecond) {
        if (receivedBytesPerSecond < 0L || sentBytesPerSecond < 0L) {
            throw new IllegalArgumentException("Throughput values must not be negative");
        }

        synchronized (samplesLock) {
            receivedHistory[nextSampleIndex] = receivedBytesPerSecond;
            sentHistory[nextSampleIndex] = sentBytesPerSecond;
            nextSampleIndex = (nextSampleIndex + 1) % HISTORY_SECONDS;
            sampleCount = Math.min(sampleCount + 1, HISTORY_SECONDS);
            latestReceivedBytesPerSecond = receivedBytesPerSecond;
            latestSentBytesPerSecond = sentBytesPerSecond;
        }
        requestRedraw();
    }

    /** Adds the throughput portion of a monitor snapshot to the rolling history. */
    public void addSnapshot(MonitorSnapshot snapshot) {
        if (snapshot == null) {
            throw new NullPointerException("snapshot");
        }
        addSample(snapshot.getReceivedBytesPerSecond(), snapshot.getSentBytesPerSecond());
    }

    /** Replaces the graph history with the history carried by a monitor snapshot. */
    public void setSnapshot(MonitorSnapshot snapshot) {
        if (snapshot == null) {
            throw new NullPointerException("snapshot");
        }
        long[] received = snapshot.getReceivedHistoryBytesPerSecond();
        long[] sent = snapshot.getSentHistoryBytesPerSecond();
        if (received.length == 0) {
            setHistory(
                    new long[] {snapshot.getReceivedBytesPerSecond()},
                    new long[] {snapshot.getSentBytesPerSecond()});
        } else {
            setHistory(received, sent);
        }
    }

    /**
     * Replaces the current history. Arrays are ordered oldest to newest; at most the newest 60
     * entries are retained.
     */
    public void setHistory(long[] receivedBytesPerSecond, long[] sentBytesPerSecond) {
        if (receivedBytesPerSecond == null || sentBytesPerSecond == null) {
            throw new NullPointerException("History arrays must not be null");
        }
        if (receivedBytesPerSecond.length != sentBytesPerSecond.length) {
            throw new IllegalArgumentException("Receive and send histories must have equal length");
        }

        int retainedCount = Math.min(receivedBytesPerSecond.length, HISTORY_SECONDS);
        int sourceOffset = receivedBytesPerSecond.length - retainedCount;
        long[] receivedCopy = Arrays.copyOfRange(
                receivedBytesPerSecond, sourceOffset, receivedBytesPerSecond.length);
        long[] sentCopy = Arrays.copyOfRange(
                sentBytesPerSecond, sourceOffset, sentBytesPerSecond.length);
        for (int index = 0; index < retainedCount; index++) {
            if (receivedCopy[index] < 0L || sentCopy[index] < 0L) {
                throw new IllegalArgumentException("History values must not be negative");
            }
        }

        synchronized (samplesLock) {
            Arrays.fill(receivedHistory, 0L);
            Arrays.fill(sentHistory, 0L);
            if (retainedCount > 0) {
                System.arraycopy(
                        receivedCopy,
                        0,
                        receivedHistory,
                        0,
                        retainedCount);
                System.arraycopy(
                        sentCopy,
                        0,
                        sentHistory,
                        0,
                        retainedCount);
                latestReceivedBytesPerSecond = receivedHistory[retainedCount - 1];
                latestSentBytesPerSecond = sentHistory[retainedCount - 1];
            } else {
                latestReceivedBytesPerSecond = 0L;
                latestSentBytesPerSecond = 0L;
            }
            sampleCount = retainedCount;
            nextSampleIndex = retainedCount % HISTORY_SECONDS;
        }
        requestRedraw();
    }

    public void clearHistory() {
        synchronized (samplesLock) {
            Arrays.fill(receivedHistory, 0L);
            Arrays.fill(sentHistory, 0L);
            nextSampleIndex = 0;
            sampleCount = 0;
            latestReceivedBytesPerSecond = 0L;
            latestSentBytesPerSecond = 0L;
        }
        requestRedraw();
    }

    /**
     * Sets an optional short label to lead the generated TalkBack summary, for example
     * "SSH network traffic". A normal View content description, when set, takes precedence.
     */
    public void setAccessibilityLabel(CharSequence label) {
        accessibilityLabel = label == null ? null : label.toString();
        notifyAccessibilityDescriptionChanged();
    }

    public int getSampleCount() {
        synchronized (samplesLock) {
            return sampleCount;
        }
    }

    public long getLatestReceivedBytesPerSecond() {
        synchronized (samplesLock) {
            return latestReceivedBytesPerSecond;
        }
    }

    public long getLatestSentBytesPerSecond() {
        synchronized (samplesLock) {
            return latestSentBytesPerSecond;
        }
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int desiredWidth = Math.round(320f * density) + getPaddingLeft() + getPaddingRight();
        int desiredHeight = Math.round(180f * density) + getPaddingTop() + getPaddingBottom();
        setMeasuredDimension(
                resolveSizeAndState(desiredWidth, widthMeasureSpec, 0),
                resolveSizeAndState(desiredHeight, heightMeasureSpec, 0));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);

        float contentLeft = getPaddingLeft();
        float contentTop = getPaddingTop();
        float contentRight = getWidth() - getPaddingRight();
        float contentBottom = getHeight() - getPaddingBottom();
        if (contentRight <= contentLeft || contentBottom <= contentTop) {
            return;
        }

        long[] receivedSamples;
        long[] sentSamples;
        synchronized (samplesLock) {
            receivedSamples = copyChronological(receivedHistory);
            sentSamples = copyChronological(sentHistory);
        }

        long largestValue = findLargestValue(receivedSamples, sentSamples);
        long scaleMaximum = chooseReadableScale(largestValue);
        int axisUnitIndex = chooseAxisUnitIndex(scaleMaximum);
        String axisUnitLabel = AXIS_UNIT_LABELS[axisUnitIndex];
        String[] yAxisLabels = buildYAxisLabels(scaleMaximum, axisUnitIndex);

        Paint.FontMetrics metrics = axisTextPaint.getFontMetrics();
        float labelHeight = metrics.descent - metrics.ascent;
        float yAxisGap = 5f * density;
        float unitGap = 2f * density;
        float timeAxisGap = 6f * density;
        float widestYAxisLabel = 0f;
        for (String label : yAxisLabels) {
            widestYAxisLabel = Math.max(widestYAxisLabel, axisTextPaint.measureText(label));
        }
        plotBounds.set(
                contentLeft,
                contentTop + labelHeight + unitGap + labelHeight / 2f,
                contentRight - widestYAxisLabel - yAxisGap,
                contentBottom - labelHeight * 1.5f - timeAxisGap);
        if (plotBounds.width() <= 0f || plotBounds.height() <= 0f) {
            return;
        }

        drawGrid(canvas);
        drawAxisLabels(
                canvas,
                yAxisLabels,
                axisUnitLabel,
                contentTop,
                contentRight,
                contentBottom,
                labelHeight);
        drawSeries(canvas, receivedSamples, receivedPath, receivedFillPaint, receivedLinePaint,
                scaleMaximum);
        drawSeries(canvas, sentSamples, sentPath, sentFillPaint, sentLinePaint, scaleMaximum);
    }

    @Override
    public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        info.setClassName(ThroughputGraphView.class.getName());
        if (getContentDescription() == null) {
            info.setContentDescription(buildAccessibilityDescription());
        }
    }

    private void initialisePaints() {
        density = getResources().getDisplayMetrics().density;

        int gridColor = getContext().getColor(R.color.line);
        int textColor = getContext().getColor(R.color.text_secondary);
        int receivedColor = getContext().getColor(R.color.receive);
        int sentColor = getContext().getColor(R.color.send);

        gridPaint.setColor(gridColor);
        gridPaint.setStrokeWidth(Math.max(1f, density));
        gridPaint.setStyle(Paint.Style.STROKE);

        configureLinePaint(receivedLinePaint, receivedColor);
        configureLinePaint(sentLinePaint, sentColor);
        configureFillPaint(receivedFillPaint, receivedColor);
        configureFillPaint(sentFillPaint, sentColor);

        axisTextPaint.setColor(textColor);
        axisTextPaint.setTextSize(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP,
                UiTypeScale.GRAPH_AXIS,
                getResources().getDisplayMetrics()));
        axisTextPaint.setTypeface(android.graphics.Typeface.create(
                android.graphics.Typeface.DEFAULT, android.graphics.Typeface.NORMAL));

        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
    }

    private void configureLinePaint(Paint paint, int color) {
        paint.setColor(color);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(2f * density);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
    }

    private static void configureFillPaint(Paint paint, int color) {
        paint.setColor(Color.argb(35, Color.red(color), Color.green(color), Color.blue(color)));
        paint.setStyle(Paint.Style.FILL);
    }

    private long[] copyChronological(long[] ringBuffer) {
        long[] result = new long[sampleCount];
        int oldestIndex = sampleCount == HISTORY_SECONDS ? nextSampleIndex : 0;
        for (int position = 0; position < sampleCount; position++) {
            result[position] = ringBuffer[(oldestIndex + position) % HISTORY_SECONDS];
        }
        return result;
    }

    private void drawGrid(Canvas canvas) {
        for (int division = 0; division <= VERTICAL_DIVISIONS; division++) {
            float y = plotBounds.top
                    + (plotBounds.height() * division / (float) VERTICAL_DIVISIONS);
            canvas.drawLine(plotBounds.left, y, plotBounds.right, y, gridPaint);
        }
        for (int division = 0; division <= HORIZONTAL_DIVISIONS; division++) {
            float x = plotBounds.left
                    + (plotBounds.width() * division / (float) HORIZONTAL_DIVISIONS);
            canvas.drawLine(x, plotBounds.top, x, plotBounds.bottom, gridPaint);
        }
    }

    private void drawAxisLabels(
            Canvas canvas,
            String[] yAxisLabels,
            String axisUnitLabel,
            float contentTop,
            float contentRight,
            float contentBottom,
            float labelHeight) {
        Paint.FontMetrics metrics = axisTextPaint.getFontMetrics();
        float centeredBaselineOffset = (metrics.ascent + metrics.descent) / 2f;
        float tickLength = 4f * density;
        canvas.drawText(
                axisUnitLabel,
                contentRight - axisTextPaint.measureText(axisUnitLabel),
                contentTop - metrics.ascent,
                axisTextPaint);
        boolean showEveryLabel = plotBounds.height() / VERTICAL_DIVISIONS
                >= labelHeight + 2f * density;
        for (int division = 0; division <= VERTICAL_DIVISIONS; division++) {
            if (!showEveryLabel && division % 2 != 0) {
                continue;
            }
            float y = plotBounds.top
                    + plotBounds.height() * division / (float) VERTICAL_DIVISIONS;
            String label = yAxisLabels[division];
            float baseline = y - centeredBaselineOffset;
            canvas.drawText(
                    label,
                    contentRight - axisTextPaint.measureText(label),
                    baseline,
                    axisTextPaint);
            canvas.drawLine(
                    plotBounds.right,
                    y,
                    plotBounds.right + tickLength,
                    y,
                    gridPaint);
        }

        float bottomBaseline = contentBottom - metrics.descent;
        canvas.drawText("−60 s", plotBounds.left, bottomBaseline, axisTextPaint);
        String nowLabel = "0 s";
        canvas.drawText(
                nowLabel,
                plotBounds.right - axisTextPaint.measureText(nowLabel),
                bottomBaseline,
                axisTextPaint);
    }

    private void drawSeries(
            Canvas canvas,
            long[] samples,
            Path linePath,
            Paint areaPaint,
            Paint linePaint,
            long scaleMaximum) {
        if (samples.length == 0) {
            return;
        }

        linePath.reset();
        int emptySlots = HISTORY_SECONDS - samples.length;
        float firstX = plotBounds.left
                + plotBounds.width() * emptySlots / (float) (HISTORY_SECONDS - 1);
        float lastX = firstX;
        for (int index = 0; index < samples.length; index++) {
            int slot = emptySlots + index;
            float x = plotBounds.left
                    + plotBounds.width() * slot / (float) (HISTORY_SECONDS - 1);
            double ratio = Math.min(1d, samples[index] / (double) scaleMaximum);
            float y = plotBounds.bottom - (float) (plotBounds.height() * ratio);
            if (index == 0) {
                linePath.moveTo(x, y);
            } else {
                linePath.lineTo(x, y);
            }
            lastX = x;
        }

        fillPath.set(linePath);
        fillPath.lineTo(lastX, plotBounds.bottom);
        fillPath.lineTo(firstX, plotBounds.bottom);
        fillPath.close();

        int saveCount = canvas.save();
        canvas.clipRect(plotBounds);
        canvas.drawPath(fillPath, areaPaint);
        canvas.drawPath(linePath, linePaint);
        canvas.restoreToCount(saveCount);
    }

    private String buildAccessibilityDescription() {
        long received;
        long sent;
        long largest;
        int points;
        synchronized (samplesLock) {
            received = latestReceivedBytesPerSecond;
            sent = latestSentBytesPerSecond;
            points = sampleCount;
            largest = findLargestValue(receivedHistory, sentHistory);
        }

        String summary = String.format(
                Locale.getDefault(),
                "Network throughput graph, received %s, sent %s, axis zero to %s, "
                        + "%d of %d seconds shown",
                formatRate(received),
                formatRate(sent),
                formatRate(chooseReadableScale(largest)),
                points,
                HISTORY_SECONDS);
        if (accessibilityLabel == null || accessibilityLabel.length() == 0) {
            return summary;
        }
        return accessibilityLabel + ". " + summary;
    }

    private String formatRate(long bytesPerSecond) {
        return Formatter.formatShortFileSize(getContext(), bytesPerSecond) + "/s";
    }

    private String[] buildYAxisLabels(long scaleMaximum, int unitIndex) {
        double unitFactor = AXIS_UNIT_FACTORS[unitIndex];
        NumberFormat numberFormat = NumberFormat.getNumberInstance(Locale.getDefault());
        numberFormat.setGroupingUsed(false);
        numberFormat.setMinimumFractionDigits(0);
        numberFormat.setMaximumFractionDigits(2);

        String[] labels = new String[VERTICAL_DIVISIONS + 1];
        for (int division = 0; division <= VERTICAL_DIVISIONS; division++) {
            long tickValue = axisTickValue(scaleMaximum, division);
            labels[division] = numberFormat.format(tickValue / unitFactor);
        }
        return labels;
    }

    private void requestRedraw() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            invalidate();
        } else {
            postInvalidateOnAnimation();
        }
    }

    private void notifyAccessibilityDescriptionChanged() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
        } else {
            post(() -> sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED));
        }
    }

    private static long findLargestValue(long[] received, long[] sent) {
        long result = 0L;
        for (long value : received) {
            result = Math.max(result, value);
        }
        for (long value : sent) {
            result = Math.max(result, value);
        }
        return result;
    }

    /** Returns a ceiling in the familiar 1, 2, 5, 10 sequence, with a 1 KiB/s floor. */
    static long chooseReadableScale(long largestValue) {
        long required = Math.max(1_024L, largestValue);
        long magnitude = 1L;
        while (magnitude <= required / 10L && magnitude <= Long.MAX_VALUE / 10L) {
            magnitude *= 10L;
        }

        long[] multipliers = {1L, 2L, 5L, 10L};
        for (long multiplier : multipliers) {
            if (magnitude > Long.MAX_VALUE / multiplier) {
                return Long.MAX_VALUE;
            }
            long candidate = magnitude * multiplier;
            if (candidate >= required) {
                return candidate;
            }
        }
        return Long.MAX_VALUE;
    }

    /** Returns the value for one of the five top-to-bottom Y-axis grid lines. */
    static long axisTickValue(long scaleMaximum, int divisionFromTop) {
        if (scaleMaximum < 0L) {
            throw new IllegalArgumentException("scaleMaximum must not be negative");
        }
        if (divisionFromTop < 0 || divisionFromTop > VERTICAL_DIVISIONS) {
            throw new IllegalArgumentException("divisionFromTop is outside the graph");
        }
        int intervalsAboveBottom = VERTICAL_DIVISIONS - divisionFromTop;
        long quotient = scaleMaximum / VERTICAL_DIVISIONS;
        long remainder = scaleMaximum % VERTICAL_DIVISIONS;
        return quotient * intervalsAboveBottom
                + remainder * intervalsAboveBottom / VERTICAL_DIVISIONS;
    }

    static int chooseAxisUnitIndex(long scaleMaximum) {
        int result = 0;
        while (result < AXIS_UNIT_FACTORS.length - 1
                && scaleMaximum >= AXIS_UNIT_FACTORS[result + 1]) {
            result++;
        }
        return result;
    }
}

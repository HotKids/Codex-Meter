package me.pipi.codexmeter;

import dev.bennett.codexmeter.UsagePace;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.LinearInterpolator;
import androidx.appcompat.content.res.AppCompatResources;

/** Animated percentage fill used by the Figma usage-counter cards. */
public final class UsageWaveView extends View {
    private static final long NORMAL_WAVE_DURATION_MS = 2400L;
    private static final long WARNING_WAVE_DURATION_MS = 950L;
    private static final String FONT_FAMILY = "sec";

    // Wave edge shape: segment count, horizontal swing, and the phase span top-to-bottom.
    private static final int NORMAL_WAVE_STEPS = 28;
    private static final int WARNING_WAVE_STEPS = 36;
    private static final float NORMAL_AMPLITUDE_DP = 8f;
    private static final float WARNING_AMPLITUDE_DP = 10f;
    private static final double NORMAL_WAVE_SPAN = Math.PI * 2;
    private static final double WARNING_WAVE_SPAN = Math.PI * 4;

    // Text and icon placement, in dp from the view's top/left (or right edge for the icon).
    private static final float TEXT_START_DP = Ui.CARD_HORIZONTAL_PADDING_DP;
    private static final float TITLE_BASELINE_DP = 34f;
    private static final float RESET_TOP_BASELINE_DP = 67f;
    private static final float BOTTOM_LINE_BASELINE_DP = 87f;
    private static final float RESET_WITH_ESTIMATE_BASELINE_DP = 60f;
    private static final float ESTIMATE_BASELINE_DP = 82f;
    private static final float DETAIL_SIZE_DP = 13.5f;
    private static final float COLUMN_GAP_DP = 8f;
    private static final float RIGHT_COLUMN_CENTER_FROM_END_DP = 48f;
    private static final float ICON_SIZE_DP = 36f;
    private static final float ICON_TOP_DP = 13f;
    private static final float PERCENT_BASELINE_DP = 85f;

    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint titlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint resetPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pacePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint percentPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path fillPath = new Path();
    private ValueAnimator animator;
    private Drawable icon;
    private String title = "";
    private String resetTop = "";
    private String resetBottom = "";
    private String pace = "";
    private int percent;
    private String percentText = "";
    private int onTrack;
    private int onFill;
    private boolean warning;
    private float phase;
    private float phaseOffset;

    public UsageWaveView(Context context) {
        this(context, null);
    }

    public UsageWaveView(Context context, AttributeSet attrs) {
        super(context, attrs);
        titlePaint.setTypeface(Typeface.create(FONT_FAMILY, Typeface.BOLD));
        resetPaint.setTypeface(Typeface.create(FONT_FAMILY, Typeface.NORMAL));
        pacePaint.setTypeface(Typeface.create(resetPaint.getTypeface(), 500, false));
        percentPaint.setTypeface(Typeface.create(FONT_FAMILY, Typeface.BOLD));
        percentPaint.setTextAlign(Paint.Align.CENTER);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
    }

    /**
     * @param reset full reset sentence, e.g. "Resets in 2h 50m"; spoken and, when there is no
     *     {@code countdown}, drawn as is
     * @param countdown time left until the reset, e.g. "2h 50m", or "" when there is none
     * @param paceAssessment usage-life estimate and accelerated-usage warning for the window
     * @param remainingPercent remaining quota, or -1 while waiting for a new period
     */
    public void setUsage(String label, String reset, String countdown,
            UsagePace.Assessment paceAssessment, int remainingPercent, int iconRes,
            boolean invertedWave) {
        Context context = getContext();
        title = label;
        percent = Math.max(-1, Math.min(100, remainingPercent));
        percentText = percent < 0 ? UsageCardFormat.MISSING : percent + "%";
        pace = UsageFormat.estimatedExhaustion(context, paceAssessment);
        warning = paceAssessment != null && paceAssessment.accelerated;
        boolean dark = Ui.isDark(context);
        trackPaint.setColor(warning ? Ui.warningTrack(context, dark) : Ui.cardColor(context, dark));
        fillPaint.setColor(warning ? Ui.warning(dark) : Ui.desaturatedAccent(context, dark));
        onTrack = readableOn(trackPaint.getColor());
        onFill = readableOn(fillPaint.getColor());
        if (animator != null) {
            animator.setDuration(waveDurationMillis());
        }
        phaseOffset = invertedWave ? (float) Math.PI : 0f;
        splitResetText(reset, countdown);
        sizeLabels(getWidth());
        icon = AppCompatResources.getDrawable(context, iconRes);
        if (icon != null) icon = icon.mutate();
        setContentDescription(accessibilityDescription(label, reset,
                UsageFormat.estimatedRemainingSpoken(context, paceAssessment)));
        invalidate();
    }

    /** The reset heading yields its line to the countdown when an estimate is available. */
    private void splitResetText(String reset, String countdown) {
        if (pace.isEmpty() && countdown != null && !countdown.isEmpty()) {
            resetTop = getContext().getString(R.string.dashboard_wave_resets_in);
            resetBottom = getContext().getString(R.string.dashboard_resets_relative, countdown);
        } else {
            resetTop = reset == null ? "" : reset;
            resetBottom = "";
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        sizeLabels(w);
    }

    private void sizeLabels(int width) {
        float density = getResources().getDisplayMetrics().density;
        titlePaint.setTextSize(20f * density);
        percentPaint.setTextSize(22f * density);
        float size = DETAIL_SIZE_DP * density;
        resetPaint.setTextSize(size);
        pacePaint.setTextSize(size);
        float available = width - (TEXT_START_DP + RIGHT_COLUMN_CENTER_FROM_END_DP
                + COLUMN_GAP_DP) * density - percentPaint.measureText(percentText) / 2f;
        float longest = Math.max(resetPaint.measureText(resetTop),
                Math.max(resetPaint.measureText(resetBottom), pacePaint.measureText(pace)));
        if (available > 0 && longest > available) {
            resetPaint.setTextSize(size * available / longest);
            pacePaint.setTextSize(resetPaint.getTextSize());
        }
    }

    private String accessibilityDescription(String label, String reset, String spokenPace) {
        Context context = getContext();
        if (percent < 0) return context.getString(R.string.dashboard_sentence_join, label, reset);
        String description = context.getString(R.string.dashboard_wave_description, label,
                percent, reset == null ? "" : reset);
        if (!spokenPace.isEmpty()) {
            description = context.getString(R.string.dashboard_sentence_join, description,
                    spokenPace);
        }
        if (warning) {
            description = context.getString(R.string.dashboard_sentence_join, description,
                    context.getString(R.string.dashboard_wave_accelerated));
        }
        return description;
    }

    private long waveDurationMillis() {
        return warning ? WARNING_WAVE_DURATION_MS : NORMAL_WAVE_DURATION_MS;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        animator = ValueAnimator.ofFloat(0f, (float) (Math.PI * 2));
        animator.setDuration(waveDurationMillis());
        animator.setRepeatCount(ValueAnimator.INFINITE);
        animator.setInterpolator(new LinearInterpolator());
        animator.addUpdateListener(animation -> {
            phase = (Float) animation.getAnimatedValue();
            invalidate();
        });
        if (ValueAnimator.areAnimatorsEnabled()) {
            animator.start();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        if (animator != null) {
            animator.cancel();
            animator = null;
        }
        super.onDetachedFromWindow();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float density = getResources().getDisplayMetrics().density;
        if (warning) {
            canvas.drawRect(0f, 0f, getWidth(), getHeight(), trackPaint);
        }
        if (percent > 0) drawWaveFill(canvas, density);
        if (percent <= 0 || percent == 100 || onFill == onTrack) {
            drawContent(canvas, density, percent > 0 ? onFill : onTrack);
            return;
        }
        // Clip both passes to the moving edge, including when it crosses a glyph.
        int save = canvas.save();
        canvas.clipPath(fillPath);
        drawContent(canvas, density, onFill);
        canvas.restoreToCount(save);
        save = canvas.save();
        canvas.clipOutPath(fillPath);
        drawContent(canvas, density, onTrack);
        canvas.restoreToCount(save);
    }

    private static int readableOn(int background) {
        // Compare contrast against black and white using the actual rendered surface.
        double luminance = Color.luminance(background) + 0.05;
        return luminance / 0.05 >= 1.05 / luminance ? Color.BLACK : Color.WHITE;
    }

    /** Fills from the left edge up to the remaining percentage, with a wavy right edge. */
    private void drawWaveFill(Canvas canvas, float density) {
        float edge = getWidth() * percent / 100f;
        float amplitude = percent == 0 || percent == 100 ? 0f
                : (warning ? WARNING_AMPLITUDE_DP : NORMAL_AMPLITUDE_DP) * density;
        fillPath.reset();
        fillPath.moveTo(0, 0);
        fillPath.lineTo(edge, 0);
        int steps = warning ? WARNING_WAVE_STEPS : NORMAL_WAVE_STEPS;
        for (int i = 1; i <= steps; i++) {
            float y = getHeight() * i / (float) steps;
            // The envelope pins the wave to the straight edge at the top and bottom.
            float envelope = (float) Math.sin(Math.PI * y / getHeight());
            float angle = (float) ((warning ? WARNING_WAVE_SPAN : NORMAL_WAVE_SPAN)
                    * y / getHeight() + phase + phaseOffset);
            float wave = (float) Math.sin(angle);
            float x = edge + amplitude * envelope * wave;
            fillPath.lineTo(x, y);
        }
        fillPath.lineTo(0, getHeight());
        fillPath.close();
        canvas.drawPath(fillPath, fillPaint);
    }

    private void drawContent(Canvas canvas, float density, int foreground) {
        titlePaint.setColor(foreground);
        resetPaint.setColor(foreground);
        pacePaint.setColor(foreground);
        float textStart = TEXT_START_DP * density;
        canvas.drawText(title, textStart, TITLE_BASELINE_DP * density, titlePaint);
        if (pace.isEmpty()) {
            canvas.drawText(resetTop, textStart, RESET_TOP_BASELINE_DP * density, resetPaint);
            canvas.drawText(resetBottom, textStart, BOTTOM_LINE_BASELINE_DP * density, resetPaint);
        } else {
            canvas.drawText(resetTop, textStart, RESET_WITH_ESTIMATE_BASELINE_DP * density, resetPaint);
            canvas.drawText(pace, textStart, ESTIMATE_BASELINE_DP * density, pacePaint);
        }

        float rightCenter = getWidth() - RIGHT_COLUMN_CENTER_FROM_END_DP * density;
        if (icon != null) {
            int size = Math.round(ICON_SIZE_DP * density);
            int left = Math.round(rightCenter - size / 2f);
            int top = Math.round(ICON_TOP_DP * density);
            icon.setBounds(left, top, left + size, top + size);
            icon.setTint(foreground);
            icon.draw(canvas);
        }
        percentPaint.setColor(foreground);
        canvas.drawText(percentText, rightCenter, PERCENT_BASELINE_DP * density, percentPaint);
    }
}

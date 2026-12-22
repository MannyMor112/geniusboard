package app.geniusboard.extension;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;

public final class GeniusBoardStripView extends LinearLayout {

    public interface Listener {
        void onCompletionClicked(String completion);
        void onAutocorrectClicked(GeniusBoardClient.Autocorrect autocorrect);
        void onUndoClicked();
        void onSettingsClicked();
    }

    private final TextView badgeView;
    private final LinearLayout chipsContainer;
    private final Listener listener;
    private final boolean isDark;

    public GeniusBoardStripView(Context context, Listener listener) {
        super(context);
        this.listener = listener;
        int uiMode = context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        this.isDark = (uiMode == Configuration.UI_MODE_NIGHT_YES);

        setOrientation(HORIZONTAL);
        setGravity(Gravity.CENTER_VERTICAL);
        int padH = dp(6);
        int padV = dp(4);
        setPadding(padH, padV, padH, padV);
        setBackgroundColor(isDark ? Color.parseColor("#1B1C1F") : Color.parseColor("#ECEFF4"));
        setLayoutParams(new LayoutParams(LayoutParams.MATCH_PARENT, dp(38)));

        badgeView = new TextView(context);
        badgeView.setText("✦");
        badgeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        badgeView.setTypeface(Typeface.DEFAULT_BOLD);
        badgeView.setGravity(Gravity.CENTER);
        badgeView.setPadding(dp(10), dp(4), dp(10), dp(4));
        badgeView.setTextColor(isDark ? Color.parseColor("#8AB4F8") : Color.parseColor("#1A73E8"));
        badgeView.setBackground(makePill(isDark ? Color.parseColor("#2A2D34") : Color.parseColor("#DDE3EE")));
        badgeView.setOnClickListener(v -> {
            if (this.listener != null) this.listener.onSettingsClicked();
        });
        LayoutParams badgeLp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        badgeLp.rightMargin = dp(6);
        addView(badgeView, badgeLp);

        HorizontalScrollView scrollView = new HorizontalScrollView(context);
        scrollView.setHorizontalScrollBarEnabled(false);
        scrollView.setFillViewport(false);
        LayoutParams scrollLp = new LayoutParams(0, LayoutParams.MATCH_PARENT, 1f);

        chipsContainer = new LinearLayout(context);
        chipsContainer.setOrientation(HORIZONTAL);
        chipsContainer.setGravity(Gravity.CENTER_VERTICAL);
        scrollView.addView(chipsContainer, new HorizontalScrollView.LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT));
        addView(scrollView, scrollLp);

        showIdle(GeniusBoardConfig.getModel(context));
    }

    public void setStatusColor(int color) {
        badgeView.setTextColor(color);
    }

    public void showIdle(String label) {
        chipsContainer.removeAllViews();
        TextView hint = new TextView(getContext());
        hint.setText("GeniusBoard · " + (label == null ? "LLM" : label));
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        hint.setTextColor(isDark ? Color.parseColor("#8E9199") : Color.parseColor("#5F6368"));
        hint.setSingleLine(true);
        hint.setEllipsize(TextUtils.TruncateAt.END);
        hint.setOnClickListener(v -> {
            if (listener != null) listener.onSettingsClicked();
        });
        chipsContainer.addView(hint);
    }

    public void showLoading() {
        setStatusColor(Color.parseColor("#FBBC04"));
    }

    public void showOffline() {
        setStatusColor(Color.parseColor("#EA4335"));
        chipsContainer.removeAllViews();
        TextView msg = new TextView(getContext());
        msg.setText("Backend offline · Tap ✦ for settings");
        msg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        msg.setTextColor(Color.parseColor("#EA4335"));
        msg.setSingleLine(true);
        msg.setOnClickListener(v -> {
            if (listener != null) listener.onSettingsClicked();
        });
        chipsContainer.addView(msg);
    }

    public void showSuggestions(
            List<String> completions,
            GeniusBoardClient.Autocorrect autocorrect,
            String undoOriginal
    ) {
        setStatusColor(Color.parseColor("#34A853"));
        chipsContainer.removeAllViews();

        if (undoOriginal != null && !undoOriginal.isEmpty()) {
            addChip("↩ Undo \"" + undoOriginal + "\"",
                    isDark ? Color.parseColor("#3D2C1E") : Color.parseColor("#FEF3C7"),
                    isDark ? Color.parseColor("#FCD34D") : Color.parseColor("#92400E"),
                    v -> {
                        if (listener != null) listener.onUndoClicked();
                    });
        }

        if (autocorrect != null) {
            addChip("Fix: " + autocorrect.replacement,
                    isDark ? Color.parseColor("#1E3A5F") : Color.parseColor("#DBEAFE"),
                    isDark ? Color.parseColor("#93C5FD") : Color.parseColor("#1D4ED8"),
                    v -> {
                        if (listener != null) listener.onAutocorrectClicked(autocorrect);
                    });
        }

        if (completions != null) {
            int bg = isDark ? Color.parseColor("#2A2D34") : Color.parseColor("#FFFFFF");
            int fg = isDark ? Color.parseColor("#E8EAED") : Color.parseColor("#202124");
            for (String item : completions) {
                addChip(item, bg, fg, v -> {
                    if (listener != null) listener.onCompletionClicked(item);
                });
            }
        }

        if (chipsContainer.getChildCount() == 0) {
            showIdle(GeniusBoardConfig.getModel(getContext()));
        }
    }

    private void addChip(String text, int bgColor, int textColor, OnClickListener clickListener) {
        TextView chip = new TextView(getContext());
        chip.setText(text);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        chip.setTextColor(textColor);
        chip.setSingleLine(true);
        chip.setEllipsize(TextUtils.TruncateAt.END);
        chip.setMaxWidth(dp(180));
        chip.setGravity(Gravity.CENTER);
        chip.setPadding(dp(12), dp(4), dp(12), dp(4));
        chip.setBackground(makePill(bgColor));
        chip.setOnClickListener(clickListener);

        LayoutParams lp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(6);
        chipsContainer.addView(chip, lp);
    }

    private GradientDrawable makePill(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(14));
        return d;
    }

    private int dp(int value) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics());
    }
}

package app.geniusboard.extension;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.inputmethodservice.InputMethodService;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.text.InputType;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

public final class GeniusBoardHook {
    private static final String TAG = "GeniusBoard";

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();
    private static final AtomicLong REQUEST_SEQ = new AtomicLong(0);

    private static WeakReference<InputMethodService> serviceRef = new WeakReference<>(null);
    private static WeakReference<GeniusBoardStripView> stripRef = new WeakReference<>(null);
    private static WeakReference<ViewGroup> rootViewRef = new WeakReference<>(null);
    private static final int STRIP_TAG = 0x5A474201;

    private static Runnable pendingDebounce;
    private static boolean sensitiveField = false;
    private static volatile boolean suppressNextSelection = false;
    private static String lastQueriedText = "";
    private static String lastAutoCorrectedFrom = null;
    private static String lastAutoCorrectedTo = null;
    private static String lastTrailingDelimiter = "";

    private GeniusBoardHook() {}

    public static void onServiceCreate(InputMethodService service) {
        serviceRef = new WeakReference<>(service);
        Log.i(TAG, "GeniusBoard hook initialized on " + service.getPackageName());
    }

    public static View wrapInputView(View originalView) {
        if (originalView == null) return null;
        InputMethodService service = serviceRef.get();
        Context ctx = (service != null) ? service : originalView.getContext();
        if (ctx == null || !(originalView instanceof ViewGroup)) return originalView;

        try {
            ViewGroup root = (ViewGroup) originalView;
            rootViewRef = new WeakReference<>(root);

            View existing = root.findViewWithTag(STRIP_TAG);
            if (existing instanceof GeniusBoardStripView) {
                stripRef = new WeakReference<>((GeniusBoardStripView) existing);
                return originalView;
            }

            GeniusBoardStripView strip = new GeniusBoardStripView(ctx, new GeniusBoardStripView.Listener() {
                @Override
                public void onCompletionClicked(String completion) {
                    applyCompletion(completion);
                }

                @Override
                public void onAutocorrectClicked(GeniusBoardClient.Autocorrect autocorrect) {
                    applyAutocorrect(autocorrect, false);
                }

                @Override
                public void onUndoClicked() {
                    undoLastAutocorrect();
                }

                @Override
                public void onSettingsClicked() {
                    openSettingsFromIme();
                }
            });
            strip.setTag(STRIP_TAG);
            strip.setElevation(dp(ctx, 12));
            strip.setClickable(true);
            stripRef = new WeakReference<>(strip);

            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 42));
            lp.gravity = Gravity.TOP;
            root.addView(strip, lp);
            strip.setVisibility(View.GONE);

            root.getViewTreeObserver().addOnGlobalLayoutListener(() -> repositionStrip(root, strip));
            Log.i(TAG, "GeniusBoard strip mounted inside " + root.getClass().getSimpleName());
            return originalView;
        } catch (Throwable t) {
            Log.e(TAG, "Failed to mount GeniusBoard strip", t);
            return originalView;
        }
    }

    private static void repositionStrip(ViewGroup root, GeniusBoardStripView strip) {
        try {
            View anchor = findAnchorView(root);
            if (anchor == null || anchor.getHeight() <= 0 || !anchor.isShown()) {
                return;
            }
            int[] rootLoc = new int[2];
            int[] anchorLoc = new int[2];
            root.getLocationInWindow(rootLoc);
            anchor.getLocationInWindow(anchorLoc);
            int relY = anchorLoc[1] - rootLoc[1];
            if (relY < 0) return;

            int desiredHeight = Math.max(dp(root.getContext(), 38), anchor.getHeight());
            ViewGroup.LayoutParams lp = strip.getLayoutParams();
            if (lp != null && lp.height != desiredHeight) {
                lp.height = desiredHeight;
                strip.setLayoutParams(lp);
            }
            if (Math.abs(strip.getY() - relY) > 1f) {
                strip.setY(relY);
            }
            strip.bringToFront();
        } catch (Throwable ignored) {}
    }

    private static View findAnchorView(ViewGroup group) {
        // First pass: prefer Gboard's own candidate/suggestion strip so we overlay it directly
        View candidateStrip = findByClassName(group, "CandidatesHolderView");
        if (candidateStrip != null && candidateStrip.isShown() && candidateStrip.getHeight() > 0) {
            return candidateStrip;
        }
        // Second pass: fall back to the topmost visible KeyboardViewHolder (header bar)
        return findTopmostKeyboardHolder(group);
    }

    private static View findByClassName(ViewGroup group, String namePart) {
        int count = group.getChildCount();
        for (int i = 0; i < count; i++) {
            View child = group.getChildAt(i);
            if (child.getTag() != null && child.getTag().equals(STRIP_TAG)) continue;
            if (child.getClass().getName().contains(namePart) && child.isShown() && child.getHeight() > 0) {
                return child;
            }
            if (child instanceof ViewGroup) {
                View found = findByClassName((ViewGroup) child, namePart);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static View findTopmostKeyboardHolder(ViewGroup group) {
        View best = null;
        int bestY = Integer.MAX_VALUE;
        int count = group.getChildCount();
        for (int i = 0; i < count; i++) {
            View child = group.getChildAt(i);
            if (child.getTag() != null && child.getTag().equals(STRIP_TAG)) continue;
            if (child.getClass().getName().contains("KeyboardViewHolder")
                    && child.isShown() && child.getHeight() > 0 && child.getHeight() <= dp(group.getContext(), 90)) {
                int[] loc = new int[2];
                child.getLocationInWindow(loc);
                if (loc[1] < bestY) {
                    bestY = loc[1];
                    best = child;
                }
            }
            if (child instanceof ViewGroup) {
                View sub = findTopmostKeyboardHolder((ViewGroup) child);
                if (sub != null) {
                    int[] loc = new int[2];
                    sub.getLocationInWindow(loc);
                    if (loc[1] < bestY) {
                        bestY = loc[1];
                        best = sub;
                    }
                }
            }
        }
        return best;
    }

    public static void onStartInputView(InputMethodService service, EditorInfo info, boolean restarting) {
        serviceRef = new WeakReference<>(service);
        sensitiveField = isSensitiveField(info);
        lastQueriedText = "";
        clearUndoState();

        GeniusBoardStripView strip = stripRef.get();
        if (strip != null) {
            // Keep Gboard's toolbar visible when field is empty; GeniusBoard strip appears as soon as text is typed
            strip.setVisibility(View.GONE);
        }
    }

    public static void onUpdateSelection(
            InputMethodService service,
            int oldSelStart, int oldSelEnd,
            int newSelStart, int newSelEnd,
            int candidatesStart, int candidatesEnd
    ) {
        serviceRef = new WeakReference<>(service);
        if (sensitiveField || !GeniusBoardConfig.isEnabled(service)) return;
        if (suppressNextSelection) {
            suppressNextSelection = false;
            return;
        }
        // Only trigger on collapsed cursor (no active text range selection)
        if (newSelStart != newSelEnd) return;

        InputConnection ic = service.getCurrentInputConnection();
        if (ic == null) return;

        CharSequence beforeCs = ic.getTextBeforeCursor(220, 0);
        if (beforeCs == null) return;
        String textBefore = beforeCs.toString();
        if (textBefore.trim().isEmpty()) {
            GeniusBoardStripView strip = stripRef.get();
            if (strip != null) strip.setVisibility(View.GONE);
            return;
        }
        if (textBefore.equals(lastQueriedText)) return;

        CharSequence afterCs = ic.getTextAfterCursor(60, 0);
        String textAfter = afterCs == null ? "" : afterCs.toString();

        if (pendingDebounce != null) {
            MAIN_HANDLER.removeCallbacks(pendingDebounce);
        }

        final long seq = REQUEST_SEQ.incrementAndGet();
        final String snapshotBefore = textBefore;
        final String snapshotAfter = textAfter;
        final boolean endedWithBoundary = endsWithWordBoundary(snapshotBefore);
        int delay = endedWithBoundary ? Math.min(80, GeniusBoardConfig.getDebounceMs(service)) : GeniusBoardConfig.getDebounceMs(service);

        pendingDebounce = () -> dispatchSuggest(service, seq, snapshotBefore, snapshotAfter, endedWithBoundary);
        MAIN_HANDLER.postDelayed(pendingDebounce, delay);
    }

    public static void onFinishInput(InputMethodService service) {
        REQUEST_SEQ.incrementAndGet();
        if (pendingDebounce != null) {
            MAIN_HANDLER.removeCallbacks(pendingDebounce);
            pendingDebounce = null;
        }
        lastQueriedText = "";
        clearUndoState();
    }

    public static void onServiceDestroy(InputMethodService service) {
        REQUEST_SEQ.incrementAndGet();
        if (pendingDebounce != null) {
            MAIN_HANDLER.removeCallbacks(pendingDebounce);
            pendingDebounce = null;
        }
    }

    public static void onSettingsActivityCreate(Activity activity) {
        if (activity == null) return;
        MAIN_HANDLER.post(() -> {
            try {
                ViewGroup decor = (ViewGroup) activity.getWindow().getDecorView();
                View content = decor.findViewById(android.R.id.content);
                if (!(content instanceof FrameLayout)) return;

                TextView fab = new TextView(activity);
                fab.setText("✦ GeniusBoard LLM");
                fab.setTextColor(Color.WHITE);
                fab.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
                fab.setGravity(Gravity.CENTER);
                int padH = dp(activity, 16);
                int padV = dp(activity, 10);
                fab.setPadding(padH, padV, padH, padV);

                GradientDrawable bg = new GradientDrawable();
                bg.setColor(Color.parseColor("#1A73E8"));
                bg.setCornerRadius(dp(activity, 24));
                fab.setBackground(bg);
                fab.setElevation(dp(activity, 6));
                fab.setOnClickListener(v -> GeniusBoardSettingsDialog.show(activity, null, null));

                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.gravity = Gravity.BOTTOM | Gravity.END;
                lp.rightMargin = dp(activity, 18);
                lp.bottomMargin = dp(activity, 24);
                ((FrameLayout) content).addView(fab, lp);
            } catch (Throwable t) {
                Log.e(TAG, "Failed to attach GeniusBoard button to SettingsActivity", t);
            }
        });
    }

    private static void dispatchSuggest(
            InputMethodService service,
            long seq,
            String textBefore,
            String textAfter,
            boolean endedWithBoundary
    ) {
        lastQueriedText = textBefore;
        GeniusBoardStripView strip = stripRef.get();
        ViewGroup root = rootViewRef.get();
        if (strip != null) {
            if (root != null) repositionStrip(root, strip);
            strip.setVisibility(View.VISIBLE);
            strip.showLoading();
        }

        final Context appCtx = service.getApplicationContext();
        final String baseUrl = GeniusBoardConfig.getBackendUrl(appCtx);
        final String provider = GeniusBoardConfig.getProvider(appCtx);
        final String model = GeniusBoardConfig.getModel(appCtx);
        final String acMode = GeniusBoardConfig.getAutocorrectMode(appCtx);
        final String currentWord = extractTrailingWord(textBefore);

        EXECUTOR.execute(() -> {
            if (REQUEST_SEQ.get() != seq) return;
            GeniusBoardClient.SuggestResult res = GeniusBoardClient.suggest(
                    baseUrl, provider, model, textBefore, textAfter, currentWord, "both");
            Log.i(TAG, "suggest ok=" + res.ok + " ms=" + res.latencyMs
                    + " completions=" + res.completions.size()
                    + " ac=" + (res.autocorrect != null)
                    + (res.error != null ? " err=" + res.error : ""));

            MAIN_HANDLER.post(() -> {
                if (REQUEST_SEQ.get() != seq) return;
                GeniusBoardStripView currentStrip = stripRef.get();
                if (currentStrip == null) return;
                ViewGroup currentRoot = rootViewRef.get();
                if (currentRoot != null) repositionStrip(currentRoot, currentStrip);
                currentStrip.setVisibility(View.VISIBLE);

                if (!res.ok) {
                    currentStrip.showOffline();
                    return;
                }

                GeniusBoardClient.Autocorrect shownAc = res.autocorrect;
                if ("off".equals(acMode)) {
                    shownAc = null;
                } else if ("auto".equals(acMode) && endedWithBoundary && res.autocorrect != null) {
                    if (applyAutocorrect(res.autocorrect, true)) {
                        shownAc = null;
                    }
                }

                currentStrip.showSuggestions(res.completions, shownAc, lastAutoCorrectedFrom);
            });
        });
    }

    private static void applyCompletion(String completion) {
        InputMethodService service = serviceRef.get();
        if (service == null || completion == null || completion.isEmpty()) return;
        InputConnection ic = service.getCurrentInputConnection();
        if (ic == null) return;

        CharSequence beforeCs = ic.getTextBeforeCursor(64, 0);
        String before = beforeCs == null ? "" : beforeCs.toString();
        String partial = extractTrailingWord(before);

        suppressNextSelection = true;
        ic.beginBatchEdit();
        ic.finishComposingText();
        if (!partial.isEmpty()) {
            ic.deleteSurroundingText(partial.length(), 0);
        } else if (!before.isEmpty() && !Character.isWhitespace(before.charAt(before.length() - 1))) {
            ic.commitText(" ", 1);
        }
        ic.commitText(completion + " ", 1);
        ic.endBatchEdit();
        clearUndoState();

        // Immediately fetch next-word LLM completions for continuous typing
        final String nextBefore = (partial.isEmpty()
                ? (before.isEmpty() || Character.isWhitespace(before.charAt(before.length() - 1)) ? before : before + " ")
                : before.substring(0, before.length() - partial.length())) + completion + " ";
        final long seq = REQUEST_SEQ.incrementAndGet();
        MAIN_HANDLER.postDelayed(() -> dispatchSuggest(service, seq, nextBefore, "", false), 40);
    }

    private static boolean applyAutocorrect(GeniusBoardClient.Autocorrect ac, boolean automatic) {
        InputMethodService service = serviceRef.get();
        if (service == null || ac == null) return false;
        InputConnection ic = service.getCurrentInputConnection();
        if (ic == null) return false;

        CharSequence beforeCs = ic.getTextBeforeCursor(80, 0);
        String before = beforeCs == null ? "" : beforeCs.toString();

        // Check if text ends with original + optional trailing boundary (e.g. space/punctuation)
        String trailing = "";
        String core = before;
        while (!core.isEmpty() && isBoundaryChar(core.charAt(core.length() - 1))) {
            trailing = core.charAt(core.length() - 1) + trailing;
            core = core.substring(0, core.length() - 1);
        }

        if (!core.endsWith(ac.original)) {
            return false;
        }

        int deleteCount = ac.original.length() + trailing.length();
        suppressNextSelection = true;
        ic.beginBatchEdit();
        ic.finishComposingText();
        ic.deleteSurroundingText(deleteCount, 0);
        ic.commitText(ac.replacement + trailing, 1);
        ic.endBatchEdit();

        if (automatic) {
            lastAutoCorrectedFrom = ac.original;
            lastAutoCorrectedTo = ac.replacement;
            lastTrailingDelimiter = trailing;
        } else {
            clearUndoState();
        }
        return true;
    }

    private static void undoLastAutocorrect() {
        InputMethodService service = serviceRef.get();
        if (service == null || lastAutoCorrectedFrom == null || lastAutoCorrectedTo == null) return;
        InputConnection ic = service.getCurrentInputConnection();
        if (ic == null) return;

        String expected = lastAutoCorrectedTo + lastTrailingDelimiter;
        CharSequence beforeCs = ic.getTextBeforeCursor(expected.length() + 4, 0);
        String before = beforeCs == null ? "" : beforeCs.toString();
        if (before.endsWith(expected)) {
            suppressNextSelection = true;
            ic.beginBatchEdit();
            ic.deleteSurroundingText(expected.length(), 0);
            ic.commitText(lastAutoCorrectedFrom + lastTrailingDelimiter, 1);
            ic.endBatchEdit();
        }
        clearUndoState();
        GeniusBoardStripView strip = stripRef.get();
        if (strip != null) strip.showIdle(GeniusBoardConfig.getModel(service));
    }

    private static void openSettingsFromIme() {
        InputMethodService service = serviceRef.get();
        GeniusBoardStripView strip = stripRef.get();
        if (service == null || strip == null) return;
        IBinder token = strip.getWindowToken();
        GeniusBoardSettingsDialog.show(service, token, () -> {
            GeniusBoardStripView s = stripRef.get();
            if (s != null) {
                boolean enabled = GeniusBoardConfig.isEnabled(service);
                s.setVisibility(enabled ? View.VISIBLE : View.GONE);
                s.showIdle(GeniusBoardConfig.getModel(service));
            }
        });
    }

    private static void clearUndoState() {
        lastAutoCorrectedFrom = null;
        lastAutoCorrectedTo = null;
        lastTrailingDelimiter = "";
    }

    private static boolean isSensitiveField(EditorInfo info) {
        if (info == null) return false;
        int inputType = info.inputType;
        int klass = inputType & InputType.TYPE_MASK_CLASS;
        int variation = inputType & InputType.TYPE_MASK_VARIATION;
        if (klass == InputType.TYPE_CLASS_NUMBER || klass == InputType.TYPE_CLASS_PHONE) {
            return true;
        }
        if (klass == InputType.TYPE_CLASS_TEXT) {
            if (variation == InputType.TYPE_TEXT_VARIATION_PASSWORD
                    || variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    || variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
                    || variation == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
                    || variation == InputType.TYPE_TEXT_VARIATION_URI) {
                return true;
            }
        }
        return false;
    }

    private static boolean endsWithWordBoundary(String text) {
        if (text == null || text.isEmpty()) return false;
        return isBoundaryChar(text.charAt(text.length() - 1));
    }

    private static boolean isBoundaryChar(char c) {
        return Character.isWhitespace(c) || c == '.' || c == ',' || c == '!' || c == '?' || c == ';' || c == ':';
    }

    private static String extractTrailingWord(String text) {
        if (text == null || text.isEmpty()) return "";
        int i = text.length() - 1;
        while (i >= 0 && !isBoundaryChar(text.charAt(i))) {
            i--;
        }
        return text.substring(i + 1);
    }

    private static int dp(Context context, int value) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, context.getResources().getDisplayMetrics());
    }
}

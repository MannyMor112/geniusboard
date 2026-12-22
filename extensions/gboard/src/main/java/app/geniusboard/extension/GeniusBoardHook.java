package app.geniusboard.extension;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.inputmethodservice.InputMethodService;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

public final class GeniusBoardHook {
    private static final String TAG = "GeniusBoard";
    private static final long CACHE_REAPPLY_TTL_MS = 10_000L;

    private enum ActionType {
        COMPLETION,
        AUTOCORRECT,
        UNDO
    }

    private static final class CandidateAction {
        final ActionType type;
        final String displayText;
        final String text;
        final String original;

        CandidateAction(ActionType type, String displayText, String text, String original) {
            this.type = type;
            this.displayText = displayText;
            this.text = text;
            this.original = original;
        }
    }

    private static final class CachedSuggestions {
        final String textBefore;
        final List<CandidateAction> actions;
        final long timestampMs;

        CachedSuggestions(String textBefore, List<CandidateAction> actions, long timestampMs) {
            this.textBefore = textBefore;
            this.actions = actions;
            this.timestampMs = timestampMs;
        }
    }

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final ExecutorService EXECUTOR = Executors.newCachedThreadPool();
    private static final AtomicLong REQUEST_SEQ = new AtomicLong(0);
    private static final Map<Object, CandidateAction> GENIUS_CANDIDATES =
            Collections.synchronizedMap(new WeakHashMap<>());

    private static WeakReference<InputMethodService> serviceRef = new WeakReference<>(null);
    private static WeakReference<View> candidatesHolderRef = new WeakReference<>(null);

    // Native Gboard reflection bridge (resolved dynamically at patch time)
    private static volatile boolean nativeBridgeReady = false;
    private static Constructor<?> builderCtor;
    private static Method builderBuildMethod;
    private static Field fText;
    private static Field fContentDesc;
    private static Field fAutoCorrect;
    private static Field fRank;
    private static Field fPos;
    private static Method holderClearMethod;
    private static Method holderSetMethod;
    private static String holderClearMethodName;
    private static String holderSetMethodName;

    private static volatile boolean applyingLlmCandidates = false;
    private static volatile CachedSuggestions cachedSuggestions = null;

    private static Runnable pendingDebounce;
    private static boolean sensitiveField = false;
    private static volatile boolean suppressNextSelection = false;
    private static String lastQueriedText = "";
    private static String lastAutoCorrectedFrom = null;
    private static String lastAutoCorrectedTo = null;
    private static String lastTrailingDelimiter = "";

    private GeniusBoardHook() {}

    public static void onServiceCreate(InputMethodService service, String nativeBindings) {
        serviceRef = new WeakReference<>(service);
        initNativeBridge(service, nativeBindings);
        Log.i(TAG, "GeniusBoard native hook initialized on " + service.getPackageName()
                + " bridgeReady=" + nativeBridgeReady);
    }

    private static void initNativeBridge(InputMethodService service, String nativeBindings) {
        if (nativeBindings == null || nativeBindings.isEmpty()) {
            Log.e(TAG, "Missing native bindings string");
            return;
        }
        try {
            String[] parts = nativeBindings.split("\\|");
            if (parts.length != 9) {
                Log.e(TAG, "Invalid native bindings count: " + parts.length);
                return;
            }
            String builderClassName = parts[0];
            String buildMethodName = parts[1];
            String textFieldName = parts[2];
            String contentDescFieldName = parts[3];
            String autoCorrectFieldName = parts[4];
            String rankFieldName = parts[5];
            String posFieldName = parts[6];
            holderClearMethodName = parts[7];
            holderSetMethodName = parts[8];

            ClassLoader cl = service.getClassLoader();
            Class<?> builderClass = Class.forName(builderClassName, false, cl);
            builderCtor = builderClass.getDeclaredConstructor();
            builderCtor.setAccessible(true);

            builderBuildMethod = builderClass.getDeclaredMethod(buildMethodName);
            builderBuildMethod.setAccessible(true);

            fText = builderClass.getDeclaredField(textFieldName);
            fText.setAccessible(true);

            fContentDesc = builderClass.getDeclaredField(contentDescFieldName);
            fContentDesc.setAccessible(true);

            fAutoCorrect = builderClass.getDeclaredField(autoCorrectFieldName);
            fAutoCorrect.setAccessible(true);

            fRank = builderClass.getDeclaredField(rankFieldName);
            fRank.setAccessible(true);

            fPos = builderClass.getDeclaredField(posFieldName);
            fPos.setAccessible(true);

            holderClearMethod = null;
            holderSetMethod = null;
            nativeBridgeReady = true;
        } catch (Throwable t) {
            nativeBridgeReady = false;
            Log.e(TAG, "Failed to initialize native candidate bridge", t);
        }
    }

    private static boolean ensureHolderMethods(View holder) {
        if (holderClearMethod != null && holderSetMethod != null) return true;
        if (holder == null || holderClearMethodName == null || holderSetMethodName == null) return false;
        try {
            Class<?> cls = holder.getClass();
            Method clearM = cls.getDeclaredMethod(holderClearMethodName);
            clearM.setAccessible(true);
            Method setM = cls.getDeclaredMethod(holderSetMethodName, List.class);
            setM.setAccessible(true);
            holderClearMethod = clearM;
            holderSetMethod = setM;
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "Failed to resolve holder methods", t);
            return false;
        }
    }

    /**
     * Called from LatinFixedCountCandidatesHolderView.appendCandidatesInternal(List, ArrayList).
     * Leaves stock candidates visible while the LLM responds, and restores fresh LLM candidates
     * if a delayed stock update tries to clobber them for the exact same cursor text.
     */
    public static void onStockCandidatesBound(View holder, List<?> candidates) {
        if (holder == null) return;
        candidatesHolderRef = new WeakReference<>(holder);
        if (applyingLlmCandidates || !nativeBridgeReady || sensitiveField) return;

        InputMethodService service = serviceRef.get();
        if (service == null || !GeniusBoardConfig.isEnabled(service)) return;

        CachedSuggestions cached = cachedSuggestions;
        if (cached != null
                && !cached.actions.isEmpty()
                && cached.textBefore.equals(lastQueriedText)
                && (SystemClock.elapsedRealtime() - cached.timestampMs) < CACHE_REAPPLY_TTL_MS) {
            final CachedSuggestions snapshot = cached;
            MAIN_HANDLER.post(() -> {
                InputMethodService svc = serviceRef.get();
                if (svc == null || sensitiveField || !GeniusBoardConfig.isEnabled(svc)) return;
                if (cachedSuggestions != snapshot) return;
                InputConnection ic = svc.getCurrentInputConnection();
                if (ic == null) return;
                CharSequence beforeCs = ic.getTextBeforeCursor(200, 0);
                if (beforeCs == null || !snapshot.textBefore.equals(beforeCs.toString())) return;
                pushToNativeHolder(snapshot.actions);
            });
        }
    }

    /**
     * Called from Gboard's InputMethodService candidate selection handler right after extracting
     * the tapped Candidate object. Returning true consumes the tap so Delight5 ignores synthetic
     * GeniusBoard candidates; returning false lets Gboard handle stock candidates normally.
     */
    public static boolean onCandidateSelected(Object candidateObj) {
        if (candidateObj == null) return false;
        CandidateAction action = GENIUS_CANDIDATES.get(candidateObj);
        if (action == null) return false;

        try {
            if (action.type == ActionType.COMPLETION) {
                applyCompletion(action.text);
            } else if (action.type == ActionType.AUTOCORRECT) {
                applyAutocorrect(new GeniusBoardClient.Autocorrect(action.original, action.text), false);
            } else if (action.type == ActionType.UNDO) {
                undoLastAutocorrect();
            }
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "Failed handling GeniusBoard candidate tap", t);
            return false;
        }
    }

    public static void onStartInputView(InputMethodService service, EditorInfo info, boolean restarting) {
        serviceRef = new WeakReference<>(service);
        sensitiveField = isSensitiveField(info);
        lastQueriedText = "";
        cachedSuggestions = null;
        clearUndoState();
    }

    public static void onUpdateSelection(
            InputMethodService service,
            int oldSelStart, int oldSelEnd,
            int newSelStart, int newSelEnd,
            int candidatesStart, int candidatesEnd
    ) {
        serviceRef = new WeakReference<>(service);
        if (sensitiveField || !nativeBridgeReady || !GeniusBoardConfig.isEnabled(service)) return;
        if (suppressNextSelection) {
            suppressNextSelection = false;
            return;
        }
        if (newSelStart != newSelEnd) return;

        InputConnection ic = service.getCurrentInputConnection();
        if (ic == null) return;

        CharSequence beforeCs = ic.getTextBeforeCursor(200, 0);
        if (beforeCs == null) return;
        String textBefore = beforeCs.toString();
        if (textBefore.trim().isEmpty()) {
            REQUEST_SEQ.incrementAndGet();
            GeniusBoardClient.cancelInFlight();
            lastQueriedText = "";
            cachedSuggestions = null;
            return;
        }
        if (textBefore.equals(lastQueriedText)) return;

        cachedSuggestions = null;
        CharSequence afterCs = ic.getTextAfterCursor(40, 0);
        String textAfter = afterCs == null ? "" : afterCs.toString();

        if (pendingDebounce != null) {
            MAIN_HANDLER.removeCallbacks(pendingDebounce);
        }
        GeniusBoardClient.cancelInFlight();

        final long seq = REQUEST_SEQ.incrementAndGet();
        final String snapshotBefore = textBefore;
        final String snapshotAfter = textAfter;
        final boolean endedWithBoundary = endsWithWordBoundary(snapshotBefore);
        int delay = endedWithBoundary ? 60 : GeniusBoardConfig.getDebounceMs(service);

        pendingDebounce = () -> dispatchSuggest(service, seq, snapshotBefore, snapshotAfter, endedWithBoundary);
        MAIN_HANDLER.postDelayed(pendingDebounce, delay);
    }

    public static void onFinishInput(InputMethodService service) {
        REQUEST_SEQ.incrementAndGet();
        GeniusBoardClient.cancelInFlight();
        if (pendingDebounce != null) {
            MAIN_HANDLER.removeCallbacks(pendingDebounce);
            pendingDebounce = null;
        }
        lastQueriedText = "";
        cachedSuggestions = null;
        clearUndoState();
    }

    public static void onServiceDestroy(InputMethodService service) {
        REQUEST_SEQ.incrementAndGet();
        GeniusBoardClient.cancelInFlight();
        if (pendingDebounce != null) {
            MAIN_HANDLER.removeCallbacks(pendingDebounce);
            pendingDebounce = null;
        }
        cachedSuggestions = null;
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
            if (REQUEST_SEQ.get() != seq) return;

            Log.i(TAG, "suggest ok=" + res.ok + " ms=" + res.latencyMs
                    + " completions=" + res.completions.size()
                    + " ac=" + (res.autocorrect != null)
                    + (res.error != null ? " err=" + res.error : ""));

            if (!res.ok) return;

            MAIN_HANDLER.post(() -> {
                if (REQUEST_SEQ.get() != seq) return;
                if (sensitiveField || !GeniusBoardConfig.isEnabled(service)) return;

                InputConnection ic = service.getCurrentInputConnection();
                if (ic == null) return;
                CharSequence liveBeforeCs = ic.getTextBeforeCursor(200, 0);
                if (liveBeforeCs == null || !textBefore.equals(liveBeforeCs.toString())) {
                    return;
                }

                List<CandidateAction> actions = new ArrayList<>(3);
                String effectiveBefore = textBefore;

                if ("auto".equals(acMode) && endedWithBoundary && res.autocorrect != null) {
                    if (applyAutocorrect(res.autocorrect, true)) {
                        CharSequence postAcCs = ic.getTextBeforeCursor(200, 0);
                        if (postAcCs != null) {
                            effectiveBefore = postAcCs.toString();
                            lastQueriedText = effectiveBefore;
                        }
                        actions.add(new CandidateAction(
                                ActionType.UNDO,
                                "↩ " + res.autocorrect.original,
                                res.autocorrect.original,
                                res.autocorrect.replacement
                        ));
                    }
                } else if ("suggest".equals(acMode) && res.autocorrect != null) {
                    actions.add(new CandidateAction(
                            ActionType.AUTOCORRECT,
                            res.autocorrect.replacement,
                            res.autocorrect.replacement,
                            res.autocorrect.original
                    ));
                }

                for (String completion : res.completions) {
                    if (actions.size() >= 3) break;
                    if (completion == null) continue;
                    String trimmed = completion.trim();
                    if (trimmed.isEmpty()) continue;
                    actions.add(new CandidateAction(ActionType.COMPLETION, trimmed, trimmed, null));
                }

                if (actions.isEmpty()) return;

                cachedSuggestions = new CachedSuggestions(
                        effectiveBefore, actions, SystemClock.elapsedRealtime());
                pushToNativeHolder(actions);
            });
        });
    }

    private static void pushToNativeHolder(List<CandidateAction> actions) {
        if (!nativeBridgeReady || actions == null || actions.isEmpty()) return;
        View holder = candidatesHolderRef.get();
        if (holder == null || !holder.isShown() || holder.getVisibility() != View.VISIBLE) return;
        if (!ensureHolderMethods(holder)) return;

        try {
            List<Object> nativeCandidates = new ArrayList<>(Math.min(3, actions.size()));
            int count = Math.min(3, actions.size());
            for (int i = 0; i < count; i++) {
                CandidateAction action = actions.get(i);
                Object builder = builderCtor.newInstance();
                fText.set(builder, action.displayText);
                fContentDesc.set(builder, action.displayText);
                fAutoCorrect.set(builder, action.type == ActionType.AUTOCORRECT);
                fRank.set(builder, i);
                fPos.set(builder, i);

                Object candidate = builderBuildMethod.invoke(builder);
                if (candidate != null) {
                    GENIUS_CANDIDATES.put(candidate, action);
                    nativeCandidates.add(candidate);
                }
            }
            if (nativeCandidates.isEmpty()) return;

            applyingLlmCandidates = true;
            try {
                holderClearMethod.invoke(holder);
                holderSetMethod.invoke(holder, nativeCandidates);
            } finally {
                applyingLlmCandidates = false;
            }
        } catch (Throwable t) {
            Log.e(TAG, "Failed to inject candidates into native holder", t);
        }
    }

    private static void applyCompletion(String completion) {
        InputMethodService service = serviceRef.get();
        if (service == null || completion == null || completion.isEmpty()) return;
        InputConnection ic = service.getCurrentInputConnection();
        if (ic == null) return;

        CharSequence beforeCs = ic.getTextBeforeCursor(160, 0);
        String before = beforeCs == null ? "" : beforeCs.toString();
        String partial = extractTrailingWord(before);

        suppressNextSelection = true;
        cachedSuggestions = null;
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

        // Immediately fetch next-word LLM completions for continuous autocomplete
        final String nextBefore = (partial.isEmpty()
                ? (before.isEmpty() || Character.isWhitespace(before.charAt(before.length() - 1)) ? before : before + " ")
                : before.substring(0, before.length() - partial.length())) + completion + " ";
        GeniusBoardClient.cancelInFlight();
        final long seq = REQUEST_SEQ.incrementAndGet();
        MAIN_HANDLER.postDelayed(() -> dispatchSuggest(service, seq, nextBefore, "", false), 30);
    }

    private static boolean applyAutocorrect(GeniusBoardClient.Autocorrect ac, boolean automatic) {
        InputMethodService service = serviceRef.get();
        if (service == null || ac == null) return false;
        InputConnection ic = service.getCurrentInputConnection();
        if (ic == null) return false;

        CharSequence beforeCs = ic.getTextBeforeCursor(80, 0);
        String before = beforeCs == null ? "" : beforeCs.toString();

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
            cachedSuggestions = null;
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
        cachedSuggestions = null;
        clearUndoState();
        View holder = candidatesHolderRef.get();
        if (holder != null && ensureHolderMethods(holder)) {
            try {
                applyingLlmCandidates = true;
                try {
                    holderClearMethod.invoke(holder);
                } finally {
                    applyingLlmCandidates = false;
                }
            } catch (Throwable ignored) {}
        }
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

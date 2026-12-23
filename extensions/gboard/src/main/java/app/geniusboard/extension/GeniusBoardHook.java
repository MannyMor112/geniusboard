package app.geniusboard.extension;

import android.app.Activity;
import android.content.Context;
import android.inputmethodservice.InputMethodService;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.util.Log;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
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
    private static final String GENIUS_PREF_KEY = "geniusboard_llm_settings";
    private static final Map<Object, CandidateAction> GENIUS_CANDIDATES =
            Collections.synchronizedMap(new WeakHashMap<>());

    private static WeakReference<InputMethodService> serviceRef = new WeakReference<>(null);
    private static WeakReference<View> candidatesHolderRef = new WeakReference<>(null);
    private static WeakReference<Activity> settingsActivityRef = new WeakReference<>(null);

    // Native Gboard reflection bridge (resolved dynamically at patch time)
    private static volatile boolean nativeBridgeReady = false;
    private static java.lang.reflect.Constructor<?> builderCtor;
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

    // Live telemetry shown in Settings UI
    private static volatile long lastSuccessWallMs = 0L;
    private static volatile long lastSuccessLatencyMs = 0L;
    private static volatile String lastSuccessModel = "";
    private static volatile String lastSuccessPreview = "";

    private static Runnable pendingDebounce;
    private static boolean sensitiveField = false;
    private static volatile boolean suppressNextSelection = false;
    private static String lastQueriedText = "";
    private static String lastAutoCorrectedFrom = null;
    private static String lastAutoCorrectedTo = null;
    private static String lastTrailingDelimiter = "";

    private GeniusBoardHook() {}

    public static String getLastStatusSummary(Context ctx) {
        if (lastSuccessWallMs <= 0L) {
            return "No AI suggestions yet this session.";
        }
        long ageSec = Math.max(0L, (System.currentTimeMillis() - lastSuccessWallMs) / 1000L);
        String age = ageSec < 60 ? (ageSec + "s ago") : ((ageSec / 60) + "m ago");
        return "Last AI suggestion: " + age + " · " + lastSuccessLatencyMs + " ms · "
                + lastSuccessModel + " (" + lastSuccessPreview + ")";
    }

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
        ScreenContext.onTypingStarted(service, info, sensitiveField);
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
        ScreenContext.onTyping(service);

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
        int delay = endedWithBoundary ? 40 : GeniusBoardConfig.getDebounceMs(service);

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
        ScreenContext.onTypingStopped();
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
        settingsActivityRef = new WeakReference<>(activity);
    }

    /**
     * Called at the end of PreferenceHeaderFragment.aD() to insert a native Gboard Settings row
     * at the very top of the settings screen (no floating button covering Privacy!).
     */
    public static void onPreferenceHeaderCreated(Object fragment, String prefBindings) {
        if (fragment == null || prefBindings == null || prefBindings.isEmpty()) return;
        try {
            String[] parts = prefBindings.split("\\|");
            if (parts.length != 8) {
                Log.e(TAG, "Invalid prefBindings count: " + parts.length);
                return;
            }
            String getPrefScreenMethodName = parts[0];
            String setTitleMethodName = parts[1];
            String setSummaryMethodName = parts[2];
            String setKeyMethodName = parts[3];
            String findPrefMethodName = parts[4];
            String addPrefMethodName = parts[5];
            String clickFieldName = parts[6];
            String clickInterfaceName = parts[7];

            ClassLoader cl = fragment.getClass().getClassLoader();
            Method getPrefScreen = findMethod(fragment.getClass(), getPrefScreenMethodName);
            if (getPrefScreen == null) {
                Log.e(TAG, "Could not locate getPreferenceScreen method: " + getPrefScreenMethodName);
                return;
            }
            Object prefScreen = getPrefScreen.invoke(fragment);
            if (prefScreen == null) return;

            Context ctx = findContextField(prefScreen);
            if (ctx == null) {
                ctx = settingsActivityRef.get();
            }
            if (ctx == null) return;

            Class<?> prefClass = Class.forName("androidx.preference.Preference", false, cl);
            Method setTitle = findMethod(prefClass, setTitleMethodName, CharSequence.class);
            Method setSummary = findMethod(prefClass, setSummaryMethodName, CharSequence.class);
            Method setKey = findMethod(prefClass, setKeyMethodName, String.class);
            Method findPref = findMethod(prefScreen.getClass(), findPrefMethodName, CharSequence.class);
            if (setTitle == null || setSummary == null || setKey == null || findPref == null) {
                Log.e(TAG, "Could not locate Preference title/summary/key/find methods");
                return;
            }

            final Context summaryCtx = ctx.getApplicationContext();
            Object existing = findPref.invoke(prefScreen, GENIUS_PREF_KEY);
            if (existing != null) {
                setSummary.invoke(existing, buildSettingsRowSummary(summaryCtx));
                return;
            }

            Object pref = prefClass.getDeclaredConstructor(Context.class).newInstance(ctx);
            setKey.invoke(pref, GENIUS_PREF_KEY);

            final Runnable updateSummary = () -> {
                try {
                    setSummary.invoke(pref, buildSettingsRowSummary(summaryCtx));
                } catch (Throwable ignored) {}
            };

            setTitle.invoke(pref, "✦ GeniusBoard LLM");
            updateSummary.run();

            // Set order field (default Integer.MAX_VALUE) to -100 so row sits cleanly at the top
            for (Field f : prefClass.getDeclaredFields()) {
                if (f.getType() == int.class) {
                    f.setAccessible(true);
                    try {
                        if (f.getInt(pref) == Integer.MAX_VALUE) {
                            f.setInt(pref, -100);
                            break;
                        }
                    } catch (Throwable ignored) {}
                }
            }

            Class<?> clickIface = Class.forName(clickInterfaceName, false, cl);
            Field clickField = prefClass.getDeclaredField(clickFieldName);
            clickField.setAccessible(true);

            final Context dialogCtx = (settingsActivityRef.get() != null) ? settingsActivityRef.get() : ctx;
            Object clickProxy = Proxy.newProxyInstance(
                    cl,
                    new Class<?>[]{clickIface},
                    (proxy, method, args) -> {
                        String mName = method.getName();
                        if ("equals".equals(mName)) return proxy == (args != null && args.length > 0 ? args[0] : null);
                        if ("hashCode".equals(mName)) return System.identityHashCode(proxy);
                        if ("toString".equals(mName)) return "GeniusBoardPrefClickListener";
                        Context targetCtx = settingsActivityRef.get() != null ? settingsActivityRef.get() : dialogCtx;
                        MAIN_HANDLER.post(() -> GeniusBoardSettingsDialog.show(targetCtx, null, updateSummary));
                        return method.getReturnType() == boolean.class ? Boolean.TRUE : null;
                    }
            );
            clickField.set(pref, clickProxy);

            Method addPref = findMethod(prefScreen.getClass(), addPrefMethodName, prefClass);
            if (addPref == null) {
                Log.e(TAG, "Could not locate PreferenceGroup.addPreference: " + addPrefMethodName);
                return;
            }
            addPref.invoke(prefScreen, pref);
            Log.i(TAG, "Added native GeniusBoard LLM row to Gboard Settings (key=" + GENIUS_PREF_KEY + ")");
        } catch (Throwable t) {
            Log.e(TAG, "Failed to add native settings row", t);
        }
    }

    private static String buildSettingsRowSummary(Context ctx) {
        if (!GeniusBoardConfig.isEnabled(ctx)) {
            return "Disabled · Tap to configure";
        }
        String provider = GeniusBoardConfig.getProvider(ctx);
        String label = "gemini".equals(provider) ? "Gemini" : ("claude".equals(provider) ? "Claude" : "OpenAI");
        String model = GeniusBoardConfig.getModel(ctx);
        String mode = GeniusBoardConfig.getConnectionMode(ctx);
        String status;
        if ("local".equals(mode)) {
            status = "Local Termux";
        } else if (GeniusBoardConfig.hasDirectCredentials(ctx, provider)) {
            status = "Signed in";
        } else {
            status = "Tap to sign in";
        }
        return label + " · " + model + " · " + status;
    }

    private static Method findMethod(Class<?> cls, String name, Class<?>... params) {
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                Method m = cur.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                cur = cur.getSuperclass();
            }
        }
        return null;
    }

    private static Context findContextField(Object obj) {
        Class<?> cur = obj.getClass();
        while (cur != null && cur != Object.class) {
            for (Field f : cur.getDeclaredFields()) {
                if (Context.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    try {
                        Object val = f.get(obj);
                        if (val instanceof Context) return (Context) val;
                    } catch (Throwable ignored) {}
                }
            }
            cur = cur.getSuperclass();
        }
        return null;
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
        final String acMode = GeniusBoardConfig.getAutocorrectMode(appCtx);
        final String model = GeniusBoardConfig.getModel(appCtx);
        final boolean showBadge = GeniusBoardConfig.isShowAiBadge(appCtx);
        final String currentWord = extractTrailingWord(textBefore);

        EXECUTOR.execute(() -> {
            if (REQUEST_SEQ.get() != seq) return;
            GeniusBoardClient.SuggestResult res = GeniusBoardClient.suggest(
                    appCtx, textBefore, textAfter, currentWord, "both", false, ScreenContext.forPrompt(appCtx));
            if (REQUEST_SEQ.get() != seq) return;

            Log.i(TAG, "suggest ok=" + res.ok + " ms=" + res.latencyMs
                    + " completions=" + res.completions.size()
                    + " ac=" + (res.autocorrect != null)
                    + (res.error != null ? " err=" + res.error : ""));

            if (!res.ok) return;

            if (!res.completions.isEmpty()) {
                StringBuilder preview = new StringBuilder();
                for (int i = 0; i < Math.min(3, res.completions.size()); i++) {
                    if (i > 0) preview.append(", ");
                    preview.append(res.completions.get(i));
                }
                lastSuccessWallMs = System.currentTimeMillis();
                lastSuccessLatencyMs = res.latencyMs;
                lastSuccessModel = model;
                lastSuccessPreview = preview.toString();
            }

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
                    String repl = res.autocorrect.replacement;
                    actions.add(new CandidateAction(
                            ActionType.AUTOCORRECT,
                            showBadge ? ("✦ " + repl) : repl,
                            repl,
                            res.autocorrect.original
                    ));
                }

                for (String completion : res.completions) {
                    if (actions.size() >= 3) break;
                    if (completion == null) continue;
                    String trimmed = completion.trim();
                    if (trimmed.isEmpty()) continue;
                    String display = showBadge ? ("✦ " + trimmed) : trimmed;
                    actions.add(new CandidateAction(ActionType.COMPLETION, display, trimmed, null));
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
        if (holder == null || !holder.isShown() || holder.getVisibility() != View.VISIBLE) {
            Log.i(TAG, "skip inject: holder=" + (holder != null)
                    + " shown=" + (holder != null && holder.isShown())
                    + " vis=" + (holder != null ? holder.getVisibility() : -1));
            return;
        }
        if (!ensureHolderMethods(holder)) return;

        try {
            List<Object> nativeCandidates = new ArrayList<>(Math.min(3, actions.size()));
            int count = Math.min(3, actions.size());
            for (int i = 0; i < count; i++) {
                CandidateAction action = actions.get(i);
                Object builder = builderCtor.newInstance();
                fText.set(builder, action.displayText);
                fContentDesc.set(builder, action.text);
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
            Log.i(TAG, "injected " + nativeCandidates.size() + " native candidates");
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
}

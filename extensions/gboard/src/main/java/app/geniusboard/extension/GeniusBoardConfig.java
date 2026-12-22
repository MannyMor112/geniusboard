package app.geniusboard.extension;

import android.content.Context;
import android.content.SharedPreferences;

public final class GeniusBoardConfig {
    private static final String PREFS_NAME = "geniusboard_prefs";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_BACKEND_URL = "backend_url";
    private static final String KEY_PROVIDER = "provider";
    private static final String KEY_MODEL = "model";
    private static final String KEY_AUTOCORRECT_MODE = "autocorrect_mode";
    private static final String KEY_DEBOUNCE_MS = "debounce_ms";

    public static final String DEFAULT_BACKEND_URL = "http://127.0.0.1:8765";
    public static final String DEFAULT_PROVIDER = "openai";
    public static final String DEFAULT_MODEL = "gpt-6-luna";
    public static final String DEFAULT_AUTOCORRECT_MODE = "auto";
    public static final int DEFAULT_DEBOUNCE_MS = 180;

    private GeniusBoardConfig() {}

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static boolean isEnabled(Context context) {
        return prefs(context).getBoolean(KEY_ENABLED, true);
    }

    public static void setEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply();
    }

    public static String getBackendUrl(Context context) {
        String url = prefs(context).getString(KEY_BACKEND_URL, DEFAULT_BACKEND_URL);
        if (url == null || url.trim().isEmpty()) {
            return DEFAULT_BACKEND_URL;
        }
        url = url.trim();
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        return url;
    }

    public static void setBackendUrl(Context context, String url) {
        prefs(context).edit().putString(KEY_BACKEND_URL, url == null ? DEFAULT_BACKEND_URL : url.trim()).apply();
    }

    public static String getProvider(Context context) {
        String p = prefs(context).getString(KEY_PROVIDER, DEFAULT_PROVIDER);
        return (p == null || p.trim().isEmpty()) ? DEFAULT_PROVIDER : p.trim();
    }

    public static void setProvider(Context context, String provider) {
        prefs(context).edit().putString(KEY_PROVIDER, provider == null ? DEFAULT_PROVIDER : provider.trim()).apply();
    }

    public static String getModel(Context context) {
        String m = prefs(context).getString(KEY_MODEL, DEFAULT_MODEL);
        return (m == null || m.trim().isEmpty()) ? defaultModelForProvider(getProvider(context)) : m.trim();
    }

    public static void setModel(Context context, String model) {
        prefs(context).edit().putString(KEY_MODEL, model == null ? "" : model.trim()).apply();
    }

    public static String getAutocorrectMode(Context context) {
        String mode = prefs(context).getString(KEY_AUTOCORRECT_MODE, DEFAULT_AUTOCORRECT_MODE);
        return (mode == null || mode.trim().isEmpty()) ? DEFAULT_AUTOCORRECT_MODE : mode.trim();
    }

    public static void setAutocorrectMode(Context context, String mode) {
        prefs(context).edit().putString(KEY_AUTOCORRECT_MODE, mode == null ? DEFAULT_AUTOCORRECT_MODE : mode.trim()).apply();
    }

    public static int getDebounceMs(Context context) {
        int val = prefs(context).getInt(KEY_DEBOUNCE_MS, DEFAULT_DEBOUNCE_MS);
        return Math.max(50, Math.min(val, 1500));
    }

    public static void setDebounceMs(Context context, int ms) {
        prefs(context).edit().putInt(KEY_DEBOUNCE_MS, Math.max(50, Math.min(ms, 1500))).apply();
    }

    public static String defaultModelForProvider(String provider) {
        if ("claude".equalsIgnoreCase(provider)) return "claude-haiku-4-5";
        if ("gemini".equalsIgnoreCase(provider)) return "gemini-2.5-flash-lite";
        return "gpt-6-luna";
    }
}

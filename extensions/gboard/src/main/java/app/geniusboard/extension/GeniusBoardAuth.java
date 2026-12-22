package app.geniusboard.extension;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicLong;

public final class GeniusBoardAuth {
    private static final String TAG = "GeniusBoardAuth";

    public static final String OPENAI_CLIENT_ID = "app_EMoamEEZ73f0CkXaXp7hrann";
    public static final String OPENAI_TOKEN_URL = "https://auth.openai.com/oauth/token";
    public static final String OPENAI_DEVICE_USERCODE_URL = "https://auth.openai.com/api/accounts/deviceauth/usercode";
    public static final String OPENAI_DEVICE_TOKEN_URL = "https://auth.openai.com/api/accounts/deviceauth/token";
    public static final String OPENAI_DEVICE_VERIFY_URL = "https://auth.openai.com/codex/device";
    public static final String OPENAI_DEVICE_REDIRECT_URI = "https://auth.openai.com/deviceauth/callback";

    public static final String GEMINI_KEY_URL = "https://aistudio.google.com/apikey";
    public static final String CLAUDE_KEY_URL = "https://console.anthropic.com/settings/keys";

    private static final long DEVICE_AUTH_TIMEOUT_MS = 15 * 60 * 1000L;
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final AtomicLong AUTH_SESSION = new AtomicLong(0);
    private static final Object REFRESH_LOCK = new Object();
    private static final Object POLL_WAKE_LOCK = new Object();

    public interface DeviceAuthCallback {
        void onCodeReady(String userCode, String verifyUrl);
        void onSuccess(String message);
        void onError(String error);
    }

    private GeniusBoardAuth() {}

    public static void nudgeDevicePoll() {
        synchronized (POLL_WAKE_LOCK) {
            POLL_WAKE_LOCK.notifyAll();
        }
    }

    public static void cancelPendingSignIn() {
        AUTH_SESSION.incrementAndGet();
        nudgeDevicePoll();
    }

    public static void copyToClipboard(Context context, String label, String text) {
        if (context == null || text == null || text.isEmpty()) return;
        try {
            ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText(label, text));
            }
        } catch (Throwable t) {
            Log.w(TAG, "Clipboard copy failed", t);
        }
    }

    public static void openUrlInBrowser(Context context, String url) {
        if (context == null || url == null || url.trim().isEmpty()) return;
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            if (!(context instanceof Activity)) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }
            context.startActivity(intent);
        } catch (Throwable t) {
            Log.e(TAG, "Failed to open browser for URL: " + url, t);
        }
    }

    public static void startOpenAiDeviceSignIn(Context context, DeviceAuthCallback callback) {
        final Context appCtx = context.getApplicationContext();
        final long session = AUTH_SESSION.incrementAndGet();

        Thread t = new Thread(() -> {
            try {
                // Step 1: Request device authorization code
                JSONObject reqBody = new JSONObject();
                reqBody.put("client_id", OPENAI_CLIENT_ID);
                HttpResult ucRes = postJson(OPENAI_DEVICE_USERCODE_URL, reqBody.toString());
                if (ucRes.code < 200 || ucRes.code >= 300) {
                    if (AUTH_SESSION.get() != session) return;
                    postError(callback, "Device auth request failed (HTTP " + ucRes.code + "): " + truncate(ucRes.body, 180));
                    return;
                }

                JSONObject ucJson = new JSONObject(ucRes.body);
                String deviceAuthId = ucJson.optString("device_auth_id", "").trim();
                String userCode = ucJson.optString("user_code", "").trim();
                if (userCode.isEmpty()) {
                    userCode = ucJson.optString("usercode", "").trim();
                }
                int intervalSec = parseInterval(ucJson.optString("interval", "5"));

                if (deviceAuthId.isEmpty() || userCode.isEmpty()) {
                    if (AUTH_SESSION.get() != session) return;
                    postError(callback, "OpenAI device auth response omitted device_auth_id or user_code.");
                    return;
                }

                if (AUTH_SESSION.get() != session) return;

                final String finalCode = userCode;
                MAIN_HANDLER.post(() -> {
                    if (AUTH_SESSION.get() != session) return;
                    copyToClipboard(appCtx, "OpenAI sign-in code", finalCode);
                    if (callback != null) {
                        callback.onCodeReady(finalCode, OPENAI_DEVICE_VERIFY_URL);
                    }
                    openUrlInBrowser(context, OPENAI_DEVICE_VERIFY_URL);
                });

                // Step 2: Poll for approval
                long deadline = System.currentTimeMillis() + DEVICE_AUTH_TIMEOUT_MS;
                String authCode = null;
                String codeVerifier = null;

                while (System.currentTimeMillis() < deadline && AUTH_SESSION.get() == session) {
                    if (!waitForNextPoll(intervalSec * 1000L, session)) {
                        return;
                    }

                    JSONObject pollBody = new JSONObject();
                    pollBody.put("device_auth_id", deviceAuthId);
                    pollBody.put("user_code", userCode);
                    HttpResult pollRes;
                    try {
                        pollRes = postJson(OPENAI_DEVICE_TOKEN_URL, pollBody.toString());
                    } catch (IOException ioe) {
                        Log.w(TAG, "Device auth poll paused in background (will retry): " + ioe.getMessage());
                        continue;
                    }

                    if (AUTH_SESSION.get() != session) return;

                    if (pollRes.code >= 200 && pollRes.code < 300) {
                        JSONObject okJson = new JSONObject(pollRes.body);
                        authCode = okJson.optString("authorization_code", "").trim();
                        codeVerifier = okJson.optString("code_verifier", "").trim();
                        break;
                    }

                    if (pollRes.code == 403 || pollRes.code == 404 || pollRes.code == 429
                            || (pollRes.code >= 500 && pollRes.code <= 599)) {
                        // Still waiting for user approval, rate-limited, or transient server error
                        continue;
                    }

                    postError(callback, "Device auth failed (HTTP " + pollRes.code + "): " + truncate(pollRes.body, 180));
                    return;
                }

                if (AUTH_SESSION.get() != session) return;

                if (authCode == null || authCode.isEmpty() || codeVerifier == null || codeVerifier.isEmpty()) {
                    postError(callback, "Sign-in timed out after 15 minutes. Please try again.");
                    return;
                }

                // Step 3: Exchange authorization code + verifier for OAuth tokens
                String formBody = "grant_type=authorization_code"
                        + "&client_id=" + urlEncode(OPENAI_CLIENT_ID)
                        + "&code=" + urlEncode(authCode)
                        + "&code_verifier=" + urlEncode(codeVerifier)
                        + "&redirect_uri=" + urlEncode(OPENAI_DEVICE_REDIRECT_URI);

                JSONObject tokenJson;
                try {
                    tokenJson = postFormJson(OPENAI_TOKEN_URL, formBody);
                } catch (IOException firstIo) {
                    Log.w(TAG, "Token exchange transient IO error, retrying once: " + firstIo.getMessage());
                    if (!waitForNextPoll(1500L, session)) {
                        return;
                    }
                    tokenJson = postFormJson(OPENAI_TOKEN_URL, formBody);
                }
                String accessToken = tokenJson.optString("access_token", "");
                String refreshToken = tokenJson.optString("refresh_token", "");
                String idToken = tokenJson.optString("id_token", "");
                long expiresIn = tokenJson.optLong("expires_in", 3600L);
                if (accessToken.isEmpty()) {
                    postError(callback, "Token response did not include access_token.");
                    return;
                }

                String accountId = extractAccountIdFromJwt(idToken);
                if (accountId.isEmpty()) {
                    accountId = extractAccountIdFromJwt(accessToken);
                }

                long expiresAt = System.currentTimeMillis() + Math.max(60L, expiresIn) * 1000L;
                GeniusBoardConfig.saveOpenAiOAuth(appCtx, accessToken, refreshToken, accountId, expiresAt);
                GeniusBoardConfig.setConnectionMode(appCtx, "direct");
                GeniusBoardConfig.setProvider(appCtx, "openai");
                postSuccess(callback, "Signed in with OpenAI (ChatGPT)!");
            } catch (Throwable err) {
                if (AUTH_SESSION.get() != session) return;
                Log.e(TAG, "OpenAI device sign-in failed", err);
                postError(callback, "OpenAI sign-in failed: " + (err.getMessage() == null ? err.toString() : err.getMessage()));
            }
        }, "geniusboard-device-auth");
        t.start();
    }

    public static String ensureValidOpenAiToken(Context context, boolean forceRefresh) {
        if (context == null) return null;
        Context appCtx = context.getApplicationContext();
        String accessToken = GeniusBoardConfig.getOpenAiAccessToken(appCtx);
        String refreshToken = GeniusBoardConfig.getOpenAiRefreshToken(appCtx);
        long expiresAt = GeniusBoardConfig.getOpenAiExpiresAt(appCtx);

        if (!forceRefresh && accessToken != null && !accessToken.isEmpty()
                && (expiresAt <= 0 || System.currentTimeMillis() < expiresAt - 60_000L)) {
            return accessToken;
        }

        if (refreshToken == null || refreshToken.isEmpty()) {
            return forceRefresh ? null : accessToken;
        }

        synchronized (REFRESH_LOCK) {
            String currentAccess = GeniusBoardConfig.getOpenAiAccessToken(appCtx);
            long currentExp = GeniusBoardConfig.getOpenAiExpiresAt(appCtx);
            if (!forceRefresh && currentAccess != null && !currentAccess.isEmpty()
                    && (currentExp <= 0 || System.currentTimeMillis() < currentExp - 60_000L)) {
                return currentAccess;
            }
            String currentRefresh = GeniusBoardConfig.getOpenAiRefreshToken(appCtx);
            if (currentRefresh == null || currentRefresh.isEmpty()) {
                return forceRefresh ? null : currentAccess;
            }

            try {
                String formBody = "grant_type=refresh_token"
                        + "&client_id=" + urlEncode(OPENAI_CLIENT_ID)
                        + "&refresh_token=" + urlEncode(currentRefresh);
                JSONObject tokenJson = postFormJson(OPENAI_TOKEN_URL, formBody);
                String newAccess = tokenJson.optString("access_token", "");
                if (newAccess.isEmpty()) {
                    return forceRefresh ? null : currentAccess;
                }
                String newRefresh = tokenJson.optString("refresh_token", currentRefresh);
                String idToken = tokenJson.optString("id_token", "");
                long expiresIn = tokenJson.optLong("expires_in", 3600L);

                String accountId = extractAccountIdFromJwt(idToken);
                if (accountId.isEmpty()) {
                    accountId = extractAccountIdFromJwt(newAccess);
                }
                if (accountId.isEmpty()) {
                    accountId = GeniusBoardConfig.getOpenAiAccountId(appCtx);
                }
                long newExpiresAt = System.currentTimeMillis() + Math.max(60L, expiresIn) * 1000L;
                GeniusBoardConfig.saveOpenAiOAuth(appCtx, newAccess, newRefresh, accountId, newExpiresAt);
                return newAccess;
            } catch (Throwable t) {
                Log.e(TAG, "Failed to refresh OpenAI OAuth token", t);
                return forceRefresh ? null : currentAccess;
            }
        }
    }

    private static int parseInterval(String raw) {
        try {
            int v = Integer.parseInt(raw.trim());
            return Math.max(3, Math.min(v, 15));
        } catch (Throwable ignored) {
            return 5;
        }
    }

    private static boolean waitForNextPoll(long totalMs, long session) {
        synchronized (POLL_WAKE_LOCK) {
            if (AUTH_SESSION.get() != session) return false;
            try {
                POLL_WAKE_LOCK.wait(Math.max(50L, totalMs));
            } catch (InterruptedException e) {
                return false;
            }
            return AUTH_SESSION.get() == session;
        }
    }

    private static final class HttpResult {
        final int code;
        final String body;

        HttpResult(int code, String body) {
            this.code = code;
            this.body = body;
        }
    }

    private static HttpResult postJson(String urlStr, String jsonBody) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(10_000);
            conn.setReadTimeout(15_000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Accept", "application/json");
            byte[] payload = jsonBody.getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
            }
            int code = conn.getResponseCode();
            String resp = readAll(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
            return new HttpResult(code, resp);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static JSONObject postFormJson(String urlStr, String formBody) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(10_000);
            conn.setReadTimeout(15_000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            conn.setRequestProperty("Accept", "application/json");
            byte[] payload = formBody.getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
            }
            int code = conn.getResponseCode();
            String resp = readAll(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
            if (code < 200 || code >= 300) {
                throw new Exception("HTTP " + code + ": " + truncate(resp, 200));
            }
            return new JSONObject(resp);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String extractAccountIdFromJwt(String jwt) {
        if (jwt == null || jwt.isEmpty()) return "";
        try {
            String[] parts = jwt.split("\\.");
            if (parts.length < 2) return "";
            byte[] decoded = Base64.decode(parts[1], Base64.URL_SAFE | Base64.NO_WRAP);
            JSONObject payload = new JSONObject(new String(decoded, StandardCharsets.UTF_8));
            JSONObject authObj = payload.optJSONObject("https://api.openai.com/auth");
            if (authObj != null) {
                return authObj.optString("chatgpt_account_id", "");
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private static String urlEncode(String s) throws Exception {
        return URLEncoder.encode(s, "UTF-8");
    }

    private static String readAll(InputStream is) throws Exception {
        if (is == null) return "";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line);
            }
        }
        return sb.toString();
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static void postSuccess(DeviceAuthCallback cb, String msg) {
        if (cb != null) MAIN_HANDLER.post(() -> cb.onSuccess(msg));
    }

    private static void postError(DeviceAuthCallback cb, String err) {
        if (cb != null) MAIN_HANDLER.post(() -> cb.onError(err));
    }
}

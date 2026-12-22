package app.geniusboard.extension;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

public final class GeniusBoardAuth {
    private static final String TAG = "GeniusBoardAuth";

    public static final String OPENAI_CLIENT_ID = "app_EMoamEEZ73f0CkXaXp7hrann";
    public static final String OPENAI_AUTH_URL = "https://auth.openai.com/oauth/authorize";
    public static final String OPENAI_TOKEN_URL = "https://auth.openai.com/oauth/token";
    public static final int OPENAI_CALLBACK_PORT = 1455;
    public static final String OPENAI_REDIRECT_URI = "http://localhost:1455/auth/callback";

    public static final String GEMINI_KEY_URL = "https://aistudio.google.com/apikey";
    public static final String CLAUDE_KEY_URL = "https://console.anthropic.com/settings/keys";

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final AtomicReference<ServerSocket> ACTIVE_SERVER = new AtomicReference<>(null);
    private static final Object REFRESH_LOCK = new Object();

    public interface AuthCallback {
        void onSuccess(String message);
        void onError(String error);
    }

    private GeniusBoardAuth() {}

    public static void cancelPendingSignIn() {
        ServerSocket prev = ACTIVE_SERVER.getAndSet(null);
        if (prev != null) {
            try {
                prev.close();
            } catch (Throwable ignored) {}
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

    public static void startOpenAiSignIn(Context context, AuthCallback callback) {
        final Context appCtx = context.getApplicationContext();
        cancelPendingSignIn();

        final String codeVerifier = generateRandomBase64Url(32);
        final String codeChallenge;
        final String state = generateRandomBase64Url(16);
        final String authUrl;
        try {
            codeChallenge = sha256Base64Url(codeVerifier);
            authUrl = OPENAI_AUTH_URL
                    + "?response_type=code"
                    + "&client_id=" + urlEncode(OPENAI_CLIENT_ID)
                    + "&redirect_uri=" + urlEncode(OPENAI_REDIRECT_URI)
                    + "&scope=" + urlEncode("openid profile email offline_access")
                    + "&code_challenge=" + urlEncode(codeChallenge)
                    + "&code_challenge_method=S256"
                    + "&state=" + urlEncode(state)
                    + "&id_token_add_organizations=true"
                    + "&codex_cli_simplified_flow=true"
                    + "&originator=codex_cli_rs";
        } catch (Exception e) {
            postError(callback, "Failed to build OpenAI OAuth URL: " + e.getMessage());
            return;
        }

        Thread t = new Thread(() -> {
            ServerSocket server = null;
            try {
                server = new ServerSocket();
                server.setReuseAddress(true);
                server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), OPENAI_CALLBACK_PORT));
                server.setSoTimeout(180_000);
                ACTIVE_SERVER.set(server);

                // Launch browser only after loopback listener is bound
                MAIN_HANDLER.post(() -> openUrlInBrowser(context, authUrl));

                long deadline = System.currentTimeMillis() + 180_000L;
                String code = null;
                String authError = null;

                while (System.currentTimeMillis() < deadline) {
                    Socket client;
                    try {
                        client = server.accept();
                    } catch (SocketTimeoutException ste) {
                        throw new Exception("Sign-in timed out. Please try again.");
                    }
                    try {
                        client.setSoTimeout(5000);
                        BufferedReader reader = new BufferedReader(
                                new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII));
                        String requestLine = reader.readLine();
                        if (requestLine == null || requestLine.trim().isEmpty()) {
                            continue;
                        }
                        // Drain request headers
                        String header;
                        while ((header = reader.readLine()) != null && !header.isEmpty()) {
                            // skip
                        }

                        String[] parts = requestLine.split(" ");
                        String target = parts.length >= 2 ? parts[1] : "/";
                        if (!target.startsWith("/auth/callback")) {
                            writeHttpResponse(client.getOutputStream(), 404, "Not Found",
                                    "<!doctype html><html><body>Not found</body></html>");
                            continue;
                        }

                        int qIdx = target.indexOf('?');
                        Map<String, String> params = qIdx >= 0
                                ? parseQuery(target.substring(qIdx + 1))
                                : new HashMap<>();

                        String returnedState = params.get("state");
                        if (!state.equals(returnedState)) {
                            writeHttpResponse(client.getOutputStream(), 400, "Bad Request",
                                    "<!doctype html><html><body><h2>State mismatch</h2><p>Please retry sign-in from Gboard Settings.</p></body></html>");
                            authError = "OAuth state mismatch. Please retry.";
                            break;
                        }

                        String err = params.get("error");
                        if (err != null && !err.isEmpty()) {
                            String errDesc = params.get("error_description");
                            writeHttpResponse(client.getOutputStream(), 400, "Bad Request",
                                    "<!doctype html><html><body><h2>Sign-in cancelled</h2><p>You can return to Gboard Settings.</p></body></html>");
                            authError = errDesc != null && !errDesc.isEmpty() ? errDesc : err;
                            break;
                        }

                        code = params.get("code");
                        if (code == null || code.isEmpty()) {
                            writeHttpResponse(client.getOutputStream(), 400, "Bad Request",
                                    "<!doctype html><html><body><h2>Missing code</h2></body></html>");
                            authError = "OAuth callback omitted authorization code.";
                            break;
                        }

                        writeHttpResponse(client.getOutputStream(), 200, "OK",
                                "<!doctype html><html><body style='font-family:sans-serif;text-align:center;padding:48px'><h2>Signed in to GeniusBoard</h2><p>You can return to Gboard Settings now.</p></body></html>");
                        break;
                    } finally {
                        try {
                            client.close();
                        } catch (Throwable ignored) {}
                    }
                }

                if (authError != null) {
                    postError(callback, authError);
                    return;
                }
                if (code == null || code.isEmpty()) {
                    postError(callback, "Sign-in cancelled or timed out.");
                    return;
                }

                String formBody = "grant_type=authorization_code"
                        + "&client_id=" + urlEncode(OPENAI_CLIENT_ID)
                        + "&code=" + urlEncode(code)
                        + "&code_verifier=" + urlEncode(codeVerifier)
                        + "&redirect_uri=" + urlEncode(OPENAI_REDIRECT_URI);

                JSONObject tokenJson = postFormJson(OPENAI_TOKEN_URL, formBody);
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
                postSuccess(callback, "Signed in with OpenAI (ChatGPT). Direct HTTPS mode enabled.");
            } catch (Throwable err) {
                if (ACTIVE_SERVER.get() != server && server != null && server.isClosed()) {
                    // Superseded by another sign-in attempt; ignore silently
                    return;
                }
                Log.e(TAG, "OpenAI OAuth sign-in failed", err);
                postError(callback, "OpenAI sign-in failed: " + (err.getMessage() == null ? err.toString() : err.getMessage()));
            } finally {
                if (server != null) {
                    ACTIVE_SERVER.compareAndSet(server, null);
                    try {
                        server.close();
                    } catch (Throwable ignored) {}
                }
            }
        }, "geniusboard-oauth");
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
            // Re-check inside lock in case another thread already refreshed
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

    private static JSONObject postFormJson(String urlStr, String formBody) throws Exception {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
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
                throw new Exception("HTTP " + code + ": " + resp);
            }
            return new JSONObject(resp);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static void writeHttpResponse(OutputStream os, int statusCode, String statusText, String html) throws Exception {
        byte[] body = html.getBytes(StandardCharsets.UTF_8);
        String headers = "HTTP/1.1 " + statusCode + " " + statusText + "\r\n"
                + "Content-Type: text/html; charset=utf-8\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Connection: close\r\n\r\n";
        os.write(headers.getBytes(StandardCharsets.US_ASCII));
        os.write(body);
        os.flush();
    }

    private static Map<String, String> parseQuery(String query) throws Exception {
        Map<String, String> map = new HashMap<>();
        if (query == null || query.isEmpty()) return map;
        String[] pairs = query.split("&");
        for (String pair : pairs) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                String k = URLDecoder.decode(pair.substring(0, eq), "UTF-8");
                String v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                map.put(k, v);
            }
        }
        return map;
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

    private static String generateRandomBase64Url(int byteLen) {
        byte[] buf = new byte[byteLen];
        new SecureRandom().nextBytes(buf);
        return Base64.encodeToString(buf, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    private static String sha256Base64Url(String input) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(input.getBytes(StandardCharsets.US_ASCII));
        return Base64.encodeToString(digest, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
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

    private static void postSuccess(AuthCallback cb, String msg) {
        if (cb != null) MAIN_HANDLER.post(() -> cb.onSuccess(msg));
    }

    private static void postError(AuthCallback cb, String err) {
        if (cb != null) MAIN_HANDLER.post(() -> cb.onError(err));
    }
}

package app.geniusboard.extension;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public final class GeniusBoardClient {

    public static final class Autocorrect {
        public final String original;
        public final String replacement;

        public Autocorrect(String original, String replacement) {
            this.original = original;
            this.replacement = replacement;
        }
    }

    public static final class SuggestResult {
        public final boolean ok;
        public final Autocorrect autocorrect;
        public final List<String> completions;
        public final long latencyMs;
        public final String error;

        public SuggestResult(boolean ok, Autocorrect autocorrect, List<String> completions, long latencyMs, String error) {
            this.ok = ok;
            this.autocorrect = autocorrect;
            this.completions = completions;
            this.latencyMs = latencyMs;
            this.error = error;
        }
    }

    private GeniusBoardClient() {}

    public static SuggestResult suggest(
            String baseUrl,
            String provider,
            String model,
            String textBefore,
            String textAfter,
            String currentWord,
            String mode
    ) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(baseUrl + "/suggest");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(1500);
            conn.setReadTimeout(4500);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Accept", "application/json");

            JSONObject body = new JSONObject();
            body.put("textBefore", textBefore == null ? "" : textBefore);
            body.put("textAfter", textAfter == null ? "" : textAfter);
            body.put("currentWord", currentWord == null ? "" : currentWord);
            body.put("mode", mode == null ? "both" : mode);
            body.put("provider", provider);
            body.put("model", model);
            body.put("maxCompletions", 3);

            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
            }

            int code = conn.getResponseCode();
            String resp = readAll(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
            if (code < 200 || code >= 300) {
                return new SuggestResult(false, null, new ArrayList<>(), 0, "HTTP " + code + ": " + resp);
            }

            JSONObject json = new JSONObject(resp);
            boolean ok = json.optBoolean("ok", false);
            long latencyMs = json.optLong("latencyMs", 0);

            Autocorrect ac = null;
            JSONObject acObj = json.optJSONObject("autocorrect");
            if (acObj != null) {
                String orig = acObj.optString("original", "");
                String repl = acObj.optString("replacement", "");
                if (!orig.isEmpty() && !repl.isEmpty() && !orig.equals(repl)) {
                    ac = new Autocorrect(orig, repl);
                }
            }

            List<String> completions = new ArrayList<>();
            JSONArray arr = json.optJSONArray("completions");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    String item = arr.optString(i, "").trim();
                    if (!item.isEmpty()) {
                        completions.add(item);
                    }
                }
            }

            return new SuggestResult(ok, ac, completions, latencyMs, json.optString("error", null));
        } catch (Exception e) {
            return new SuggestResult(false, null, new ArrayList<>(), 0, e.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static String checkHealth(String baseUrl) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(baseUrl + "/health");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(1500);
            conn.setReadTimeout(2000);
            int code = conn.getResponseCode();
            String resp = readAll(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
            if (code < 200 || code >= 300) {
                return "Error HTTP " + code + ": " + resp;
            }
            JSONObject json = new JSONObject(resp);
            String defProvider = json.optString("defaultProvider", "?");
            String defModel = json.optString("defaultModel", "?");
            JSONObject providers = json.optJSONObject("providers");
            StringBuilder sb = new StringBuilder();
            sb.append("Connected! Default: ").append(defProvider).append(" (").append(defModel).append(")");
            if (providers != null) {
                for (String key : new String[]{"openai", "claude", "gemini"}) {
                    JSONObject p = providers.optJSONObject(key);
                    if (p != null) {
                        sb.append("\n• ").append(key).append(": ")
                                .append(p.optBoolean("configured") ? p.optString("authMode", "ok") : "not logged in");
                    }
                }
            }
            return sb.toString();
        } catch (Exception e) {
            return "Offline (" + baseUrl + "): " + e.getMessage();
        } finally {
            if (conn != null) conn.disconnect();
        }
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
}

package app.geniusboard.extension;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class GeniusBoardSettingsDialog {
    private static final List<String> PROVIDERS = Arrays.asList("openai", "gemini", "claude");
    private static final List<String> CONNECTION_MODE_VALUES = Arrays.asList("direct", "local");
    private static final List<String> CONNECTION_MODE_LABELS = Arrays.asList(
            "direct (Built-in — no Termux needed)",
            "local (Termux 127.0.0.1:8765)"
    );
    private static final List<String> AUTOCORRECT_MODES = Arrays.asList("auto", "suggest", "off");
    private static final ExecutorService IO_EXECUTOR = Executors.newSingleThreadExecutor();
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    private GeniusBoardSettingsDialog() {}

    public static void show(Context context, IBinder windowToken, Runnable onSaved) {
        final Context appCtx = context.getApplicationContext();

        ScrollView scrollView = new ScrollView(context);
        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(context, 18);
        root.setPadding(pad, pad, pad, pad);
        scrollView.addView(root);

        CheckBox enabledCheck = new CheckBox(context);
        enabledCheck.setText("Enable GeniusBoard LLM");
        enabledCheck.setChecked(GeniusBoardConfig.isEnabled(appCtx));
        root.addView(enabledCheck);

        // Connection Mode
        root.addView(makeLabel(context, "Connection Mode"));
        Spinner modeSpinner = new Spinner(context);
        modeSpinner.setAdapter(new ArrayAdapter<>(
                context, android.R.layout.simple_spinner_dropdown_item, CONNECTION_MODE_LABELS));
        int mIdx = CONNECTION_MODE_VALUES.indexOf(GeniusBoardConfig.getConnectionMode(appCtx));
        modeSpinner.setSelection(Math.max(0, mIdx));
        root.addView(modeSpinner);

        // Provider
        root.addView(makeLabel(context, "LLM Provider"));
        Spinner providerSpinner = new Spinner(context);
        providerSpinner.setAdapter(new ArrayAdapter<>(
                context, android.R.layout.simple_spinner_dropdown_item, PROVIDERS));
        final String[] activeProvider = {GeniusBoardConfig.getProvider(appCtx)};
        int pIdx = PROVIDERS.indexOf(activeProvider[0]);
        providerSpinner.setSelection(Math.max(0, pIdx));
        root.addView(providerSpinner);

        // Account / Sign-In Card
        LinearLayout authCard = new LinearLayout(context);
        authCard.setOrientation(LinearLayout.VERTICAL);
        int cardPad = dp(context, 12);
        authCard.setPadding(cardPad, cardPad, cardPad, cardPad);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(Color.parseColor("#141A73E8"));
        cardBg.setStroke(dp(context, 1), Color.parseColor("#441A73E8"));
        cardBg.setCornerRadius(dp(context, 10));
        authCard.setBackground(cardBg);
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cardLp.topMargin = dp(context, 10);
        cardLp.bottomMargin = dp(context, 6);
        root.addView(authCard, cardLp);

        TextView authStatusText = new TextView(context);
        authStatusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        authCard.addView(authStatusText);

        LinearLayout authBtnRow = new LinearLayout(context);
        authBtnRow.setOrientation(LinearLayout.HORIZONTAL);
        authBtnRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(context, 8);
        authCard.addView(authBtnRow, rowLp);

        Button signInBtn = new Button(context);
        LinearLayout.LayoutParams signInLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        authBtnRow.addView(signInBtn, signInLp);

        Button signOutBtn = new Button(context);
        signOutBtn.setText("Sign out");
        authBtnRow.addView(signOutBtn);

        TextView apiKeyLabel = makeLabel(context, "API Key (per provider)");
        authCard.addView(apiKeyLabel);

        EditText apiKeyInput = new EditText(context);
        apiKeyInput.setSingleLine(true);
        apiKeyInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        apiKeyInput.setText(GeniusBoardConfig.getApiKey(appCtx, activeProvider[0]));
        authCard.addView(apiKeyInput);

        // Model Preset Picker + editable Model ID
        root.addView(makeLabel(context, "Model Preset"));
        Spinner modelPresetSpinner = new Spinner(context);
        root.addView(modelPresetSpinner);

        root.addView(makeLabel(context, "Model ID (custom allowed)"));
        EditText modelInput = new EditText(context);
        modelInput.setText(GeniusBoardConfig.getModel(appCtx));
        modelInput.setSingleLine(true);
        root.addView(modelInput);

        // Autocorrect & Debounce
        root.addView(makeLabel(context, "Autocorrect Mode"));
        Spinner acSpinner = new Spinner(context);
        acSpinner.setAdapter(new ArrayAdapter<>(
                context, android.R.layout.simple_spinner_dropdown_item, AUTOCORRECT_MODES));
        int acIdx = AUTOCORRECT_MODES.indexOf(GeniusBoardConfig.getAutocorrectMode(appCtx));
        acSpinner.setSelection(Math.max(0, acIdx));
        root.addView(acSpinner);

        root.addView(makeLabel(context, "Debounce (ms)"));
        EditText debounceInput = new EditText(context);
        debounceInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        debounceInput.setText(String.valueOf(GeniusBoardConfig.getDebounceMs(appCtx)));
        debounceInput.setSingleLine(true);
        root.addView(debounceInput);

        // Local Backend URL
        root.addView(makeLabel(context, "Local Backend URL (for local mode / fallback)"));
        EditText urlInput = new EditText(context);
        urlInput.setText(GeniusBoardConfig.getBackendUrl(appCtx));
        urlInput.setSingleLine(true);
        root.addView(urlInput);

        TextView statusText = new TextView(context);
        statusText.setPadding(0, dp(context, 10), 0, dp(context, 6));
        statusText.setText("Tap 'Test Live Suggestions' to verify provider auth and latency.");
        root.addView(statusText);

        final Runnable refreshAuthUi = () -> {
            String prov = activeProvider[0];
            String savedKey = GeniusBoardConfig.getApiKey(appCtx, prov);
            if ("openai".equals(prov)) {
                boolean oauthSignedIn = GeniusBoardConfig.isOpenAiSignedIn(appCtx);
                if (!savedKey.isEmpty()) {
                    authStatusText.setText("✓ OpenAI API key saved (direct HTTPS)");
                    authStatusText.setTextColor(Color.parseColor("#1E8E3E"));
                } else if (oauthSignedIn) {
                    authStatusText.setText("✓ Signed in with OpenAI (ChatGPT OAuth)");
                    authStatusText.setTextColor(Color.parseColor("#1E8E3E"));
                } else {
                    authStatusText.setText("Not signed in — tap below for one-tap ChatGPT login");
                    authStatusText.setTextColor(Color.parseColor("#D93025"));
                }
                signInBtn.setText(oauthSignedIn ? "Re-sign in (OpenAI)" : "Sign in with OpenAI");
                signOutBtn.setVisibility(oauthSignedIn ? View.VISIBLE : View.GONE);
                apiKeyInput.setHint("Optional if signed in with ChatGPT OAuth");
            } else if ("gemini".equals(prov)) {
                if (!savedKey.isEmpty()) {
                    authStatusText.setText("✓ Gemini API key saved (direct HTTPS)");
                    authStatusText.setTextColor(Color.parseColor("#1E8E3E"));
                } else {
                    authStatusText.setText("No Gemini API key yet — tap below to get one");
                    authStatusText.setTextColor(Color.parseColor("#D93025"));
                }
                signInBtn.setText("Sign in / Get Gemini Key");
                signOutBtn.setVisibility(View.GONE);
                apiKeyInput.setHint("Paste Gemini API key (AIza...)");
            } else {
                if (!savedKey.isEmpty()) {
                    authStatusText.setText("✓ Claude API key saved (direct HTTPS)");
                    authStatusText.setTextColor(Color.parseColor("#1E8E3E"));
                } else {
                    authStatusText.setText("No Claude API key yet — tap below to get one");
                    authStatusText.setTextColor(Color.parseColor("#D93025"));
                }
                signInBtn.setText("Sign in / Get Claude Key");
                signOutBtn.setVisibility(View.GONE);
                apiKeyInput.setHint("Paste Anthropic API key (sk-ant-...)");
            }
        };

        final boolean[] suppressPresetSelect = {true};
        final Runnable refreshPresetSpinner = () -> {
            String prov = activeProvider[0];
            String[] presets = GeniusBoardConfig.getPresetModels(prov);
            suppressPresetSelect[0] = true;
            modelPresetSpinner.setAdapter(new ArrayAdapter<>(
                    context, android.R.layout.simple_spinner_dropdown_item, presets));
            String currentModel = modelInput.getText().toString().trim();
            int matchIdx = 0;
            for (int i = 0; i < presets.length; i++) {
                if (presets[i].equals(currentModel)) {
                    matchIdx = i;
                    break;
                }
            }
            modelPresetSpinner.setSelection(matchIdx);
        };

        modelPresetSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (suppressPresetSelect[0]) {
                    suppressPresetSelect[0] = false;
                    return;
                }
                String[] presets = GeniusBoardConfig.getPresetModels(activeProvider[0]);
                if (position >= 0 && position < presets.length) {
                    modelInput.setText(presets[position]);
                }
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {}
        });

        signInBtn.setOnClickListener(v -> {
            String prov = activeProvider[0];
            if ("openai".equals(prov)) {
                statusText.setText("Opening browser for OpenAI sign-in... Return here after approving.");
                authStatusText.setText("Waiting for OpenAI browser sign-in...");
                authStatusText.setTextColor(Color.parseColor("#E37400"));
                GeniusBoardAuth.startOpenAiSignIn(context, new GeniusBoardAuth.AuthCallback() {
                    @Override
                    public void onSuccess(String message) {
                        modeSpinner.setSelection(0);
                        statusText.setText(message);
                        refreshAuthUi.run();
                    }

                    @Override
                    public void onError(String error) {
                        statusText.setText(error);
                        refreshAuthUi.run();
                    }
                });
            } else if ("gemini".equals(prov)) {
                GeniusBoardAuth.openUrlInBrowser(context, GeniusBoardAuth.GEMINI_KEY_URL);
                statusText.setText("Opened Google AI Studio — copy your key and paste it into API Key above.");
            } else {
                GeniusBoardAuth.openUrlInBrowser(context, GeniusBoardAuth.CLAUDE_KEY_URL);
                statusText.setText("Opened Anthropic Console — copy your key and paste it into API Key above.");
            }
        });

        signOutBtn.setOnClickListener(v -> {
            GeniusBoardConfig.clearOpenAiAuth(appCtx);
            statusText.setText("Signed out of OpenAI OAuth.");
            refreshAuthUi.run();
        });

        final boolean[] initialProviderSelection = {true};
        providerSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (initialProviderSelection[0]) {
                    initialProviderSelection[0] = false;
                    return;
                }
                // Persist typed API key for previous provider before switching
                GeniusBoardConfig.setApiKey(appCtx, activeProvider[0], apiKeyInput.getText().toString());
                String nextProvider = PROVIDERS.get(position);
                activeProvider[0] = nextProvider;
                apiKeyInput.setText(GeniusBoardConfig.getApiKey(appCtx, nextProvider));
                modelInput.setText(GeniusBoardConfig.defaultModelForProvider(nextProvider));
                refreshAuthUi.run();
                refreshPresetSpinner.run();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {}
        });

        refreshAuthUi.run();
        refreshPresetSpinner.run();

        Runnable persistForm = () -> {
            GeniusBoardConfig.setEnabled(appCtx, enabledCheck.isChecked());
            GeniusBoardConfig.setConnectionMode(appCtx,
                    CONNECTION_MODE_VALUES.get(modeSpinner.getSelectedItemPosition()));
            String prov = PROVIDERS.get(providerSpinner.getSelectedItemPosition());
            GeniusBoardConfig.setProvider(appCtx, prov);
            GeniusBoardConfig.setApiKey(appCtx, prov, apiKeyInput.getText().toString());
            GeniusBoardConfig.setModel(appCtx, modelInput.getText().toString());
            GeniusBoardConfig.setAutocorrectMode(appCtx,
                    AUTOCORRECT_MODES.get(acSpinner.getSelectedItemPosition()));
            GeniusBoardConfig.setBackendUrl(appCtx, urlInput.getText().toString());
            try {
                GeniusBoardConfig.setDebounceMs(appCtx,
                        Integer.parseInt(debounceInput.getText().toString().trim()));
            } catch (NumberFormatException ignored) {}
        };

        Button testBtn = new Button(context);
        testBtn.setText("Test Live Suggestions");
        testBtn.setOnClickListener(v -> {
            persistForm.run();
            refreshAuthUi.run();
            statusText.setText("Testing live autocomplete...");
            IO_EXECUTOR.execute(() -> {
                String res = GeniusBoardClient.testLiveConnection(appCtx);
                MAIN_HANDLER.post(() -> statusText.setText(res));
            });
        });
        root.addView(testBtn);

        AlertDialog dialog = new AlertDialog.Builder(context)
                .setTitle("GeniusBoard LLM Settings")
                .setView(scrollView)
                .setPositiveButton("Save", (d, which) -> {
                    persistForm.run();
                    if (onSaved != null) onSaved.run();
                })
                .setNegativeButton("Cancel", null)
                .create();

        if (windowToken != null) {
            Window window = dialog.getWindow();
            if (window != null) {
                WindowManager.LayoutParams lp = window.getAttributes();
                lp.token = windowToken;
                lp.type = WindowManager.LayoutParams.TYPE_APPLICATION_ATTACHED_DIALOG;
                window.setAttributes(lp);
                window.addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
            }
        }
        dialog.show();
    }

    private static TextView makeLabel(Context context, String text) {
        TextView tv = new TextView(context);
        tv.setText(text);
        tv.setPadding(0, dp(context, 10), 0, dp(context, 2));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        return tv;
    }

    private static int dp(Context context, int value) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, context.getResources().getDisplayMetrics());
    }
}

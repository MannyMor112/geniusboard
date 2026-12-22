package app.geniusboard.extension;

import android.app.AlertDialog;
import android.content.Context;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.text.InputType;
import android.util.TypedValue;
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
import java.util.concurrent.Executors;

public final class GeniusBoardSettingsDialog {
    private static final List<String> PROVIDERS = Arrays.asList("openai", "gemini", "claude");
    private static final List<String> AUTOCORRECT_MODES = Arrays.asList("auto", "suggest", "off");

    private GeniusBoardSettingsDialog() {}

    public static void show(Context context, IBinder windowToken, Runnable onSaved) {
        Context appCtx = context.getApplicationContext();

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

        root.addView(makeLabel(context, "Local Backend URL (Termux/proot)"));
        EditText urlInput = new EditText(context);
        urlInput.setText(GeniusBoardConfig.getBackendUrl(appCtx));
        urlInput.setSingleLine(true);
        root.addView(urlInput);

        root.addView(makeLabel(context, "LLM Provider"));
        Spinner providerSpinner = new Spinner(context);
        ArrayAdapter<String> providerAdapter = new ArrayAdapter<>(
                context, android.R.layout.simple_spinner_dropdown_item, PROVIDERS);
        providerSpinner.setAdapter(providerAdapter);
        int pIdx = PROVIDERS.indexOf(GeniusBoardConfig.getProvider(appCtx));
        providerSpinner.setSelection(Math.max(0, pIdx));
        root.addView(providerSpinner);

        root.addView(makeLabel(context, "Model ID (e.g. gpt-6-luna, gemini-2.5-flash-lite, claude-haiku-4-5)"));
        EditText modelInput = new EditText(context);
        modelInput.setText(GeniusBoardConfig.getModel(appCtx));
        modelInput.setSingleLine(true);
        root.addView(modelInput);

        final boolean[] initialSelection = {true};
        providerSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (initialSelection[0]) {
                    initialSelection[0] = false;
                    return;
                }
                String chosen = PROVIDERS.get(position);
                modelInput.setText(GeniusBoardConfig.defaultModelForProvider(chosen));
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {}
        });

        root.addView(makeLabel(context, "Autocorrect Mode"));
        Spinner acSpinner = new Spinner(context);
        ArrayAdapter<String> acAdapter = new ArrayAdapter<>(
                context, android.R.layout.simple_spinner_dropdown_item, AUTOCORRECT_MODES);
        acSpinner.setAdapter(acAdapter);
        int acIdx = AUTOCORRECT_MODES.indexOf(GeniusBoardConfig.getAutocorrectMode(appCtx));
        acSpinner.setSelection(Math.max(0, acIdx));
        root.addView(acSpinner);

        root.addView(makeLabel(context, "Debounce (ms)"));
        EditText debounceInput = new EditText(context);
        debounceInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        debounceInput.setText(String.valueOf(GeniusBoardConfig.getDebounceMs(appCtx)));
        debounceInput.setSingleLine(true);
        root.addView(debounceInput);

        TextView statusText = new TextView(context);
        statusText.setPadding(0, dp(context, 10), 0, dp(context, 6));
        statusText.setText("Tap 'Test Backend' to verify local daemon & CLI logins.");
        root.addView(statusText);

        Button testBtn = new Button(context);
        testBtn.setText("Test Backend");
        testBtn.setOnClickListener(v -> {
            String testUrl = urlInput.getText().toString().trim();
            statusText.setText("Checking " + testUrl + "...");
            Executors.newSingleThreadExecutor().execute(() -> {
                String res = GeniusBoardClient.checkHealth(testUrl);
                new Handler(Looper.getMainLooper()).post(() -> statusText.setText(res));
            });
        });
        root.addView(testBtn);

        AlertDialog dialog = new AlertDialog.Builder(context)
                .setTitle("GeniusBoard LLM Settings")
                .setView(scrollView)
                .setPositiveButton("Save", (d, which) -> {
                    GeniusBoardConfig.setEnabled(appCtx, enabledCheck.isChecked());
                    GeniusBoardConfig.setBackendUrl(appCtx, urlInput.getText().toString());
                    GeniusBoardConfig.setProvider(appCtx, PROVIDERS.get(providerSpinner.getSelectedItemPosition()));
                    GeniusBoardConfig.setModel(appCtx, modelInput.getText().toString());
                    GeniusBoardConfig.setAutocorrectMode(appCtx, AUTOCORRECT_MODES.get(acSpinner.getSelectedItemPosition()));
                    try {
                        GeniusBoardConfig.setDebounceMs(appCtx, Integer.parseInt(debounceInput.getText().toString().trim()));
                    } catch (NumberFormatException ignored) {}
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

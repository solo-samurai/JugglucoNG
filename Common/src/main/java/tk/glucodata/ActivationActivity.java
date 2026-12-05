package tk.glucodata;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

public class ActivationActivity extends AppCompatActivity {
    private EditText inputCode;
    private Button btnActivate;
    private ProgressBar progressLoading;
    private TextView txtStatus;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // Follow the app's theme choice (Settings › Theme), light until one is made.
        String theme = getSharedPreferences(getPackageName() + "_preferences", MODE_PRIVATE)
                .getString("theme_mode", "LIGHT");
        getDelegate().setLocalNightMode("DARK".equals(theme)
                ? androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_YES
                : "SYSTEM".equals(theme)
                        ? androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                        : androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_NO);
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activation_activity);

        inputCode = findViewById(R.id.activation_code_input);
        btnActivate = findViewById(R.id.btn_activate);
        progressLoading = findViewById(R.id.progress_loading);
        txtStatus = findViewById(R.id.status_message);

        findViewById(R.id.activation_support).setOnClickListener(v -> {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://feejig.com")));
            } catch (android.content.ActivityNotFoundException e) {
                // No browser: the address stays on screen to type elsewhere.
            }
        });
        findViewById(R.id.activation_email).setOnClickListener(v -> {
            try {
                startActivity(new Intent(Intent.ACTION_SENDTO, android.net.Uri.parse("mailto:support@feejig.com")));
            } catch (android.content.ActivityNotFoundException e) {
                // No email app: the address stays on screen to copy.
            }
        });

        btnActivate.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String code = inputCode.getText().toString().trim();
                if (code.isEmpty()) {
                    showError(getString(R.string.activation_code_empty));
                    return;
                }
                performActivation(code);
            }
        });
    }

    private void showError(final String message) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                txtStatus.setText(message);
                txtStatus.setVisibility(View.VISIBLE);
                progressLoading.setVisibility(View.GONE);
                btnActivate.setEnabled(true);
            }
        });
    }

    private void showSuccessAndFinish() {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                Toast.makeText(ActivationActivity.this, getString(R.string.activation_success), Toast.LENGTH_SHORT).show();
                
                SharedPreferences prefs = getSharedPreferences("activation_prefs", MODE_PRIVATE);
                prefs.edit().putBoolean("activated", true).apply();

                Intent intent = new Intent(ActivationActivity.this, MainActivity.class);
                startActivity(intent);
                finish();
            }
        });
    }

    private void performActivation(final String code) {
        txtStatus.setVisibility(View.GONE);
        progressLoading.setVisibility(View.VISIBLE);
        btnActivate.setEnabled(false);

        new Thread(new Runnable() {
            @Override
            public void run() {
                HttpURLConnection conn = null;
                try {
                    String deviceId = Settings.Secure.getString(getContentResolver(), Settings.Secure.ANDROID_ID);
                    if (deviceId == null || deviceId.isEmpty()) {
                        SharedPreferences prefs = getSharedPreferences("activation_prefs", MODE_PRIVATE);
                        deviceId = prefs.getString("fallback_device_id", "");
                        if (deviceId.isEmpty()) {
                            deviceId = java.util.UUID.randomUUID().toString();
                            prefs.edit().putString("fallback_device_id", deviceId).apply();
                        }
                    }

                    URL url = new URL("https://marfash.com/kormeer/activate");
                    conn = (HttpURLConnection) url.openConnection();
                    conn.setRequestMethod("POST");
                    conn.setDoOutput(true);
                    conn.setConnectTimeout(15000);
                    conn.setReadTimeout(15000);
                    conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                    conn.setRequestProperty("Accept", "application/json");

                    JSONObject jsonParam = new JSONObject();
                    jsonParam.put("code", code);
                    jsonParam.put("device_id", deviceId);

                    try (OutputStream os = conn.getOutputStream()) {
                        os.write(jsonParam.toString().getBytes("UTF-8"));
                        os.flush();
                    }

                    int responseCode = conn.getResponseCode();
                    if (responseCode == HttpURLConnection.HTTP_OK || responseCode == HttpURLConnection.HTTP_CREATED) {
                        StringBuilder response = new StringBuilder();
                        try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), "utf-8"))) {
                            String line;
                            while ((line = br.readLine()) != null) {
                                response.append(line.trim());
                            }
                        }

                        String responseStr = response.toString();
                        boolean isSuccess = true;
                        try {
                            JSONObject json = new JSONObject(responseStr);
                            if (json.has("success") && !json.getBoolean("success")) {
                                isSuccess = false;
                            }
                            if (json.has("status")) {
                                String status = json.getString("status");
                                if ("error".equalsIgnoreCase(status) || "failed".equalsIgnoreCase(status) || "inactive".equalsIgnoreCase(status)) {
                                    isSuccess = false;
                                }
                            }
                        } catch (Exception e) {
                            // Non-JSON response, but HTTP 200 OK -> treat as success
                        }

                        if (isSuccess) {
                            showSuccessAndFinish();
                        } else {
                            showError(getString(R.string.activation_invalid));
                        }
                    } else {
                        String errorMsg = getString(R.string.activation_failed);
                        try {
                            StringBuilder errResponse = new StringBuilder();
                            try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getErrorStream(), "utf-8"))) {
                                String line;
                                while ((line = br.readLine()) != null) {
                                    errResponse.append(line.trim());
                                }
                            }
                            JSONObject json = new JSONObject(errResponse.toString());
                            if (json.has("message")) {
                                errorMsg = json.getString("message");
                            } else if (json.has("error")) {
                                errorMsg = json.getString("error");
                            }
                        } catch (Exception e) {
                            errorMsg = getString(R.string.activation_server_error, responseCode);
                        }
                        showError(errorMsg);
                    }
                } catch (Exception e) {
                    showError(getString(R.string.activation_connection_error, String.valueOf(e.getLocalizedMessage())));
                } finally {
                    if (conn != null) {
                        conn.disconnect();
                    }
                }
            }
        }).start();
    }
}

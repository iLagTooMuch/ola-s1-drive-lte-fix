package com.custom.driveltefix;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final DriveLteFixManager fixManager = new DriveLteFixManager();

    private TextView statusTextView;
    private LinearLayout buttonRow;
    private Button overrideButton;
    private Button retryButton;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        statusTextView = findViewById(R.id.statusTextView);
        buttonRow = findViewById(R.id.buttonRow);
        overrideButton = findViewById(R.id.overrideButton);
        retryButton = findViewById(R.id.retryButton);

        overrideButton.setOnClickListener(v -> startFix(true));
        retryButton.setOnClickListener(v -> startFix(false));

        startFix(false);
    }

    private void startFix(boolean overrideGuards) {
        buttonRow.setVisibility(View.GONE);
        overrideButton.setVisibility(View.GONE);
        retryButton.setVisibility(View.GONE);
        statusTextView.setTextColor(Color.parseColor("#E0E0E0"));
        statusTextView.setText(overrideGuards
                ? "Overriding guards and applying \"Drive_Mode_LTE_Disable\" = \"FEATURE_OFF\"..."
                : "Connecting to scooter gRPC (port 50005) and checking configuration...");

        executor.execute(() -> {
            DriveLteFixManager.FixResult result = fixManager.run(overrideGuards);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                statusTextView.setText(result.message);
                switch (result.status) {
                    case SUCCESS:
                        statusTextView.setTextColor(Color.parseColor("#81C784"));
                        buttonRow.setVisibility(View.GONE);
                        break;
                    case NEEDS_OVERRIDE:
                        statusTextView.setTextColor(Color.parseColor("#FFD54F"));
                        buttonRow.setVisibility(View.VISIBLE);
                        overrideButton.setVisibility(View.VISIBLE);
                        retryButton.setVisibility(View.VISIBLE);
                        break;
                    case ERROR:
                    default:
                        statusTextView.setTextColor(Color.parseColor("#EF9A9A"));
                        buttonRow.setVisibility(View.VISIBLE);
                        overrideButton.setVisibility(View.GONE);
                        retryButton.setVisibility(View.VISIBLE);
                        break;
                }
            });
        });
    }

    @Override
    protected void onDestroy() {
        executor.shutdownNow();
        super.onDestroy();
    }
}

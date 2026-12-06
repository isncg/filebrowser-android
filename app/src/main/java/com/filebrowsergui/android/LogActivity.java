package com.filebrowsergui.android;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Button;
import android.widget.ScrollView;
import android.widget.TextView;

public class LogActivity extends Activity {

    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView logText;
    private ScrollView scroll;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            String text = ServerCore.logText();
            if (!text.contentEquals(logText.getText())) {
                logText.setText(text);
                scroll.post(() -> scroll.fullScroll(ScrollView.FOCUS_DOWN));
            }
            ui.postDelayed(this, 800);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_log);
        logText = findViewById(R.id.logText);
        scroll = findViewById(R.id.logScroll);

        String existing = ServerCore.logText();
        logText.setText(existing.isEmpty() ? getString(R.string.log_empty) : existing);

        ((Button) findViewById(R.id.btnClear)).setOnClickListener(v -> {
            ServerCore.clearLog();
            logText.setText(getString(R.string.log_empty));
        });
        ((Button) findViewById(R.id.btnClose)).setOnClickListener(v -> finish());
    }

    @Override
    protected void onResume() {
        super.onResume();
        ui.removeCallbacks(tick);
        ui.post(tick);
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(tick);
        super.onPause();
    }
}

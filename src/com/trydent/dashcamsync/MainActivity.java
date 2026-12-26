package com.trydent.dashcamsync;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity {
    private final List<EditText> fields = new ArrayList<>();
    private TextView lastRun, logView, storageNote;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        int pad = (int) (12 * getResources().getDisplayMetrics().density);
        ScrollView sv = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad * 2, pad, pad);
        sv.addView(root, new ViewGroup.LayoutParams(-1, -2));

        for (String[] s : Prefs.SETTINGS) {
            TextView l = new TextView(this);
            l.setText(s[1]);
            l.setTextSize(12);
            root.addView(l);
            EditText e = new EditText(this);
            e.setSingleLine();
            e.setTag(s[0]);
            if (s[0].equals("password")) e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            e.setText(Prefs.get(this, s[0]));
            fields.add(e);
            root.addView(e);
        }
        LinearLayout row = new LinearLayout(this);
        row.addView(button("Sync now", v -> run(false)));
        row.addView(button("Probe only", v -> run(true)));
        row.addView(button("Stop", v -> SyncService.stopFromOutside(this, "user stop (activity)")));
        root.addView(row);
        root.addView(button("Grant permissions", v -> requestPermissions(new String[]{
                Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.POST_NOTIFICATIONS,
                Manifest.permission.NEARBY_WIFI_DEVICES, Manifest.permission.ACCESS_FINE_LOCATION}, 1)));
        storageNote = new TextView(this);
        root.addView(storageNote);
        root.addView(button("All-files access settings", v -> startActivity(new Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + getPackageName())))));
        lastRun = new TextView(this);
        lastRun.setPadding(0, pad, 0, pad);
        root.addView(lastRun);
        root.addView(button("Refresh log", v -> refresh()));
        logView = new TextView(this);
        logView.setTextSize(10);
        logView.setTypeface(android.graphics.Typeface.MONOSPACE);
        logView.setTextIsSelectable(true);
        root.addView(logView);
        setContentView(sv);
    }

    private Button button(String t, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(t);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        return b;
    }

    private void save() {
        for (EditText e : fields) Prefs.set(this, (String) e.getTag(), e.getText().toString());
    }

    private void run(boolean probe) {
        save();
        SyncService.start(this, probe, "activity");
        logView.postDelayed(this::refresh, 1500);
    }

    private void refresh() {
        lastRun.setText("Last run: " + Prefs.lastRun(this) + (SyncService.running ? "\n(running now)" : ""));
        storageNote.setText(Environment.isExternalStorageManager() ? "All-files access: granted"
                : "All-files access NOT granted: downloads to the destination will fail");
        StringBuilder sb = new StringBuilder();
        for (String l : AppLog.get(this).tail(200)) sb.append(l).append('\n');
        logView.setText(sb);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
        MediaHide.applyAsync(this);
    }

    @Override
    protected void onPause() {
        save();
        MediaHide.applyAsync(this);
        super.onPause();
    }
}

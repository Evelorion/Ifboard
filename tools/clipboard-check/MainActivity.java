package local.ifboard.check;

import android.app.Activity;
import android.content.ClipboardManager;
import android.content.ClipData;
import android.os.Bundle;
import android.widget.TextView;

// One foreground observation per test. Never return, display or retain clipboard content.
public final class MainActivity extends Activity {
    private TextView result;
    private boolean done;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        result = new TextView(this);
        result.setGravity(android.view.Gravity.CENTER);
        setContentView(result);
    }

    @Override public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (!focus || done) return;
        done = true;
        String id = getIntent().getStringExtra("id");
        if (!(android.os.Build.FINGERPRINT.contains("emulator") ||
                android.os.Build.MODEL.contains("sdk")) ||
                id == null || !id.matches("[a-f0-9]{32}")) {
            result.setText("INVALID_TEST");
            return;
        }
        // Check read access only. Never open database files.
        if (getIntent().getBooleanExtra("sandbox", false)) {
            java.io.File dir = new java.io.File("/data/user/0/io.github.wlaina.ifboard.debug/databases");
            boolean readable = false;
            for (String suffix : new String[] {"", "-wal", "-shm"}) {
                readable |= new java.io.File(dir, "secure_clbdb" + suffix).canRead();
            }
            result.setText(readable ? "READABLE" : "BLOCKED");
            return;
        }
        try {
            ClipData clip = getSystemService(ClipboardManager.class).getPrimaryClip();
            String answer = "EMPTY";
            if (clip != null && clip.getItemCount() > 0) {
                answer = ("IFBOARD_TEST_" + id).equals(clip.getItemAt(0).getText()) ? "MATCH" : "OTHER";
            }
            result.setText(answer);
        } catch (SecurityException e) {
            result.setText("DENIED");
        }
    }
}

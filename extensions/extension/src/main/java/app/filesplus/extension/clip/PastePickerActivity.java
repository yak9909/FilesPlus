package app.filesplus.extension.clip;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.widget.Toast;

import app.filesplus.extension.ui.OriginalScreens;

/**
 * Transparent relay for the native move picker, for a paste ({@link #TOKEN}) or a send ({@link #SEND_TOKEN}). The two
 * token spaces never mix. A recreated process cannot replay an old paste.
 */
public final class PastePickerActivity extends Activity {
    static final String TOKEN = "app.filesplus.extension.clip.PASTE_TOKEN";
    static final String SEND_TOKEN = "app.filesplus.extension.clip.SEND_TOKEN";
    private static final int PICK_FOLDER = 1;
    private long token;
    private boolean send;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            send = getIntent().hasExtra(SEND_TOKEN);
            token = getIntent().getLongExtra(send ? SEND_TOKEN : TOKEN, 0);
            if (!waiting() || (savedInstanceState == null && !OriginalScreens.pickFolder(this, PICK_FOLDER))) {
                cancelled();
                finish();
            }
        } catch (Throwable t) {
            ClipHooks.hookError(t);
            cancelled();
            finish();
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != PICK_FOLDER) return;
        try {
            if (resultCode == RESULT_OK && waiting()) {
                String path = OriginalScreens.readPicked(data, true);
                if (path == null) {
                    Toast.makeText(this, PasteUi.japanese(this) ? "貼り付け先を読み取れませんでした"
                            : "Could not read the paste destination", Toast.LENGTH_SHORT).show();
                }
                if (send) SendTo.pickerResult(this, token, path);
                else PasteUi.pickerResult(this, token, path);
            }
        } catch (Throwable t) {
            ClipHooks.hookError(t);
        } finally {
            cancelled();
            finish();
        }
    }

    @Override protected void onDestroy() {
        try {
            if (!isChangingConfigurations()) cancelled();
        } catch (Throwable t) { ClipHooks.hookError(t); }
        finally { super.onDestroy(); }
    }

    private boolean waiting() {
        return send ? SendTo.waitingForPicker(token) : PasteUi.waitingForPicker(token);
    }

    private void cancelled() {
        if (send) SendTo.pickerCancelled(token);
        else PasteUi.pickerCancelled(token);
    }
}

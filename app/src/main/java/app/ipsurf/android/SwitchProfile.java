package app.ipsurf.android;

import android.app.Activity;
import android.content.Intent;
import android.os.*;
import java.util.concurrent.atomic.AtomicBoolean;

// An engine runtime and its proxy authentication cache must never span profiles.
// Start the next one only after the previous main process has actually exited.
public final class SwitchProfile extends Activity {
    private final AtomicBoolean started = new AtomicBoolean();
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        Messenger source = getIntent().getParcelableExtra("source");
        if (source == null) { finish(); return; }
        try {
            source.getBinder().linkToDeath(() -> runOnUiThread(this::launch),0);
            source.send(Message.obtain());
        } catch (RemoteException dead) { launch(); }
    }
    private void launch() {
        if (!started.compareAndSet(false,true)) return;
        // CLEAR_TOP can deliver the launch to the dying singleTask Activity
        // before ActivityManager handles binder death. Replace the old task.
        startActivity(new Intent(this,Browser.class).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
    }
}

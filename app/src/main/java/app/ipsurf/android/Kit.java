package app.ipsurf.android;

import android.content.*;
import android.os.IBinder;
import java.util.concurrent.*;

/** Kit (ip-browser/Kit, the part IPSurf for iPhone, Mac and Android share) runs in :core beside libXray; the
 *  browser's process binds the core service for one call. Off the main thread only. */
final class Kit {
    record Choice(String name, String host, String[] links, String[] doors) {}
    record Found(String format, java.util.List<Choice> servers, int skipped) {}

    static Found servers(Context context, String text) throws Exception {
        Context app = context.getApplicationContext();
        var bound = new CompletableFuture<IBinder>();
        ServiceConnection connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName n, IBinder service) { bound.complete(service); }
            @Override public void onServiceDisconnected(ComponentName n) { bound.completeExceptionally(new IllegalStateException()); }
        };
        if (!app.bindService(new Intent(app, Engine.class), connection, Context.BIND_AUTO_CREATE)) throw new IllegalStateException();
        try {
            return read(Engine.servers(bound.get(10, TimeUnit.SECONDS), app.getCacheDir(), text));
        } finally { app.unbindService(connection); }
    }

    static Found read(String json) throws Exception {
        var o = new org.json.JSONObject(json);
        var list = new java.util.ArrayList<Choice>();
        var servers = o.getJSONArray("servers");
        for (int i = 0; i < servers.length(); i++) {
            var s = servers.getJSONObject(i);
            var links = s.getJSONArray("links");
            var doors = s.getJSONArray("doors");
            String[] l = new String[links.length()], d = new String[doors.length()];
            for (int j = 0; j < l.length; j++) l[j] = links.getString(j);
            for (int j = 0; j < d.length; j++) d[j] = doors.getString(j);
            try { Profile.checked("", l); } catch (IllegalArgumentException outside) { continue; }
            list.add(new Choice(s.optString("name", s.getString("host")), s.getString("host"), l, d));
        }
        Profile.require(!list.isEmpty());
        return new Found(o.optString("format"), list, o.optInt("skipped") + servers.length() - list.size());
    }
}

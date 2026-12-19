package app.ipsurf.android;

import android.content.Context;
import org.json.JSONObject;
import org.mozilla.gecko.util.DebugConfig;
import org.mozilla.geckoview.*;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

final class RuntimeConfig {
    static GeckoRuntime start(Context context,File directory,int port,String zone) throws Exception {
        JSONObject config;
        try (var in=context.getAssets().open("gecko.json")) {
            config=new JSONObject(new String(Server.read(in,65536),StandardCharsets.UTF_8));
        }
        if (!directory.isDirectory() && !directory.mkdirs()) throw new java.io.IOException();
        config.getJSONObject("env").put("TZ",zone);
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone(zone));
        JSONObject prefs=config.getJSONObject("prefs");
        prefs.put("network.proxy.http_port",port).put("network.proxy.ssl_port",port);
        File file=new File(context.getNoBackupFilesDir(),"gecko.yaml");
        Files.write(file.toPath(),config.toString().replace("\\/","/").getBytes(StandardCharsets.UTF_8));
        var parsed=DebugConfig.fromFile(file).mergeIntoPrefs(null);
        var names=prefs.keys();
        while (names.hasNext()) {
            String name=names.next();
            if (!prefs.get(name).equals(parsed.get(name))) throw new IllegalStateException();
        }
        var settings=new GeckoRuntimeSettings.Builder().configFilePath(file.getAbsolutePath())
                .arguments(new String[]{"-profile",directory.getAbsolutePath()})
                .contentBlocking(new ContentBlocking.Settings.Builder()
                        .safeBrowsing(ContentBlocking.SafeBrowsing.NONE).build())
                .crashHandler(null).consoleOutput(false).debugLogging(false)
                .loginAutofillEnabled(false).remoteDebuggingEnabled(false).build();
        return GeckoRuntime.create(context.getApplicationContext(),settings);
    }
}

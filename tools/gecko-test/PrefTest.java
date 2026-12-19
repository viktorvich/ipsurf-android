package app.ipsurf.prefstest;

import android.app.*;
import android.net.Uri;
import android.os.Bundle;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.json.JSONObject;
import org.mozilla.geckoview.*;

// One cold process per omission. The fixture never opens the app library or a tunnel.
// Expose the engine's behavior independently of the second layer (shield.js).
public final class PrefTest extends Instrumentation implements GeckoSession.ContentDelegate {
    private final CountDownLatch observed=new CountDownLatch(1);
    private final AtomicBoolean sentinel=new AtomicBoolean();
    private final AtomicInteger other=new AtomicInteger();
    private volatile String report;
    private String omit;
    private GeckoSession session;

    @Override public void onCreate(Bundle args) {
        omit=args.getString("omit","control");
        start();
    }
    @Override public void onTitleChange(GeckoSession s,String title) {
        if (title!=null && title.startsWith("sample=")) {
            report=title;
            observed.countDown();
        }
    }
    private void serve(ServerSocket server) {
        while (!server.isClosed()) {
            try (Socket client=server.accept()) {
                client.setSoTimeout(700);
                String request=new BufferedReader(new InputStreamReader(client.getInputStream())).readLine();
                if (request==null) continue;
                if (request.startsWith("CONNECT 192.0.2.1:443 ")) sentinel.set(true);
                else other.incrementAndGet();
                client.getOutputStream().write("HTTP/1.1 403 Forbidden\r\nConnection: close\r\nContent-Length: 0\r\n\r\n".getBytes());
            } catch (IOException ignored) {}
        }
    }
    @Override public void onStart() {
        Bundle result=new Bundle();
        int code=Activity.RESULT_CANCELED;
        try (var gate=new ServerSocket(0,8,InetAddress.getByName("127.0.0.1"));
             var in=getTargetContext().getAssets().open("gecko.json")) {
            new Thread(()->serve(gate),"fixture").start();
            var dir=Files.createTempDirectory(getTargetContext().getCacheDir().toPath(),"pref-test").toFile();
            var config=new JSONObject(new String(in.readAllBytes(),StandardCharsets.UTF_8));
            var prefs=config.getJSONObject("prefs");
            var env=config.getJSONObject("env");
            prefs.put("network.proxy.http_port",gate.getLocalPort()).put("network.proxy.ssl_port",gate.getLocalPort());
            env.put("TZ","Asia/Tashkent");
            if (!omit.equals("control") && prefs.remove(omit)==null && env.remove(omit)==null)
                throw new IllegalArgumentException();
            var cfg=new File(dir,"config.yaml");
            Files.write(cfg.toPath(),config.toString().replace("\\/","/").getBytes(StandardCharsets.UTF_8));
            var page=new File(dir,"probe.html");
            Files.write(page.toPath(),("""
                <!doctype html><meta charset="utf-8"><script>
                const exposed=['connection','getBattery','getGamepads','geolocation',
                    'requestMediaKeySystemAccess','mediaDevices'].filter(k=>typeof navigator[k]!=='undefined');
                for (const name of ['WebTransport','PublicKeyCredential','RTCPeerConnection',
                      'PushManager','DeviceMotionEvent','DeviceOrientationEvent','MediaKeys'])
                    if (typeof window[name]!=='undefined') exposed.push(name);
                const image = new Image(); image.src='https://192.0.2.1/test';
                setTimeout(()=>document.title='sample='+Intl.DateTimeFormat().resolvedOptions().timeZone+
                    ' secure='+isSecureContext+' api='+exposed.join(','),1000);
                </script>
                """).getBytes(StandardCharsets.UTF_8));
            runOnMainSync(()->{
                var settings=new GeckoRuntimeSettings.Builder().configFilePath(cfg.getAbsolutePath())
                        .arguments(new String[]{"-profile",dir.getAbsolutePath()})
                        .contentBlocking(new ContentBlocking.Settings.Builder()
                                .safeBrowsing(ContentBlocking.SafeBrowsing.NONE).build())
                        .crashHandler(null).consoleOutput(false).debugLogging(false)
                        .loginAutofillEnabled(false).remoteDebuggingEnabled(false).build();
                var runtime=GeckoRuntime.create(getTargetContext().getApplicationContext(),settings);
                session=new GeckoSession();
                session.setContentDelegate(this);
                session.open(runtime);
                session.loadUri(Uri.fromFile(page).toString());
            });
            if (!observed.await(12,TimeUnit.SECONDS)) throw new TimeoutException();
            result.putString("result",omit+" "+report+" proxy="+sentinel+" other="+other);
            code=Activity.RESULT_OK;
        } catch (Throwable t) { result.putString("failure",omit+" "+t.getClass().getName()); }
        finish(code,result);
    }
}

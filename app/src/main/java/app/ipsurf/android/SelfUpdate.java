package app.ipsurf.android;

import android.app.PendingIntent;
import android.content.*;
import android.content.pm.*;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.widget.TextView;
import java.io.*;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.*;

/** «Доступно обновление»: after a server's exit is proven, at most every six hours, the signed feed of ipsurf.org is
 *  read through that server (Updates); a new version is offered once in a sheet and always in Settings. The APK comes
 *  through the server too, is checked against the feed and IPSurf's own certificate, and goes to Android's installer,
 *  which asks the person. */
final class SelfUpdate {
    private static final String STATUS = "app.ipsurf.android.UPDATE_STATUS";
    private final Browser b;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final SharedPreferences prefs;
    private Updates.Offer offer;
    private boolean checking, downloading;
    private int session = -1;
    private BroadcastReceiver receiver;

    SelfUpdate(Browser b) {
        this.b = b;
        prefs = b.getSharedPreferences("app", Context.MODE_PRIVATE);
    }

    void close() {
        io.shutdownNow();
        if (receiver != null) { try { b.unregisterReceiver(receiver); } catch (Exception ignored) {} receiver = null; }
    }

    /** Settings' row: what there is to say about updates. */
    String summary() {
        if (downloading) return "загружается";
        if (offer != null) return "доступна " + offer.version();
        return checking ? "проверяется" : "проверить";
    }

    /** A server's exit is proven: look, when the last look is old enough. */
    void proven(Core.Door door) {
        if (door == null || checking || downloading) return;
        if (System.currentTimeMillis() - prefs.getLong("updateChecked", 0) < Updates.EVERY) return;
        check(door, false);
    }

    /** From Settings: look now and say what was found. */
    void checkNow() {
        if (offer != null) { show(); return; }
        Core.Door door = b.serverDoor();
        if (door == null) {
            b.ask("Проверить обновление напрямую?", "Сейчас нет проверенного выхода через сервер (или открыт «Напрямую»): "
                    + "ipsurf.org увидит адрес этого телефона.", "Проверить", () -> check(null, true));
            return;
        }
        check(door, true);
    }

    private void check(Core.Door door, boolean shown) {
        if (checking) return;
        checking = true;
        if (shown) b.note("Проверяем обновление…");
        long installed = installedCode();
        io.execute(() -> {
            Updates.Offer found = null;
            String problem = null;
            try { found = Updates.check(door, installed); } catch (Exception failed) { problem = failed.getMessage(); }
            Updates.Offer result = found;
            String why = problem;
            b.runOnUiThread(() -> {
                checking = false;
                prefs.edit().putLong("updateChecked", System.currentTimeMillis()).apply();
                if (why != null) { if (shown) b.note("Обновление не проверено: " + why); return; }
                offer = result;
                if (result == null) { if (shown) b.note("У вас последняя версия IPSurf"); return; }
                if (shown || !result.version().equals(prefs.getString("updateShown", ""))) {
                    prefs.edit().putString("updateShown", result.version()).apply();
                    if (b.ready() || shown) show();
                }
            });
        });
    }

    private long installedCode() {
        try { return b.getPackageManager().getPackageInfo(b.getPackageName(), 0).getLongVersionCode(); }
        catch (Exception unknown) { return Long.MAX_VALUE; }
    }

    private void show() {
        if (offer == null || b.isFinishing() || b.isDestroyed()) return;
        var o = offer;
        var sheet = b.new Sheet("IPSurf " + o.version());
        sheet.line("Доступна новая версия (сейчас " + installedName() + "). Что нового:");
        for (String line : (o.notesRu().isEmpty() ? o.notesEn() : o.notesRu()).split("\n")) if (!line.isBlank()) sheet.line(line.trim());
        sheet.item(R.drawable.ic_reload, "Загрузить и установить (" + megabytes(o.size()) + ")", this::download);
        sheet.line("Обновление берётся с ipsurf.org через сервер профиля, как подписки: сайт видит адрес сервера, а не "
                + "телефона. Ставится только файл, подписанный ключом обновлений IPSurf и тем же сертификатом, что "
                + "у установленного приложения; Android спросит вас перед установкой.");
        sheet.show();
    }

    private String installedName() {
        try { return b.getPackageManager().getPackageInfo(b.getPackageName(), 0).versionName; }
        catch (Exception unknown) { return ""; }
    }

    private static String megabytes(long bytes) { return String.format(Locale.ROOT, "%.0f МБ", bytes / 1048576.0); }

    private void download() {
        if (offer == null || downloading) return;
        if (!b.getPackageManager().canRequestPackageInstalls()) {
            b.ask("Разрешите IPSurf ставить обновления", "Android ставит файлы не из Google Play только с разрешения: "
                    + "включите «Разрешить из этого источника» для IPSurf и вернитесь.", "Открыть настройки", () -> {
                try {
                    b.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + b.getPackageName())));
                } catch (Exception none) { b.note("Настройка не открылась"); }
            });
            return;
        }
        Core.Door door = b.serverDoor();
        if (door == null) {
            b.ask("Загрузить обновление напрямую?", "Сейчас нет проверенного выхода через сервер: ipsurf.org увидит адрес "
                    + "этого телефона.", "Загрузить", () -> fetch(null));
            return;
        }
        fetch(door);
    }

    private void fetch(Core.Door door) {
        var o = offer;
        downloading = true;
        var sheet = b.new Sheet("IPSurf " + o.version());
        TextView status = sheet.line("Загрузка через сервер… 0 %");
        sheet.show();
        File file = new File(new File(b.getCacheDir(), "update"), "ipsurf-" + o.versionCode() + ".apk");
        io.execute(() -> {
            String problem = null;
            try {
                Updates.download(door, o, file, p -> b.runOnUiThread(() -> status.setText("Загрузка через сервер… " + p + " %")));
                check(file, o);
            } catch (Exception failed) { problem = failed.getMessage(); file.delete(); }
            String why = problem;
            b.runOnUiThread(() -> {
                downloading = false;
                if (why != null) { status.setText("Обновление не загружено: " + why); return; }
                status.setText("Файл проверен. Android спросит, установить ли обновление.");
                install(file, sheet);
            });
        });
    }

    /** The APK is IPSurf's next version, signed with the certificate the feed names and the installed app carries. */
    private void check(File file, Updates.Offer o) throws IOException {
        var pm = b.getPackageManager();
        PackageInfo apk = pm.getPackageArchiveInfo(file.getPath(), PackageManager.GET_SIGNING_CERTIFICATES);
        PackageInfo own;
        try { own = pm.getPackageInfo(b.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES); }
        catch (PackageManager.NameNotFoundException impossible) { throw new IOException(impossible); }
        if (apk == null || !b.getPackageName().equals(apk.packageName) || apk.getLongVersionCode() != o.versionCode()
                || apk.getLongVersionCode() <= own.getLongVersionCode())
            throw new IOException("Файл не следующая версия IPSurf");
        String theirs = signer(apk), ours = signer(own);
        if (theirs == null || !theirs.equals(ours) || !theirs.equals(o.certificate()))
            throw new IOException("Файл подписан не сертификатом IPSurf");
    }

    private static String signer(PackageInfo info) throws IOException {
        if (info.signingInfo == null || info.signingInfo.hasMultipleSigners()) return null;
        Signature[] history = info.signingInfo.getSigningCertificateHistory();
        if (history == null || history.length == 0) return null;
        try { return Updates.hex(MessageDigest.getInstance("SHA-256").digest(history[history.length - 1].toByteArray())); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IOException(impossible); }
    }

    private void install(File file, Panel.Sheet sheet) {
        var installer = b.getPackageManager().getPackageInstaller();
        try {
            var params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setAppPackageName(b.getPackageName());
            params.setSize(file.length());
            if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED);
            int id = installer.createSession(params);
            try (var s = installer.openSession(id)) {
                try (var in = new FileInputStream(file); var out = s.openWrite("ipsurf.apk", 0, file.length())) {
                    byte[] chunk = new byte[1 << 16];
                    for (int n; (n = in.read(chunk)) > 0;) out.write(chunk, 0, n);
                    s.fsync(out);
                }
                listen();
                session = id;
                var intent = new Intent(STATUS).setPackage(b.getPackageName());
                int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
                s.commit(PendingIntent.getBroadcast(b, id, intent, flags).getIntentSender());
            }
        } catch (Exception failed) {
            sheet.dialog.dismiss();
            b.note("Установщик Android не запустился: " + failed.getMessage());
        }
    }

    /** Android 10–12 have only the untyped getter (the typed one came in 13). */
    @SuppressWarnings("deprecation")
    private static Intent confirmation(Intent i) { return i.getParcelableExtra(Intent.EXTRA_INTENT); }

    /** The installer's answers come back as our own broadcast: not exported (and, before Android 13, only from a
     *  sender holding IPSurf's own signature permission); only our session's confirmation is acted on. */
    private void listen() {
        if (receiver != null) return;
        receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                int id = i.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -2);
                if (id != session) return;
                int status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
                if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    Intent confirm = Build.VERSION.SDK_INT >= 33 ? i.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class)
                            : confirmation(i);
                    if (confirm == null) return;
                    confirm.setFlags(confirm.getFlags() & ~(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION));
                    var target = confirm.resolveActivityInfo(b.getPackageManager(), 0);
                    if (target == null || (target.applicationInfo.flags & android.content.pm.ApplicationInfo.FLAG_SYSTEM) == 0) return;
                    try { b.startActivity(confirm); } catch (Exception none) { b.note("Установщик Android не открылся"); }
                } else if (status != PackageInstaller.STATUS_SUCCESS) {
                    session = -1;
                    String why = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                    b.note(status == PackageInstaller.STATUS_FAILURE_ABORTED ? "Установка отменена"
                            : "Обновление не установлено" + (why == null ? "" : ": " + why));
                }
            }
        };
        var filter = new IntentFilter(STATUS);
        if (Build.VERSION.SDK_INT >= 33) b.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        else b.registerReceiver(receiver, filter, b.getPackageName() + ".permission.UPDATE_STATUS", null);
    }
}

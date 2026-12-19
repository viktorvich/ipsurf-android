package app.ipsurf.android;

import android.content.Context;
import android.net.ConnectivityManager;
import com.jcraft.jsch.*;
import org.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.Consumer;

// Only the initial connection uses login credentials. The management API has no
// general-purpose command entry and a distinct, non-exportable key per server.
final class Server {
    static final class Problem extends Exception {
        Problem(String message) { super(message); }
    }
    static final class Confirm extends Exception {
        final String fingerprint;
        /** The server answers with another key than the one this phone knew (a reinstalled VPS). */
        final boolean changed;
        Confirm(String fingerprint,boolean changed) { this.fingerprint = fingerprint; this.changed = changed; }
    }
    /** JSch's Ed25519 signature check on Bouncy Castle: Android has no EdDSA verifier before API 33. */
    static final String ED25519_VERIFIER = "com.jcraft.jsch.bc.SignatureEd25519";

    private static final class Pin implements HostKeyRepository {
        private final String expected;
        private String seen;
        Pin(String expected) { this.expected = expected; }
        @Override public int check(String h, byte[] key) {
            try {
                seen = "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(
                        MessageDigest.getInstance("SHA-256").digest(key));
                if (seen.equals(expected)) return OK;
            } catch (Exception ignored) {}
            return NOT_INCLUDED;
        }
        public void add(HostKey k,UserInfo i) {}
        public void remove(String h,String t) {}
        public void remove(String h,String t,byte[] b) {}
        public String getKnownHostsRepositoryID() { return "IPSurf"; }
        public HostKey[] getHostKey() { return new HostKey[0]; }
        public HostKey[] getHostKey(String h,String t) { return getHostKey(); }
    }

    private final Context app;
    private final String host,user;
    private final int port;
    private final Consumer<String> progress;
    private Session session;
    /** «@@warn code …» lines of the installer, in order: what the server could not set up. */
    private final List<String> warnings = new ArrayList<>();

    Server(Context app,String host,int port,String user,Consumer<String> progress) {
        Profile.require(Profile.endpoint(host) && port > 0 && port <= 65535
                && user.matches("[a-z_][a-z0-9._-]{0,31}"));
        this.app = app;
        this.host = host;
        this.port = port;
        this.user = user;
        this.progress = progress;
    }

    /** {@code renew}: an installation, where the person may confirm a changed key by its fingerprint
     *  (the VPS was reinstalled) before the password goes out. Management never accepts a changed key. */
    private void connect(String expected, byte[] password, byte[] key, DeviceIdentity identity, boolean renew) throws Exception {
        Pin pin = new Pin(expected);
        JSch ssh = new JSch();
        ssh.setHostKeyRepository(pin);
        if (identity != null) ssh.addIdentity(identity,null);
        if (key != null) ssh.addIdentity("VPS",key.clone(),null,password.length == 0 ? null : password.clone());
        var cm = app.getSystemService(ConnectivityManager.class);
        session = ssh.getSession(user,Route.address(host,cm.getLinkProperties(cm.getActiveNetwork())),port);
        session.setConfig("StrictHostKeyChecking","yes");
        // Ed25519 last: a server that has ECDSA keeps showing the key this phone pinned before (pins carry no key
        // type), and a server with an Ed25519 key alone is reachable too. Android has no EdDSA verifier of its own
        // before API 33 and JSch's own needs Java 15, so Bouncy Castle's lightweight Ed25519 checks the signature.
        session.setConfig("server_host_key","ecdsa-sha2-nistp256,ecdsa-sha2-nistp384,rsa-sha2-512,rsa-sha2-256,ssh-ed25519");
        session.setConfig("ssh-ed25519",ED25519_VERIFIER);
        // A password also answers a PAM keyboard-interactive prompt (hosts with KbdInteractiveAuthentication).
        session.setConfig("PreferredAuthentications",key != null || identity != null ? "publickey" : "password,keyboard-interactive");
        // JSch tests its EdDSA classes before use; DeviceIdentity signs using the Keystore provider instead and
        // self-tests before network use, so only the never-used Ed448 is left for that test.
        if (identity != null) {
            session.setConfig("CheckSignatures","ssh-ed448");
            session.setConfig("PubkeyAcceptedAlgorithms","ssh-ed25519");
        }
        session.setConfig("MaxAuthTries","1");
        if (key == null && identity == null) session.setPassword(password.clone());
        try {
            session.connect(20000);
            session.setServerAliveInterval(15000);
        } catch (JSchException failed) {
            if (pin.seen != null && !pin.seen.equals(expected)) {
                if (expected.isEmpty() || renew) throw new Confirm(pin.seen,!expected.isEmpty());
                throw new Problem("Ключ SSH сервера изменился. Соединение закрыто.");
            }
            String server = host + ":" + port;
            if (pin.seen != null) {
                noteRefused(server);
                throw new Problem("Сервер не принял вход. Проверьте пользователя и ключ или пароль.");
            }
            // The server's protection against password guessing (fail2ban, which the installer sets up) closes SSH
            // to an address for 10 minutes after 5 wrong passwords: a refused SSH port right after this phone's own
            // refused login, or on a server whose SSH answered this phone before, is most likely that ban.
            Throwable cause = failed.getCause();
            boolean refusedPort = cause instanceof java.net.ConnectException
                    && String.valueOf(cause.getMessage()).matches("(?s).*(ECONNREFUSED|Connection refused).*");
            boolean silent = cause instanceof java.net.SocketTimeoutException
                    || String.valueOf(failed.getMessage()).contains("timeout");
            // Behind a VPN app on the phone (a TUN proxy answers the connection itself) the same refusal arrives as
            // a reset or an end of stream before SSH starts (seen 17.12 behind a VPN client on a Mac).
            boolean dropped = cause instanceof java.net.SocketException && !(cause instanceof java.net.ConnectException)
                    || String.valueOf(failed.getMessage()).matches("(?s).*(Connection reset|closed by foreign host|End of IO Stream).*");
            if (refusedPort && (!expected.isEmpty() || refusedRecently(server))
                    || (silent || dropped) && refusedRecently(server))
                throw new Problem(BANNED);
            throw new Problem("Сервер не отвечает по SSH. Проверьте адрес и порт. Если перед этим пароль несколько раз не подошёл, защита сервера от подбора могла закрыть ваш адрес на 10 минут — подождите и попробуйте снова.");
        }
    }

    static final String BANNED = "Сервер сейчас не пускает ваш адрес. Защита сервера от подбора пароля закрывает SSH "
            + "для адреса на 10 минут после 5 неверных паролей (если адрес уже банился — после меньшего числа ошибок "
            + "и дольше, до суток). Сайты через сервер "
            + "при этом открываются. Подождите 10 минут и попробуйте снова с паролем из письма хостера. Если и тогда "
            + "не пустит — возможно, SSH выключен: проверьте в кабинете хостера.";
    /** When this phone's own login was last refused by each server (host:port), for a day, in memory only. */
    private static final Map<String,Long> REFUSED = new HashMap<>();
    private static synchronized void noteRefused(String server) {
        REFUSED.put(server,android.os.SystemClock.elapsedRealtime());
    }
    private static synchronized boolean refusedRecently(String server) {
        Long at = REFUSED.get(server);
        return at != null && android.os.SystemClock.elapsedRealtime() - at < 86_400_000L;
    }

    /** Message for an installer line «@@error code detail». The detail is the server's own words
     *  (apt's E: lines, the system's name), shown so a failure can be acted on; it is cut to
     *  printable text of bounded length and never contains the password or keys. */
    static String installerError(String line) {
        String[] part = line.split(" ",3);
        String code = part.length > 1 ? part[1] : "";
        String detail = part.length > 2 ? part[2].replaceAll("[\\p{Cntrl}\\p{Cf}]"," ").trim() : "";
        if (detail.length() > 300) detail = detail.substring(0,300) + "…";
        return switch (code) {
            case "last_device" -> "Последнее устройство отозвать нельзя";
            case "device_exists" -> "Имя уже занято";
            case "no_device" -> "Устройство уже удалено";
            case "no_ipv4" -> "Сервер не определил свой IPv4";
            case "os", "cpu" -> "Нужен VPS с Debian или Ubuntu (x86_64 или ARM64)." +
                    (detail.isEmpty() ? "" : "\nНа сервере: " + detail);
            case "port_busy" -> "На сервере занят порт UDP 443";
            case "download","checksum" -> "Не удалось получить проверенные компоненты";
            default -> "Ошибка сервера " + (code.matches("[a-z_]{1,32}") ? code : "") +
                    (detail.isEmpty() ? "" : "\n" + detail);
        };
    }

    /** What a warning of the installer means for the person (the texts of IPSurf for iPhone); null for
     *  the server's own housekeeping (dpkg_repaired, legacy_keys), which asks nothing of the person. */
    static String warning(String code) {
        return switch (code) {
            case "web_ports_busy" -> "Порты 80/443 заняты другой программой: запасной TCP-вход (XHTTP) не настроен, работает только UDP (HOP).";
            case "no_certificate" -> "Сертификат на IP сервера не выдан (порт 80 закрыт у хостера): запасной TCP-вход (XHTTP) не настроен, работает только UDP (HOP).";
            case "xhttp_unavailable" -> "Запасной TCP-вход (XHTTP) сейчас недоступен. Сервер работает по UDP (HOP).";
            case "install_restored" -> "Установка прервалась. Предыдущая конфигурация сервера восстановлена.";
            case "install_rollback_failed" -> "Установка прервалась, и откат завершился не полностью. Сервер сохранил резервную копию.";
            case "exit_address_missing" -> "Адреса выхода сейчас нет на сервере: пока он не вернётся, сервер ничего не отправляет.";
            case "sudoers" -> "Сервер отказался принять правило управления. Управлять им можно по паролю SSH.";
            case "release_archive" -> "Выпуск системы на сервере больше не поддерживается: пакеты взяты из архива дистрибутива.";
            case "ssh_guard_failed" -> "Защиту SSH от подбора пароля поставить не удалось. Подключение работает.";
            case "security_updates_failed" -> "Автообновления безопасности включить не удалось. Подключение работает.";
            case "security_updates_ended" -> "Система сервера больше не получает исправлений безопасности: её поддержка закончилась. Подключение работает.";
            default -> null;
        };
    }

    private static final String[] STEPS = {"Подключение","Проверяем сервер","Загружаем компоненты",
            "Создаём ключи","Добавляем устройство","Сохраняем настройки","Настраиваем порты",
            "Запускаем сервер","Проверяем сертификат","Защищаем SSH и включаем обновления безопасности",
            "Получаем ключ доступа"};

    private String exec(String command, byte[] input) throws Exception {
        var channel = (ChannelExec)session.openChannel("exec");
        channel.setCommand(command);
        channel.setInputStream(new ByteArrayInputStream(input));
        channel.setErrStream(new OutputStream() { public void write(int b) {} });
        String result = null;
        long deadline = android.os.SystemClock.elapsedRealtime() + 1200000;
        var watchdog = new Timer(true);
        watchdog.schedule(new TimerTask() { public void run() { channel.disconnect(); } },1200000);
        try (var in = new BufferedInputStream(channel.getInputStream())) {
            channel.connect(20000);
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            for (int c; (c = in.read()) != -1;) {
                if (c != 10) {
                    if (line.size() > 65536) throw new IOException();
                    line.write(c);
                    continue;
                }
                String s = line.toString("UTF-8").trim();
                line.reset();
                if (s.startsWith("@@step ")) {
                    int n = Integer.parseInt(s.split(" ",4)[1]);
                    if (n > 0 && n < STEPS.length) progress.accept(n + "/" + (STEPS.length - 1) + " · " + STEPS[n]);
                } else if (s.startsWith("@@error ")) {
                    throw new Problem(installerError(s));
                } else if (s.startsWith("@@warn ")) {
                    String code = s.split(" ",3)[1];
                    if (code.matches("[a-z_]{1,32}") && !warnings.contains(code)) warnings.add(code);
                } else if (s.startsWith("@@result ")) result = s.substring(9);
                else if (s.startsWith("@@file ")) result = s.substring(7);
            }
            while (!channel.isClosed() && android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(25);
            if (channel.getExitStatus() != 0) throw new Problem("Команда не выполнена. Проверьте доступ sudo.");
            return result;
        } finally { watchdog.cancel(); channel.disconnect(); }
    }

    static String device() { return "android-" + UUID.randomUUID().toString().replace("-","").substring(0,12); }
    static Profile result(JSONObject result, String expected) throws Exception {
        JSONArray array = result.getJSONArray("links");
        Profile.require(array.length() > 0 && array.length() <= 2);
        String[] links = new String[array.length()];
        for (int i=0;i<links.length;i++) links[i] = array.getString(i);
        var profile = Profile.checked(result.getString("ip"),links);
        Profile.require(profile.host().equals(expected) && !profile.exit().isEmpty());
        return profile;
    }
    /** {@code xhttp}: the server set up its TCP door; without it only UDP carries pages. */
    record Installed(Profile profile,JSONObject admin,List<String> warnings,boolean xhttp) {}
    /** {@code retire}: this phone's earlier device on that server, replaced by the new one (as on iPhone). */
    /** {@code login}: this phone's own login key (Android Keystore) instead of a password or a key the person gave. */
    Installed install(byte[] password, byte[] key, DeviceIdentity login, String pin, String device, String retire) throws Exception {
        String file = null;
        byte[] stdin = new byte[0];
        try {
            connect(pin,password,key,login,true);
            DeviceIdentity identity;
            try { identity = new DeviceIdentity(device,true); }
            catch (Exception failed) { throw new Problem("Android Keystore не поддерживает подпись Ed25519"); }
            boolean root = user.equals("root");
            if (!root) {
                try { exec("sudo -n true",new byte[0]); }
                catch (Problem denied) {
                    if (key != null || login != null || password.length == 0) throw new Problem("Нужен root или sudo без пароля.");
                    stdin = Arrays.copyOf(password,password.length+1);
                    stdin[password.length] = 10;
                }
            }
            try (InputStream script = app.getAssets().open("install.sh")) {
                file = exec("umask 077; f=$(mktemp /tmp/ip-browser-install.XXXXXX) && cat > \"$f\" && echo \"@@file $f\"",read(script,1024*1024));
            }
            if (file == null || !file.matches("/tmp/ip-browser-install\\.[A-Za-z0-9]{6}")) {
                file = null;
                throw new Problem("Не удалось передать установщик");
            }
            Profile.require(device.matches("[a-z0-9-]{1,32}") && (retire == null || retire.matches("[a-z0-9-]{1,32}")));
            String prefix = root ? "" : stdin.length == 0 ? "sudo -n " : "sudo -S -p '' ";
            String response = exec(prefix + "bash " + file + " install --device " + device +
                    " --pubkey '" + identity.line() + "' --endpoint " + host +
                    (retire == null || retire.equals(device) ? "" : " --retire-device " + retire),stdin);
            JSONObject json = new JSONObject(response);
            Profile.require(device.equals(json.getString("device")));
            Profile profile = result(json,host);
            return new Installed(profile,Core.object("host",host,"port",port,"user",user,
                    "pin",pin,"device",device),List.copyOf(warnings),
                    json.optBoolean("xhttp",profile.links().length == 2));
        } finally {
            Arrays.fill(stdin,(byte)0);
            if (file != null) try { exec("rm -f " + file, new byte[0]); } catch (Exception ignored) {}
            if (session != null) session.disconnect();
        }
    }

    static byte[] read(InputStream in,int max) throws IOException {
        var out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        for (int n; (n=in.read(buf)) != -1;) {
            if (n > max-out.size()) throw new IOException();
            out.write(buf,0,n);
        }
        return out.toByteArray();
    }

    static JSONObject manage(Context app,JSONObject admin,String action,String device) throws Exception {
        Profile.require(List.of("list-devices","revoke-device","add-device").contains(action));
        Profile.require(action.equals("list-devices") ? device == null :
                device != null && device.matches("[a-z0-9][a-z0-9-]{0,31}"));
        var client = new Server(app,admin.getString("host"),admin.getInt("port"),admin.getString("user"),s->{});
        try {
            client.connect(admin.getString("pin"),null,null,new DeviceIdentity(admin.getString("device"),false),false);
            return new JSONObject(client.exec(action + (device == null ? "" : " --device " + device),new byte[0]));
        } finally { if (client.session != null) client.session.disconnect(); }
    }
}

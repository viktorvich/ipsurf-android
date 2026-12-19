package app.ipsurf.android;

import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters;
import org.bouncycastle.crypto.signers.Ed25519Signer;
import org.json.JSONObject;
import javax.net.ssl.*;
import java.io.*;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.IntConsumer;

/** IPSurf's own updates. ipsurf.org keeps a feed signed with the site's Ed25519 update key; it is read, and the APK
 *  downloaded, only through the profile's proven server door — like subscriptions, so the site sees the server's
 *  address, never the phone's — and the phone's own way only on the person's word. Nothing is installed on the feed's
 *  word alone: the APK must have the size and SHA-256 the signed feed names and be signed by IPSurf's own certificate,
 *  the one the installed app carries; Android's installer then asks the person. */
final class Updates {
    static final String HOST = "ipsurf.org";
    static final String FEED = "/updates/v1/android.json";
    /** The public half of the site's update key (ipsurf-site tools/feed.py). */
    static final String KEY = "0F/BLU5UjnIo7WkN8/hW4Q45MzAi6vTO8HNBsLHrX8k=";
    /** IPSurf's APK signing certificate (SHA-256). */
    static final String CERTIFICATE = "893f17ffc3021063ad9d2acf57b32b1d6196e203df1402365d780be6836ccab2";
    static final long EVERY = 6 * 3600_000L;
    static final int FEED_LIMIT = 64 << 10;

    record Offer(String version, long versionCode, String path, long size, String sha256, String certificate,
                 String notesRu, String notesEn) {}

    /** The feed's offer, only when its signature is the site's and it names an Android APK of IPSurf. */
    static Offer verify(byte[] feed, String key) throws IOException {
        try {
            var envelope = new JSONObject(new String(feed, StandardCharsets.UTF_8));
            if (!"ipsurf-update/1".equals(envelope.optString("format"))) throw new IOException();
            byte[] payload = Base64.getDecoder().decode(envelope.getString("payload"));
            byte[] signature = Base64.getDecoder().decode(envelope.getString("signature"));
            var signer = new Ed25519Signer();
            signer.init(false, new Ed25519PublicKeyParameters(Base64.getDecoder().decode(key), 0));
            signer.update(payload, 0, payload.length);
            if (signature.length != 64 || !signer.verifySignature(signature)) throw new IOException();
            var p = new JSONObject(new String(payload, StandardCharsets.UTF_8));
            String url = p.getString("url"), sha = p.getString("sha256").toLowerCase(Locale.ROOT);
            long size = p.getLong("size");
            if (!"ipsurf-update/1".equals(p.optString("format")) || !"android".equals(p.optString("app"))
                    || !url.startsWith("/download/") || url.contains("..") || size <= 0 || !sha.matches("[0-9a-f]{64}"))
                throw new IOException();
            var notes = p.optJSONObject("notes");
            return new Offer(p.getString("version"), p.getLong("versionCode"), url, size, sha,
                    p.optString("certificate", CERTIFICATE).toLowerCase(Locale.ROOT),
                    notes == null ? "" : notes.optString("ru"), notes == null ? "" : notes.optString("en"));
        } catch (IOException | RuntimeException | org.json.JSONException bad) {
            throw new IOException("Лента обновлений не прошла проверку подписи");
        }
    }

    /** What the feed offers now: null when this IPSurf is the newest. {@code door} null: the phone's own way. */
    static Offer check(Core.Door door, long installedCode) throws IOException {
        var feed = new ByteArrayOutputStream();
        get(door, FEED, feed, FEED_LIMIT, null);
        Offer offer = verify(feed.toByteArray(), KEY);
        return offer.versionCode() > installedCode ? offer : null;
    }

    /** The APK, downloaded through the door into {@code file}, then checked against the signed feed. */
    static void download(Core.Door door, Offer offer, File file, IntConsumer percent) throws IOException {
        file.getParentFile().mkdirs();
        try (var out = new BufferedOutputStream(new FileOutputStream(file), 1 << 16)) {
            get(door, offer.path(), out, offer.size(), percent);
        }
        if (file.length() != offer.size() || !offer.sha256().equals(sha256(file))) {
            file.delete();
            throw new IOException("Загруженный файл не совпал с подписанной лентой");
        }
    }

    static String sha256(File file) throws IOException {
        try (var in = new FileInputStream(file)) {
            var digest = MessageDigest.getInstance("SHA-256");
            byte[] chunk = new byte[1 << 16];
            for (int n; (n = in.read(chunk)) > 0;) digest.update(chunk, 0, n);
            return hex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IOException(impossible); }
    }

    static String hex(byte[] bytes) {
        var s = new StringBuilder();
        for (byte b : bytes) s.append(String.format(Locale.ROOT, "%02x", b));
        return s.toString();
    }

    /** «0.5.10» newer than «0.5.9». */
    static boolean newer(String candidate, String current) {
        String[] a = candidate.split("\\."), b = current.split("\\.");
        for (int i = 0; i < Math.max(a.length, b.length); i++) {
            int x = i < a.length ? number(a[i]) : 0, y = i < b.length ? number(b[i]) : 0;
            if (x != y) return x > y;
        }
        return false;
    }

    private static int number(String s) {
        try { return Integer.parseInt(s.replaceAll("[^0-9].*$", "")); } catch (NumberFormatException none) { return 0; }
    }

    /** One GET of ipsurf.org, its body into {@code out}: at most {@code limit} bytes, a 200 answer only. */
    private static void get(Core.Door door, String path, OutputStream out, long limit, IntConsumer percent) throws IOException {
        Socket tunnel = door != null ? LocalGate.connect(door, HOST + ":443") : direct();
        SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
        try (tunnel; SSLSocket tls = (SSLSocket) factory.createSocket(tunnel, HOST, 443, true)) {
            tls.setSoTimeout(30000);
            SSLParameters params = tls.getSSLParameters();
            params.setEndpointIdentificationAlgorithm("HTTPS");
            tls.setSSLParameters(params);
            tls.startHandshake();
            LocalGate.send(tls, "GET " + path + " HTTP/1.1\r\nHost: " + HOST + "\r\nUser-Agent: IPSurf-Android\r\n"
                    + "Accept: */*\r\nAccept-Encoding: identity\r\nConnection: close\r\n\r\n");
            InputStream in = new BufferedInputStream(tls.getInputStream(), 1 << 16);
            String status = LocalGate.line(in);
            Map<String,String> headers = LocalGate.headers(in);
            if (!status.matches("HTTP/1\\.[01] 200( .*)?")) throw new IOException("ipsurf.org: " + status.replaceFirst("HTTP/1\\.[01] ", ""));
            if ("chunked".equalsIgnoreCase(headers.get("transfer-encoding"))) {
                long total = 0;
                while (true) {
                    int length = Integer.parseInt(LocalGate.line(in).split(";")[0].trim(), 16);
                    if (length == 0) break;
                    total += length;
                    if (total > limit) throw new IOException("Слишком большой ответ");
                    copy(in, out, length, null, 0, 0);
                    if (!LocalGate.line(in).isEmpty()) throw new IOException("Оборванный ответ");
                }
            } else {
                long length = Long.parseLong(headers.getOrDefault("content-length", "-1").trim());
                if (length < 0 || length > limit) throw new IOException("Слишком большой ответ");
                copy(in, out, length, percent, 0, length);
            }
        }
    }

    private static void copy(InputStream in, OutputStream out, long length, IntConsumer percent, long done, long total) throws IOException {
        byte[] chunk = new byte[1 << 16];
        int last = -1;
        for (long left = length; left > 0;) {
            int n = in.read(chunk, 0, (int) Math.min(chunk.length, left));
            if (n < 0) throw new IOException("Соединение оборвалось");
            out.write(chunk, 0, n);
            left -= n;
            done += n;
            if (percent != null && total > 0) {
                int p = (int) (done * 100 / total);
                if (p != last) { last = p; percent.accept(p); }
            }
        }
    }

    private static Socket direct() throws IOException {
        for (var a : java.net.InetAddress.getAllByName(HOST)) {
            if (a instanceof java.net.Inet4Address && !Profile.publicIp(a.getHostAddress())) continue;
            var s = new Socket(java.net.Proxy.NO_PROXY);
            try { s.connect(new java.net.InetSocketAddress(a, 443), 10000); return s; }
            catch (IOException next) { s.close(); }
        }
        throw new IOException("ipsurf.org недоступен");
    }
}

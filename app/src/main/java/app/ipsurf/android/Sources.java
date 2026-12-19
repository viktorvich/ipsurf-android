package app.ipsurf.android;

import javax.net.ssl.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Subscriptions: a link (https://…) to a list of servers its owner keeps current. It is fetched through the
 *  profile's proven door, so its owner sees the server's address, not the phone's; only when the person adds one
 *  and no profile has a proven door does it go the device's own way, after the person agreed to that. */
final class Sources {
    static final long DEFAULT_HOURS = 12;
    static final int LIMIT = 4 << 20;

    record Fetched(String body, String title, long hours) {}

    /** The User-Agent the family's subscription server needs to send its full document (Kit's SubscriptionAgent,
     *  ip-browser/Kit/servers.go: the same three answers). */
    static String agent(String url) {
        String path = "";
        try { path = Objects.toString(URI.create(url).getPath(), "").toLowerCase(Locale.ROOT); } catch (Exception ignored) {}
        if (path.endsWith("stash.yaml")) return "Stash/4.3.0 (IPSurf)";
        if (path.endsWith(".json")) return "v2rayNG/2.3.15 (IPSurf)";
        return "mihomo/1.19.35 (IPSurf)";
    }

    static boolean link(String text) {
        try {
            var uri = URI.create(text.trim());
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getRawUserInfo() == null
                    && LocalGate.allowed(uri.getHost() + ":" + (uri.getPort() < 0 ? 443 : uri.getPort()));
        } catch (Exception invalid) { return false; }
    }

    /** {@code door}: through the profile's proven door; null: the device's own way (only on the person's word). */
    static Fetched fetch(Core.Door door, String url) throws IOException {
        String next = url;
        for (int hop = 0; hop < 4; hop++) {
            Profile.require(link(next));
            URI uri = URI.create(next);
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            int port = uri.getPort() < 0 ? 443 : uri.getPort();
            String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
            if (uri.getRawQuery() != null) path += "?" + uri.getRawQuery();
            Socket tunnel = door != null ? LocalGate.connect(door, host + ":" + port) : direct(host, port);
            SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
            try (tunnel; SSLSocket tls = (SSLSocket) factory.createSocket(tunnel, host, port, true)) {
                tls.setSoTimeout(15000);
                SSLParameters params = tls.getSSLParameters();
                params.setEndpointIdentificationAlgorithm("HTTPS");
                tls.setSSLParameters(params);
                tls.startHandshake();
                LocalGate.send(tls, "GET " + path + " HTTP/1.1\r\nHost: " + host + (port == 443 ? "" : ":" + port)
                        + "\r\nUser-Agent: " + agent(next) + "\r\nAccept: */*\r\nAccept-Encoding: identity\r\nConnection: close\r\n\r\n");
                InputStream in = new BufferedInputStream(tls.getInputStream());
                String status = LocalGate.line(in);
                Map<String,String> headers = LocalGate.headers(in);
                if (status.matches("HTTP/1\\.[01] 30[1278]( .*)?") && headers.containsKey("location")) {
                    next = uri.resolve(headers.get("location")).toString();
                    continue;
                }
                if (!status.matches("HTTP/1\\.[01] 200( .*)?")) throw new IOException(status.replaceFirst("HTTP/1\\.[01] ", ""));
                String body = new String(body(in, headers), StandardCharsets.UTF_8);
                return new Fetched(body, title(headers, uri), hours(headers.get("profile-update-interval")));
            }
        }
        throw new IOException("Слишком много перенаправлений");
    }

    private static Socket direct(String host, int port) throws IOException {
        // The device's own way: its DNS and network (a VPN app it runs included); a private address is refused.
        for (InetAddress a : InetAddress.getAllByName(host)) {
            if (a instanceof Inet4Address && !Profile.publicIp(a.getHostAddress())) continue;
            if (a instanceof Inet6Address && (a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isSiteLocalAddress()
                    || (a.getAddress()[0] & 0xfe) == 0xfc || a.isMulticastAddress() || a.isAnyLocalAddress())) continue;
            Socket s = new Socket(Proxy.NO_PROXY);
            try { s.connect(new InetSocketAddress(a, port), 10000); return s; }
            catch (IOException next) { s.close(); }
        }
        throw new IOException("Адрес подписки недоступен");
    }

    private static byte[] body(InputStream in, Map<String,String> headers) throws IOException {
        var out = new ByteArrayOutputStream();
        if ("chunked".equalsIgnoreCase(headers.get("transfer-encoding"))) {
            while (true) {
                int length = Integer.parseInt(LocalGate.line(in).split(";")[0].trim(), 16);
                if (length == 0) break;
                copy(in, out, length);
                if (!LocalGate.line(in).isEmpty()) throw new IOException();
            }
        } else if (headers.containsKey("content-length")) {
            copy(in, out, Integer.parseInt(headers.get("content-length").trim()));
        } else {
            byte[] chunk = new byte[16384];
            for (int n; (n = in.read(chunk)) != -1;) {
                if (out.size() + n > LIMIT) throw new IOException("Подписка слишком большая");
                out.write(chunk, 0, n);
            }
        }
        return out.toByteArray();
    }

    private static void copy(InputStream in, ByteArrayOutputStream out, int length) throws IOException {
        if (length < 0 || out.size() + length > LIMIT) throw new IOException("Подписка слишком большая");
        byte[] chunk = new byte[length];
        new DataInputStream(in).readFully(chunk);
        out.write(chunk);
    }

    /** The name its owner gave (Profile-Title, plain or «base64:…», else the file name), else its host. */
    static String title(Map<String,String> headers, URI uri) {
        String t = headers.getOrDefault("profile-title", "").trim();
        if (t.startsWith("base64:")) {
            try { t = new String(Base64.getDecoder().decode(t.substring(7).trim()), StandardCharsets.UTF_8).trim(); }
            catch (IllegalArgumentException bad) { t = ""; }
        }
        if (t.isEmpty()) {
            var m = java.util.regex.Pattern.compile("filename\\*?=(?:UTF-8'')?\"?([^\";]+)").matcher(headers.getOrDefault("content-disposition", ""));
            if (m.find()) {
                try { t = URLDecoder.decode(m.group(1), "UTF-8").replaceFirst("\\.(ya?ml|json|txt)$", ""); }
                catch (Exception bad) { t = ""; }
            }
        }
        t = t.replaceAll("[\\p{Cntrl}]", "").trim();
        if (t.length() > 60) t = t.substring(0, 60);
        return t.isEmpty() ? uri.getHost() : t;
    }

    static long hours(String header) {
        try {
            long h = Long.parseLong(header.trim());
            return h >= 1 && h <= 24 * 7 ? h : DEFAULT_HOURS;
        } catch (Exception none) { return DEFAULT_HOURS; }
    }
}

package app.ipsurf.android;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Arrays;
import java.util.List;

// The way out a profile takes: the links of one server (at most one UDP door, Hysteria 2, and one TCP door) and the
// exit the witnesses proved for it, or the device's own path («Напрямую»: no links). What a link may be is decided
// twice: Kit (libXray's parser, in :core) when it is added, Core when it is turned into the core's outbounds.
// The HOP port list is not a URI port: hosts are read by hand.
record Profile(String exit, String[] links, boolean direct) {
    static final String DIRECT_KEY = "direct:";
    static final Profile DIRECT = new Profile("", new String[0], true);

    // An empty server is never the user's explicit «Напрямую» profile.
    Profile(String exit, String[] links) { this(exit, links, false); }

    Profile {
        require(exit != null && links != null);
        require(direct ? exit.isEmpty() && links.length == 0 : links.length >= 1 && links.length <= 2);
    }

    /** Server records cannot hold the engine's special key for the direct profile. */
    static Profile parseServer(String key) {
        Profile profile = parse(key);
        require(!profile.direct());
        return profile;
    }

    static Profile parse(String key) {
        require(key != null && key.length() <= 32768);
        String text = key.trim(), exit = "";
        if (text.equals(DIRECT_KEY)) return DIRECT;
        if (text.startsWith("ipbrowser://")) {
            URI uri = URI.create(text);
            require("add".equals(uri.getRawAuthority()) && uri.getRawPath().isEmpty()
                    && uri.getRawFragment() == null && uri.getRawQuery() != null);
            Map<String,String> params = query(uri.getRawQuery());
            exit = params.getOrDefault("ip", "");
            require(params.containsKey("l"));
            text = new String(Base64.getUrlDecoder().decode(params.get("l")), StandardCharsets.UTF_8);
        }
        return checked(exit, text.trim().split("\\r?\\n"));
    }

    static Profile checked(String exit, String[] links) {
        require(exit.isEmpty() || publicIp(exit));
        require(links.length >= 1 && links.length <= 2);
        String host = server(links[0]);
        if (links.length == 2) require(isTcp(links[0]) != isTcp(links[1]) && host.equals(server(links[1])));
        return new Profile(exit, links);
    }

    static String name(String key) {
        if (key.trim().startsWith("ipbrowser://")) {
            String title = query(URI.create(key.trim()).getRawQuery()).getOrDefault("n", "").trim();
            if (title.length() <= 60 && title.matches("[\\p{L}\\p{N} ._-]+")) return title;
        }
        return "Мой сервер";
    }

    String key(String name) {
        if (direct()) return DIRECT_KEY;
        try {
            String l = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    String.join("\n", links).getBytes(StandardCharsets.UTF_8));
            return "ipbrowser://add?n=" + java.net.URLEncoder.encode(name,"UTF-8").replace("+", "%20")
                    + "&l=" + l + (exit.isEmpty() ? "" : "&ip=" + exit);
        } catch (java.io.UnsupportedEncodingException impossible) { throw new AssertionError(impossible); }
    }

    String host() { return direct() ? "" : server(links[0]); }

    /** The same server and doors (the exit aside). */
    boolean same(Profile other) { return Arrays.equals(links, other.links); }

    static boolean endpoint(String ip) {
        int n = ipv4(ip);
        // Explicit private VPS entry (local VM). Never a destination of the web proxy.
        return publicIp(ip) || (n >>> 24) == 10 || (n >>> 20) == 0xac1 || (n >>> 16) == 0xc0a8;
    }

    static boolean isTcp(String link) { return !link.startsWith("hy2://") && !link.startsWith("hysteria2://"); }

    private static final List<String> SCHEMES = List.of("hy2", "hysteria2", "vless", "trojan", "ss");

    /** The server's address of a link: an IPv4 address (a private one only for a VPS on the local network) or a
     *  public host name. The rest of the link is libXray's to read. */
    static String server(String link) {
        require(link.length() <= 8192 && !link.matches("(?s).*\\s.*"));
        int scheme = link.indexOf("://");
        require(scheme > 0 && SCHEMES.contains(link.substring(0, scheme)));
        int end = link.length();
        for (char c : new char[]{'?', '#'}) { int i = link.indexOf(c, scheme + 3); if (i >= 0) end = Math.min(end, i); }
        String auth = link.substring(scheme + 3, end);
        if (auth.endsWith("/")) auth = auth.substring(0, auth.length() - 1);
        int at = auth.lastIndexOf('@');
        require(at > 0);
        String hostPort = auth.substring(at + 1);
        require(hostPort.indexOf('/') < 0);
        int colon = hostPort.indexOf(':');
        require(colon > 0 && hostPort.substring(colon + 1).matches("[0-9]{1,5}(-[0-9]{1,5})?(,[0-9]{1,5}(-[0-9]{1,5})?)*"));
        String host = hostPort.substring(0, colon).toLowerCase(Locale.ROOT);
        if (host.matches("[0-9.]+")) require(endpoint(host));
        else require(LocalGate.allowed(host + ":443"));
        if (end < link.length() && link.charAt(end) == '?') query(link.substring(end + 1).split("#", 2)[0]);
        return host;
    }

    private static Map<String,String> query(String raw) {
        Map<String,String> q = new HashMap<>();
        for (String pair : raw.split("&")) {
            String[] parts = pair.split("=", 2);
            require(parts.length == 2);
            String name = decode(parts[0]).toLowerCase(Locale.ROOT);
            require(q.put(name, decode(parts[1])) == null);
        }
        return q;
    }

    private static String decode(String s) {
        try { return URLDecoder.decode(s.replace("+", "%2B"), "UTF-8"); }
        catch (java.io.UnsupportedEncodingException impossible) { throw new AssertionError(impossible); }
    }

    static final String[] BLOCKED = {
        "0.0.0.0/8","10.0.0.0/8","100.64.0.0/10","127.0.0.0/8","169.254.0.0/16",
        "172.16.0.0/12","192.0.0.0/24","192.0.2.0/24","192.168.0.0/16","198.18.0.0/15",
        "198.51.100.0/24","203.0.113.0/24","224.0.0.0/4","240.0.0.0/4","::/0"
    };

    static int ipv4(String s) {
        if (s == null || !s.matches("(0|[1-9][0-9]{0,2})(\\.(0|[1-9][0-9]{0,2})){3}")) return -1;
        int v = 0;
        for (String digit : s.split("\\.")) {
            int n = Integer.parseInt(digit);
            if (n > 255) return -1;
            v = v << 8 | n;
        }
        return v;
    }

    static boolean publicIp(String s) {
        int ip = ipv4(s);
        if (ip == -1) return false;
        for (String cidr : BLOCKED) {
            if (cidr.startsWith(":")) continue;
            String[] fields = cidr.split("/");
            if (((ipv4(fields[0]) ^ ip) >>> (32 - Integer.parseInt(fields[1]))) == 0) return false;
        }
        return true;
    }

    static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Invalid route");
    }
}

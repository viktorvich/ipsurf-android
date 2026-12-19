package app.ipsurf.android;

import libXray.LibXray;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;

final class Core {
    record Credentials(String user, String password) {
        Credentials() { this(UUID.randomUUID().toString(), UUID.randomUUID().toString()); }
        String header() {
            return "Basic " + Base64.getEncoder().encodeToString(
                    (user + ":" + password).getBytes(StandardCharsets.US_ASCII));
        }
    }
    record Door(String kind, int port, Credentials credentials) {}

    static JSONObject object(Object... pairs) throws Exception {
        JSONObject o = new JSONObject();
        for (int i = 0; i < pairs.length; i += 2) o.put((String)pairs[i], pairs[i+1]);
        return o;
    }

    private static JSONObject invoke(String method, JSONObject payload) throws Exception {
        JSONObject req = object("apiVersion", 3, "method", method, "payload", payload);
        JSONObject res = new JSONObject(LibXray.invoke(req.toString()));
        if (!res.optBoolean("success")) {
            String why = res.optString("error");
            throw new IllegalStateException(method + (why.isEmpty() ? "" : ": " + why.substring(0, Math.min(300, why.length()))));
        }
        return res.optJSONObject("data");
    }

    /** Shadowsocks ciphers that authenticate what they carry (AEAD and 2022), as Kit admits them. */
    private static final java.util.Set<String> AEAD = java.util.Set.of("aes-128-gcm","aes-256-gcm","chacha20-poly1305",
            "chacha20-ietf-poly1305","xchacha20-poly1305","xchacha20-ietf-poly1305","2022-blake3-aes-128-gcm",
            "2022-blake3-aes-256-gcm","2022-blake3-chacha20-poly1305");

    /** The one server entry of an outbound's settings: Xray's flat form or the classic vnext/servers list. */
    private static JSONObject node(JSONObject out) throws Exception {
        JSONObject settings = out.getJSONObject("settings");
        for (String list : new String[]{"vnext", "servers"}) {
            if (!settings.has(list)) continue;
            JSONArray nodes = settings.getJSONArray(list);
            Profile.require(nodes.length() == 1);
            return nodes.getJSONObject(0);
        }
        return settings;
    }

    /** What the person sees for a door: HOP (Hysteria 2), XHTTP, REALITY, gRPC, WS, SS or TLS. */
    static String door(JSONObject out) {
        JSONObject stream = out.optJSONObject("streamSettings");
        String network = stream == null ? "" : stream.optString("network");
        String security = stream == null ? "" : stream.optString("security");
        switch (out.optString("protocol")) {
            case "hysteria": return "HOP";
            case "shadowsocks": return "SS";
        }
        if (network.equals("xhttp") || network.equals("splithttp")) return "XHTTP";
        if (network.equals("grpc")) return "gRPC";
        if (network.equals("ws") || network.equals("httpupgrade")) return "WS";
        return security.equals("reality") ? "REALITY" : "TLS";
    }

    /** Each outbound must be what its link said and carry its bytes encrypted to that server: TLS or REALITY
     *  with a checked certificate, VLESS Encryption, Hysteria 2, or authenticated Shadowsocks. */
    static void admit(String link, JSONObject out) throws Exception {
        String protocol = out.getString("protocol");
        boolean tcp = Profile.isTcp(link);
        Profile.require(tcp ? java.util.List.of("vless","trojan","shadowsocks").contains(protocol) : "hysteria".equals(protocol));
        JSONObject stream = out.optJSONObject("streamSettings");
        if (stream == null) { stream = new JSONObject(); out.put("streamSettings", stream); }
        String security = stream.optString("security", "none");
        boolean secure = security.equals("tls") || security.equals("reality");
        JSONObject tls = stream.optJSONObject("tlsSettings");
        Profile.require(tls == null || !tls.optBoolean("allowInsecure"));
        JSONObject node = node(out);
        Profile.require(Profile.server(link).equalsIgnoreCase(node.getString("address")));
        switch (protocol) {
            case "hysteria" -> Profile.require(security.equals("tls"));
            case "trojan" -> Profile.require(secure);
            case "shadowsocks" -> Profile.require(AEAD.contains(node.optString("method").toLowerCase(java.util.Locale.ROOT)));
            default -> {
                String encryption = node.optString("encryption");
                if (node.has("users")) encryption = node.getJSONArray("users").getJSONObject(0).optString("encryption", encryption);
                Profile.require(secure || !(encryption.isEmpty() || encryption.equals("none")));
            }
        }
    }

    private static JSONObject inbound(int i, Door door) throws Exception {
        Credentials auth = door.credentials();
        return object("tag","door"+i,"listen","127.0.0.1","port",door.port(),"protocol","http",
                "settings",object("accounts",new JSONArray().put(object("user",auth.user(),"pass",auth.password())),
                        "allowTransparent",false),"sniffing",object("enabled",false));
    }

    private static JSONObject document(JSONArray in, JSONArray exits, JSONArray rules) throws Exception {
        exits.put(object("tag","block","protocol","blackhole","settings",object()));
        return object("log",object("loglevel","none","access","none","dnsLog",false),
                "inbounds",in,"outbounds",exits,"routing",object("domainStrategy","AsIs","rules",rules),
                "policy",object("levels",object("0",object("handshake",8,"connIdle",300,"uplinkOnly",2,"downlinkOnly",5))));
    }

    private static JSONArray blocked() throws Exception {
        return new JSONArray()
                .put(object("type","field","ip",new JSONArray(Profile.BLOCKED),"outboundTag","block"))
                .put(object("type","field","port","25","outboundTag","block"))
                .put(object("type","field","network","udp","outboundTag","block"));
    }

    static JSONObject configuration(Profile profile, JSONArray exits, Door[] doors) throws Exception {
        Profile.require(doors.length == exits.length() && doors.length == profile.links().length);
        JSONArray in = new JSONArray(), rules = blocked();
        for (int i = 0; i < doors.length; i++) {
            String link = profile.links()[i];
            JSONObject out = exits.getJSONObject(i);
            admit(link, out);
            if (!Profile.isTcp(link)) {
                JSONObject stream = out.getJSONObject("streamSettings");
                JSONObject mask = stream.optJSONObject("finalmask");
                if (mask == null) { mask = new JSONObject(); stream.put("finalmask", mask); }
                JSONObject quic = mask.optJSONObject("quicParams");
                if (quic == null) quic = new JSONObject();
                if (!quic.has("keepAlivePeriod")) quic.put("keepAlivePeriod", 10);
                if (!quic.has("maxIdleTimeout")) quic.put("maxIdleTimeout", 20);
                mask.put("quicParams", quic);
            }
            out.put("tag", "exit" + i);
            in.put(inbound(i, doors[i]));
            rules.put(object("type","field","inboundTag",new JSONArray().put("door"+i),"outboundTag","exit"+i));
        }
        return document(in, exits, rules);
    }

    /** Addresses a page never reaches when it goes the device's own way: the private, local and reserved ranges
     *  of IPv4 and IPv6, checked by the core on the address it resolved (DNS rebinding included). */
    static final String[] LOCAL = {
        "0.0.0.0/8","10.0.0.0/8","100.64.0.0/10","127.0.0.0/8","169.254.0.0/16","172.16.0.0/12","192.0.0.0/24",
        // No 198.18.0.0/15: Clash, mihomo, Happ and a VPN client answer names with fake addresses there; «Напрямую» under such
        // an app would open nothing (measured 18.12.2026 on a test Mac under a VPN client). It is no one's local network.
        "192.0.2.0/24","192.168.0.0/16","198.51.100.0/24","203.0.113.0/24","224.0.0.0/4","240.0.0.0/4",
        // No ::ffff:0:0/96: Xray reads IPv4-mapped addresses as IPv4 (the ranges above cover them) and refuses the
        // range itself ("CIDR prefix length 96 exceeds max 32", 18.12.2026).
        "::/128","::1/128","100::/64","2001:db8::/32","fc00::/7","fe80::/10","ff00::/8"
    };

    /** «Напрямую»: the device's own way (its DNS, its network, a VPN app it runs), through the same gate and the
     *  same core, so pages have one path in every profile and the engine's protections stay as they are. */
    static JSONObject direct(Door door) throws Exception {
        JSONArray rules = new JSONArray()
                .put(object("type","field","ip",new JSONArray(LOCAL),"outboundTag","block"))
                .put(object("type","field","port","25","outboundTag","block"))
                .put(object("type","field","network","udp","outboundTag","block"))
                .put(object("type","field","inboundTag",new JSONArray().put("door0"),"outboundTag","exit0"));
        JSONArray finals = new JSONArray()
                .put(object("action","block","ip",new JSONArray(LOCAL)))
                .put(object("action","block","port","25"))
                .put(object("action","block","network","udp"));
        JSONArray exits = new JSONArray().put(object("tag","exit0","protocol","freedom",
                "settings",object("domainStrategy","AsIs","finalRules",finals)));
        return document(new JSONArray().put(inbound(0, door)), exits, rules);
    }

    /** Free ports for the doors, taken on 127.0.0.1 itself, where the doors listen. libXray's getFreePorts listens on
     *  «localhost:0», a name lookup: under Clash Meta on the Fold it once failed («lookup localhost: no such host»,
     *  18.12) and the core did not start until the retry. All ports are held at once, so they differ. */
    static int[] loopbackPorts(int count) throws IOException {
        ServerSocket[] held = new ServerSocket[count];
        try {
            int[] ports = new int[count];
            for (int i = 0; i < count; i++) {
                held[i] = new ServerSocket(0, 1, InetAddress.getByAddress(new byte[]{127, 0, 0, 1}));
                ports[i] = held[i].getLocalPort();
            }
            return ports;
        } finally {
            for (ServerSocket socket : held) if (socket != null) try { socket.close(); } catch (IOException ignored) { }
        }
    }

    static Door[] start(Profile profile, String dial) throws Exception {
        stop();
        if (profile.direct()) {
            Door door = new Door("DIRECT", loopbackPorts(1)[0], new Credentials());
            invoke("runXray", object("xrayJson",direct(door).toString()));
            return new Door[]{door};
        }
        String[] links = profile.links();
        JSONArray exits = invoke("convertShareLinksToXrayJson",
                object("text",String.join("\n",links))).getJSONArray("outbounds");
        int[] ports = loopbackPorts(links.length);
        Profile.require(exits.length() == links.length);
        Credentials auth = new Credentials();
        Door[] doors = new Door[links.length];
        for (int i = 0; i < doors.length; i++) doors[i] = new Door(door(exits.getJSONObject(i)), ports[i], auth);
        JSONObject config = configuration(profile, exits, doors);
        if (!dial.equals(profile.host())) {
            for (int i = 0; i < doors.length; i++) {
                JSONObject out = exits.getJSONObject(i);
                node(out).put("address", dial);
                JSONObject stream = out.getJSONObject("streamSettings");
                JSONObject tls = stream.optJSONObject("tlsSettings");
                if (tls != null && tls.optString("serverName").isEmpty()) tls.put("serverName",profile.host());
            }
        }
        invoke("runXray", object("xrayJson",config.toString()));
        return doors;
    }

    /** Kit (in this :core process, with libXray): a pasted text or a subscription document as servers. */
    static String servers(String text) throws Exception { return ipsurfkit.Ipsurfkit.servers(text); }
    static String agent(String url) { return ipsurfkit.Ipsurfkit.subscriptionAgent(url); }

    static void stop() {
        try { invoke("stopXray", null); } catch (Exception ignored) {}
    }
}

package app.ipsurf.android;

import org.json.*;
import org.junit.Test;
import java.net.URI;
import java.util.*;
import static org.junit.Assert.*;

/** Plan v2 (18.12.2026): servers of any encrypted kind, «Напрямую», the country most location services give,
 *  subscriptions. Made-up addresses and values only. */
public class V2Test {
    private static JSONObject outbound(String protocol, String security, JSONObject settings) throws Exception {
        return new JSONObject().put("protocol", protocol).put("settings", settings)
                .put("streamSettings", new JSONObject().put("network", "tcp").put("security", security));
    }
    private static JSONObject vnext(String address, String encryption) throws Exception {
        return new JSONObject().put("vnext", new JSONArray().put(new JSONObject().put("address", address).put("port", 443)
                .put("users", new JSONArray().put(new JSONObject().put("id", "u").put("encryption", encryption)))));
    }

    @Test public void onlyEncryptedOutboundsStart() throws Exception {
        String vless = "vless://u@8.8.8.8:443?security=reality#R";
        Core.admit(vless, outbound("vless", "reality", vnext("8.8.8.8", "none")));
        Core.admit(vless, outbound("vless", "none", vnext("8.8.8.8", "mlkem768x25519plus.native.0rtt.x")));
        assertThrows(IllegalArgumentException.class, () -> Core.admit(vless, outbound("vless", "none", vnext("8.8.8.8", "none"))));
        assertThrows(IllegalArgumentException.class, () -> Core.admit(vless, outbound("vless", "reality", vnext("8.8.4.4", "none"))));
        var insecure = outbound("vless", "tls", vnext("8.8.8.8", "none"));
        insecure.getJSONObject("streamSettings").put("tlsSettings", new JSONObject().put("allowInsecure", true));
        assertThrows(IllegalArgumentException.class, () -> Core.admit(vless, insecure));
        String trojan = "trojan://p@8.8.8.8:443?security=tls#T";
        var server = new JSONObject().put("servers", new JSONArray().put(new JSONObject().put("address", "8.8.8.8").put("method", "aes-128-cfb")));
        assertThrows(IllegalArgumentException.class, () -> Core.admit(trojan, outbound("trojan", "none", server)));
        Core.admit(trojan, outbound("trojan", "tls", server));
        String ss = "ss://YQ@8.8.8.8:8388#S";
        assertThrows(IllegalArgumentException.class, () -> Core.admit(ss, outbound("shadowsocks", "none", server)));
        server.getJSONArray("servers").getJSONObject(0).put("method", "2022-blake3-aes-256-gcm");
        Core.admit(ss, outbound("shadowsocks", "none", server));
        assertThrows(IllegalArgumentException.class, () -> Core.admit("hy2://p@8.8.8.8:443?sni=x#H", outbound("vless", "tls", vnext("8.8.8.8", "none"))));
        assertEquals("REALITY", Core.door(outbound("vless", "reality", vnext("8.8.8.8", "none"))));
        assertEquals("HOP", Core.door(new JSONObject().put("protocol", "hysteria")));
    }

    @Test public void directGoesTheDevicesWayButNeverLocal() throws Exception {
        var config = Core.direct(new Core.Door("DIRECT", 1234, new Core.Credentials()));
        var out = config.getJSONArray("outbounds").getJSONObject(0);
        assertEquals("freedom", out.getString("protocol"));
        String finals = out.getJSONObject("settings").getJSONArray("finalRules").toString();
        for (String range : List.of("192.168.0.0/16", "10.0.0.0/8", "fc00::/7", "fe80::/10", "127.0.0.0/8")) assertTrue(range, finals.contains(range));
        assertTrue(finals.contains("\"udp\""));
        assertEquals("127.0.0.1", config.getJSONArray("inbounds").getJSONObject(0).getString("listen"));
        assertTrue(Profile.parse(Profile.DIRECT_KEY).direct());
        assertEquals(Profile.DIRECT_KEY, Profile.DIRECT.key("x"));
    }

    @Test public void countryIsWhatMostServicesSay() throws Exception {
        var answers = List.of(
                Probes.answer("ipinfo", "{\"ip\":\"1.1.1.1\",\"country\":\"FI\",\"timezone\":\"Europe/Helsinki\"}"),
                Probes.answer("ipwho.is", "{\"country_code\":\"FI\",\"timezone\":{\"id\":\"Europe/Helsinki\"}}"),
                Probes.answer("MaxMind", "{\"country_code\":\"US\",\"timezone\":\"America/Chicago\"}"),
                Probes.answer("IP2Location", "{\"country_code\":\"FI\",\"time_zone\":\"+02:00\"}"),
                Probes.answer("Cloudflare", "fl=1\nip=1.1.1.1\nloc=FI\ntls=TLSv1.3\n"),
                Probes.answer("Apple", "FI"),
                Probes.answer("Google", ")]}'\n[[\"en-GB\",\"GB\",null,\"1.1.1.1\",null,1]]"));
        for (var a : answers) assertNotNull(a);
        var region = Probes.decideRegion(answers);
        assertEquals("FI", region.country());
        assertEquals("Europe/Helsinki", region.zone());
        assertEquals(5, region.votes());
        assertEquals(7, region.total());
        assertEquals("GB", region.google());
        assertEquals(region, Probes.Region.read(region.json()));
        assertNull(Probes.answer("Apple", "XX"));
        assertThrows(java.io.IOException.class, () -> Probes.decideRegion(answers.subList(0, 2)));
    }

    /** Review regression test: one vote of three, or two against two, is no country. */
    @Test public void countryNeedsARealMajority() throws Exception {
        var fi = Probes.answer("ipinfo", "{\"country\":\"FI\",\"timezone\":\"Europe/Helsinki\"}");
        var fi2 = Probes.answer("Apple", "FI");
        var gb = Probes.answer("Google", ")]}'\n[[\"en-GB\",\"GB\",null,\"1.1.1.1\",null,1]]");
        var us = Probes.answer("MaxMind", "{\"country_code\":\"US\",\"timezone\":\"America/Chicago\"}");
        var us2 = Probes.answer("IP2Location", "{\"country_code\":\"US\"}");
        for (var order : List.of(List.of(fi, gb, us), List.of(us, gb, fi), List.of(gb, fi, us)))
            assertThrows(java.io.IOException.class, () -> Probes.decideRegion(order));
        assertThrows(java.io.IOException.class, () -> Probes.decideRegion(List.of(fi, fi2, us, us2, gb)));
        var two = Probes.decideRegion(List.of(us, fi2, fi));
        assertEquals("FI", two.country());
        assertEquals("Europe/Helsinki", two.zone());
        assertEquals("America/New_York", Probes.decideRegion(List.of(us2, Probes.answer("Apple", "US"), fi)).zone());
    }

    /** Review regression test: a rotated key of a subscription's server keeps the exit the person accepted. */
    @Test public void refreshedLinksKeepTheAcceptedExit() {
        String[] old = {"hy2://p@8.8.8.8:443?sni=a#FI1"}, rotated = {"hy2://q@8.8.8.8:443?sni=b#FI1"};
        String key = new Profile("1.1.1.1", old).key("FI1");
        String next = Library.relinked(key, new Kit.Choice("FI1", "8.8.8.8", rotated, new String[]{"HOP"}));
        assertEquals("1.1.1.1", Profile.parse(next).exit());
        assertArrayEquals(rotated, Profile.parse(next).links());
        assertEquals("", Profile.parse(Library.relinked(new Profile("", old).key("FI1"),
                new Kit.Choice("FI1", "8.8.8.8", rotated, new String[]{"HOP"}))).exit());
    }

    @Test public void subscriptionsAreAskedAsTheirClients() {
        assertTrue(Sources.agent("https://h.example/s/t/stash.yaml").startsWith("Stash/4.3.0"));
        assertTrue(Sources.agent("https://h.example/s/t/capsule.json").startsWith("v2rayNG/2.3.15"));
        assertTrue(Sources.agent("https://h.example/sub/x").startsWith("mihomo/1.19.35"));
        assertTrue(Sources.link("https://h.example/s/t/mihomo.yaml"));
        assertFalse(Sources.link("http://h.example/s"));
        assertFalse(Sources.link("https://192.168.1.1/s"));
        var uri = URI.create("https://panel.example.com/sub/abc");
        assertEquals("Семья", Sources.title(Map.of("profile-title", "base64:" + Base64.getEncoder().encodeToString("Семья".getBytes(java.nio.charset.StandardCharsets.UTF_8))), uri));
        assertEquals("family", Sources.title(Map.of("content-disposition", "attachment; filename=\"family.yaml\""), uri));
        assertEquals("panel.example.com", Sources.title(Map.of(), uri));
        assertEquals(24, Sources.hours("24"));
        assertEquals(Sources.DEFAULT_HOURS, Sources.hours("0"));
        assertEquals(Sources.DEFAULT_HOURS, Sources.hours(null));
    }

    @Test public void kitChoicesKeepOnlyWhatTheAppCanReach() throws Exception {
        String json = "{\"format\":\"mihomo\",\"skipped\":1,\"servers\":["
                + "{\"name\":\"FI1\",\"host\":\"8.8.8.8\",\"links\":[\"hy2://p@8.8.8.8:443?sni=x#FI1\",\"vless://u@8.8.8.8:443?security=reality#FI1\"],\"doors\":[\"HOP\",\"REALITY\"]},"
                + "{\"name\":\"LAN\",\"host\":\"x.local\",\"links\":[\"vless://u@x.local:443?security=tls#LAN\"],\"doors\":[\"TLS\"]}]}";
        var found = Kit.read(json);
        assertEquals(1, found.servers().size());
        assertEquals(2, found.skipped());
        assertEquals("FI1", found.servers().get(0).name());
        assertEquals(List.of("HOP", "REALITY"), Setup.doorNames(Profile.checked("", found.servers().get(0).links())));
    }

    @Test public void emptyLinksCannotBecomeDirect() {
        assertThrows(IllegalArgumentException.class, () -> new Profile("", new String[0]));
        assertThrows(IllegalArgumentException.class, () -> new Profile("8.8.8.8", new String[0]));
        assertTrue(Profile.parse(Profile.DIRECT_KEY).direct());
        assertEquals(Profile.DIRECT_KEY, Profile.DIRECT.key("direct"));
    }

    @Test public void directKeyIsNotAServer() throws Exception {
        for (String value : List.of("direct:", " direct: ", "", "invalid")) {
            var entry = new JSONObject().put("key", value);
            assertThrows(IllegalArgumentException.class, () -> Library.access(entry));
        }
    }

    @Test public void emptySubscriptionCannotEraseTheAcceptedExit() throws Exception {
        var empty = new Kit.Choice("test", "8.8.8.8", new String[0], new String[0]);
        String key = Profile.checked("8.8.4.4", new String[]{"hy2://test@8.8.8.8:443?sni=a"}).key("test");
        assertThrows(IllegalArgumentException.class, () -> Library.relinked(key, empty));
        assertThrows(IllegalArgumentException.class, () -> Kit.read("{\"servers\":[]}"));
        assertThrows(IllegalArgumentException.class, () -> Kit.read(
                "{\"servers\":[{\"host\":\"ignored\",\"links\":[],\"doors\":[]}]}"));
    }
}

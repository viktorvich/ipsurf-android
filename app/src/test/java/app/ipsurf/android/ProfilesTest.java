package app.ipsurf.android;

import java.net.*;
import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class ProfilesTest {
    private static final String HOP="hy2://device@8.8.8.8:443,20000-29999/?obfs=salamander&obfs-password=test&pcs=fixture#HOP";
    private static final String TCP="vless://fixture@8.8.8.8:443?security=tls&type=xhttp&encryption=fixture";
    @Test public void rawImportAndSameServerOnly() {
        var raw=Profile.parse(HOP+"\n"+TCP);
        assertEquals("",raw.exit());
        String key=new Profile("1.1.1.1",raw.links()).key("Мой сервер");
        assertEquals("Мой сервер",Profile.name(key));
        var parsed=Profile.parse(key);
        assertEquals("1.1.1.1",parsed.exit());
        assertArrayEquals(raw.links(),parsed.links());
        assertThrows(IllegalArgumentException.class,()->Profile.parse(HOP+"\n"+TCP.replace("8.8.8.8","8.8.4.4")));
        assertThrows(IllegalArgumentException.class,()->Profile.parse(HOP+"\n"+HOP));
        assertFalse(LocalGate.allowed("192.168.2.2:443"));
    }
    @Test public void changedAddressNeedsConsensusPerDoor() {
        var a=new Core.Door("HOP",1234,new Core.Credentials());
        var b=new Core.Door("XHTTP",2345,new Core.Credentials());
        String ip="1.1.1.1";
        assertEquals("",Probes.decide(Map.of(a,List.of(ip),b,List.of(ip))).ip());
        assertEquals("",Probes.decide(Map.of(a,List.of(ip,ip),b,List.of("8.8.4.4"))).ip());
        assertEquals(List.of(b),Probes.decide(Map.of(b,List.of(ip,ip))).doors());
    }
    @Test public void staleProfileDoesNotWaitForAdmission() throws Exception {
        var stale=new Core.Credentials();
        try (var gate=new LocalGate(new Core.Credentials(),List.of(stale));
             var s=new Socket("127.0.0.1",gate.port())) {
            gate.beginBrowsing();
            s.setSoTimeout(1000);
            gate.admit(List.of(new Core.Door("HOP",1234,new Core.Credentials())));
            LocalGate.send(s,"CONNECT example.org:443 HTTP/1.1\r\nProxy-Authorization: "+stale.header()+"\r\n\r\n");
            assertTrue(LocalGate.line(s.getInputStream()).contains("503"));
        }
    }
    @Test public void nat64ChangesOnlyDialAddress() throws Exception {
        byte[] prefix=InetAddress.getByName("64:ff9b::").getAddress();
        assertEquals(InetAddress.getByName("64:ff9b::808:804"),
                InetAddress.getByName(Route.synthesize(prefix,"8.8.8.4")));
        assertEquals(0,prefix[15]);
    }
    @Test public void noDirectUris() {
        for (String url:List.of("http://example.org","https://127.0.0.1","https://user@example.com",
                "https://[::1]","file:///tmp/one","https://x.local","https://example.org:25"))
            assertFalse(url,Browser.allowed(url));
        assertTrue(Browser.allowed("https://example.org"));
    }
}

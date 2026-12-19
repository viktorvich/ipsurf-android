package app.ipsurf.android;

import java.net.*;
import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class BoundaryTest {
    private static final String EXPECTED = "8.8.8.8";
    private static Core.Door door(int port) {
        return new Core.Door("HOP",port,new Core.Credentials());
    }

    @Test public void installerErrorsKeepTheServersReason() {
        assertEquals("Нужен VPS с Debian или Ubuntu (x86_64 или ARM64).\nНа сервере: CentOS Stream 9",
                Server.installerError("@@error os CentOS Stream 9"));
        assertEquals("Ошибка сервера apt\nE: Failed to fetch http://x/a.deb 404 Not Found E: Some files failed to download",
                Server.installerError("@@error apt E: Failed to fetch http://x/a.deb 404 Not Found E: Some files failed to download "));
        assertEquals("Имя уже занято", Server.installerError("@@error device_exists phone-1"));
        assertEquals("Ошибка сервера ", Server.installerError("@@error Bad;code"));
        assertTrue(Server.installerError("@@error apt " + "x".repeat(900)).length() < 340);
        assertFalse(Server.installerError("@@error apt a\u0007b\u202Ec").matches("(?s).*[\\p{Cntrl}&&[^\n]].*"));
    }

    /** The doors' ports are taken on 127.0.0.1 itself (no «localhost» lookup a VPN's resolver can fail), distinct
     *  and free for the core to listen on. */
    @Test public void doorPortsAreDistinctAndFreeOnLoopback() throws Exception {
        int[] ports = Core.loopbackPorts(3);
        assertEquals(3, Arrays.stream(ports).distinct().count());
        for (int port : ports)
            try (var socket = new ServerSocket(port, 1, InetAddress.getByAddress(new byte[]{127, 0, 0, 1}))) {
                assertEquals(port, socket.getLocalPort());
            }
    }

    @Test public void partialConflictClosesAllDoors() {
        Core.Door a = door(1234), b = door(2345);
        var ok = List.of(EXPECTED, EXPECTED);
        assertEquals(List.of(a), Probes.verdict(EXPECTED, Map.of(a,ok,b,List.of(EXPECTED))));
        assertTrue(Probes.verdict(EXPECTED, Map.of(a,ok,b,List.of("1.1.1.1"))).isEmpty());
        assertTrue(Probes.verdict(EXPECTED, Map.of(a,List.of(EXPECTED))).isEmpty());
    }

    @Test public void refusesUnmaskedOrLocalDestinations() {
        for (String host : List.of("127.0.0.1", "localhost","a.localhost","10.0.0.1","192.168.1.1",
                "[::1]", "127.1", "2130706433", "0x7f000001", "0.0.0.0", "169.254.169.254")) {
            assertFalse(host, LocalGate.allowed(host + ":443"));
        }
        assertFalse(LocalGate.allowed("example.org:25"));
        assertTrue(LocalGate.allowed("example.org:443"));
        // What a link carries is libXray's to read (Kit when added, Core.admit when started); Profile reads only
        // where it goes, and refuses a scheme without encryption to the server, a local name or a doubled parameter.
        for (String url : List.of("vmess://a@8.8.8.8:443?security=tls", "socks://a@8.8.8.8:1080", "http://a@8.8.8.8:80",
                "vless://a@x.local:443?security=tls", "vless://a@127.0.0.1:443?security=tls", "vless://a@[::1]:443?security=tls",
                "vless://a@8.8.8.8:443?type=xhttp&security=tls&encryption=x&security=none", "vless://a@8.8.8.8:443 ?security=tls")) {
            assertThrows(url, IllegalArgumentException.class, () -> Profile.server(url));
        }
        assertEquals("cdn.example.org", Profile.server("trojan://a@CDN.example.org:443?security=tls#T"));
        assertEquals("8.8.8.8", Profile.server("ss://YWVzLTI1Ni1nY206eA@8.8.8.8:8388#S"));
        assertEquals("8.8.8.8", Profile.server("hy2://a@8.8.8.8:443,20000-29999/?obfs=salamander"));
    }

    @Test public void waitsForProofThenRevokesLiveTunnel() throws Exception {
        InetAddress local = InetAddress.getByName("127.0.0.1");
        try (ServerSocket fake = new ServerSocket(0, 4, local); LocalGate gate = new LocalGate();
             Socket wrong = new Socket(local,gate.port()); Socket browser = new Socket(local,gate.port())) {
            String request = "CONNECT example.org:443 HTTP/1.1\r\nProxy-Authorization: ";
            try (Socket idle = new Socket(local, gate.port())) {
                idle.setSoTimeout(2000);
                LocalGate.send(idle, request + gate.account.header() + "\r\n\r\n");
                assertTrue(LocalGate.line(idle.getInputStream()).contains("503"));
            }
            gate.beginBrowsing();
            wrong.setSoTimeout(2000);
            LocalGate.send(wrong, request + new Core.Credentials().header() + "\r\n\r\n");
            assertTrue(LocalGate.line(wrong.getInputStream()).contains("407"));
            LocalGate.send(browser,request + gate.account.header() + "\r\n\r\n");
            fake.setSoTimeout(250);
            assertThrows(SocketTimeoutException.class, fake::accept);
            Core.Door door = door(fake.getLocalPort());
            gate.admit(List.of(door));
            fake.setSoTimeout(2000);
            browser.setSoTimeout(2000);
            try (Socket core = fake.accept()) {
                core.setSoTimeout(2000);
                assertEquals("CONNECT example.org:443 HTTP/1.1", LocalGate.line(core.getInputStream()));
                assertEquals(door.credentials().header(),
                        LocalGate.headers(core.getInputStream()).get("proxy-authorization"));
                LocalGate.send(core,"HTTP/1.1 200 OK\r\n\r\n");
                assertTrue(LocalGate.line(browser.getInputStream()).contains("200"));
                LocalGate.headers(browser.getInputStream());
                LocalGate.send(browser,"through gate\r\n");
                assertEquals("through gate", LocalGate.line(core.getInputStream()));
                gate.admit(List.of());
                assertEquals(-1,browser.getInputStream().read());
            }
        }
    }
}

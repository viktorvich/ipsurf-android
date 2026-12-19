package app.ipsurf.android;

import static org.junit.Assert.*;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.Test;

/** The gate gives a connection to the next proven door only while what the browser sent cannot have
 *  had an effect at the site, and reports the door that failed it (as LocalGate.swift on iPhone). */
public class GateFailoverTest {
    private static final InetAddress LOCAL = InetAddress.getLoopbackAddress();
    private static final byte[] HELLO = {0x16, 0x03, 0x01, 0x00, 0x04, 1, 2, 3, 4};

    private static Core.Door door(String kind, ServerSocket core) {
        return new Core.Door(kind, core.getLocalPort(), new Core.Credentials());
    }

    private static Socket browse(LocalGate gate) throws IOException {
        Socket browser = new Socket(LOCAL, gate.port());
        browser.setSoTimeout(8000);
        LocalGate.send(browser, "CONNECT example.org:443 HTTP/1.1\r\nProxy-Authorization: " + gate.account.header() + "\r\n\r\n");
        assertTrue(LocalGate.line(browser.getInputStream()).contains("200"));
        LocalGate.headers(browser.getInputStream());
        return browser;
    }

    /** The core accepts the CONNECT; returns what the browser sent through it (n bytes). */
    private static byte[] accept(Socket core, Core.Door door, int n) throws IOException {
        core.setSoTimeout(8000);
        InputStream in = core.getInputStream();
        assertEquals("CONNECT example.org:443 HTTP/1.1", LocalGate.line(in));
        assertEquals(door.credentials().header(), LocalGate.headers(in).get("proxy-authorization"));
        LocalGate.send(core, "HTTP/1.1 200 OK\r\n\r\n");
        return new DataInputStream(in).readNBytes(n);
    }

    @Test public void handshakeGoesToTheNextDoorWhenTheFirstClosesSilently() throws Exception {
        try (ServerSocket hop = new ServerSocket(0, 4, LOCAL); ServerSocket xhttp = new ServerSocket(0, 4, LOCAL);
             LocalGate gate = new LocalGate()) {
            var failed = new LinkedBlockingQueue<Optional<Core.Door>>();
            gate.onFailure(d -> failed.add(Optional.ofNullable(d)));
            gate.beginBrowsing();
            Core.Door first = door("HOP", hop), second = door("XHTTP", xhttp);
            gate.admit(List.of(first, second));
            hop.setSoTimeout(8000);
            xhttp.setSoTimeout(8000);
            try (Socket browser = browse(gate)) {
                browser.getOutputStream().write(HELLO);
                try (Socket core = hop.accept()) { assertArrayEquals(HELLO, accept(core, first, HELLO.length)); }
                try (Socket core = xhttp.accept()) {
                    assertArrayEquals(HELLO, accept(core, second, HELLO.length));
                    core.getOutputStream().write('S');
                    assertEquals('S', browser.getInputStream().read());
                }
            }
            assertEquals(Optional.of(first), failed.poll(5, TimeUnit.SECONDS));
        }
    }

    /** A kept connection (HTTP/2) whose door went silent: the probe asks its door and the other one; the silent
     *  door with an answering neighbour loses its connection (the browser reopens it through the next door). */
    @Test public void aStalledDoorIsLeftWhenAnotherAnswers() throws Exception {
        assertEquals("the stalled door is reported", true, stall(Set.of("XHTTP")));
    }

    /** The same stall while the door itself still answers the probe: a slow site, nothing is moved. */
    @Test public void aSlowSiteOnAnAnsweringDoorStays() throws Exception {
        assertEquals("nothing is reported", false, stall(Set.of("HOP", "XHTTP")));
    }

    /** True when the stalled door was reported and its connection ended within 8 s. */
    private static boolean stall(Set<String> answering) throws Exception {
        try (ServerSocket hop = new ServerSocket(0, 4, LOCAL); ServerSocket xhttp = new ServerSocket(0, 4, LOCAL);
             LocalGate gate = new LocalGate()) {
            var failed = new LinkedBlockingQueue<Optional<Core.Door>>();
            var asked = new LinkedBlockingQueue<List<String>>();
            gate.onFailure(d -> failed.add(Optional.ofNullable(d)));
            gate.onStall((doors, millis) -> {
                List<String> kinds = new ArrayList<>();
                Set<Core.Door> yes = new HashSet<>();
                for (var d : doors) { kinds.add(d.kind()); if (answering.contains(d.kind())) yes.add(d); }
                asked.add(kinds);
                return yes;
            });
            gate.beginBrowsing();
            Core.Door first = door("HOP", hop), second = door("XHTTP", xhttp);
            gate.admit(List.of(first, second));
            hop.setSoTimeout(8000);
            byte[] request = "GET /next HTTP/1.1\r\nHost: example.org\r\n\r\n".getBytes();
            try (Socket browser = browse(gate); Socket core = hop.accept()) {
                browser.getOutputStream().write(HELLO);
                assertArrayEquals(HELLO, accept(core, first, HELLO.length));
                core.getOutputStream().write('S');
                assertEquals('S', browser.getInputStream().read());
                browser.getOutputStream().write(request);
                assertArrayEquals(request, new DataInputStream(core.getInputStream()).readNBytes(request.length));
                // the site says nothing more through HOP
                assertEquals(List.of("HOP", "XHTTP"), asked.poll(8, TimeUnit.SECONDS));
                Optional<Core.Door> reported = failed.poll(answering.contains("HOP") ? 3 : 8, TimeUnit.SECONDS);
                if (reported == null) {
                    browser.setSoTimeout(500);
                    assertThrows(SocketTimeoutException.class, () -> browser.getInputStream().read());
                    return false;
                }
                assertEquals(Optional.of(first), reported);
                assertEquals(-1, browser.getInputStream().read());
                return true;
            }
        }
    }

    @Test public void aPostIsNeverRepeated() throws Exception {
        try (ServerSocket hop = new ServerSocket(0, 4, LOCAL); ServerSocket xhttp = new ServerSocket(0, 4, LOCAL);
             LocalGate gate = new LocalGate()) {
            gate.beginBrowsing();
            Core.Door first = door("HOP", hop);
            gate.admit(List.of(first, door("XHTTP", xhttp)));
            hop.setSoTimeout(8000);
            byte[] post = "POST /pay HTTP/1.1\r\nHost: example.org\r\nContent-Length: 1\r\n\r\nx".getBytes();
            try (Socket browser = browse(gate)) {
                browser.getOutputStream().write(post);
                try (Socket core = hop.accept()) { assertArrayEquals(post, accept(core, first, post.length)); }
                assertEquals(-1, browser.getInputStream().read());
            }
            xhttp.setSoTimeout(1000);
            assertThrows(SocketTimeoutException.class, xhttp::accept);
        }
    }

    @Test public void aSilentDoorGetsTheNextOneAlongsideAfterItsPatience() throws Exception {
        try (ServerSocket hop = new ServerSocket(0, 4, LOCAL); ServerSocket xhttp = new ServerSocket(0, 4, LOCAL);
             LocalGate gate = new LocalGate()) {
            var failed = new LinkedBlockingQueue<Optional<Core.Door>>();
            gate.onFailure(d -> failed.add(Optional.ofNullable(d)));
            gate.beginBrowsing();
            Core.Door slow = door("HOP", hop), quick = door("XHTTP", xhttp);
            gate.admit(List.of(slow, quick), Map.of(slow, 100L, quick, 100L), System.nanoTime());
            hop.setSoTimeout(8000);
            xhttp.setSoTimeout(8000);
            try (Socket browser = browse(gate); Socket silent = hop.accept()) {
                browser.getOutputStream().write(HELLO);
                assertArrayEquals(HELLO, accept(silent, slow, HELLO.length));
                long start = System.nanoTime();
                try (Socket core = xhttp.accept()) {
                    assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) >= 1000);
                    assertArrayEquals(HELLO, accept(core, quick, HELLO.length));
                    core.getOutputStream().write('S');
                    assertEquals('S', browser.getInputStream().read());
                }
                silent.setSoTimeout(3000);
                assertEquals(-1, silent.getInputStream().read()); // the slow door was let go
            }
            assertEquals(Optional.of(slow), failed.poll(5, TimeUnit.SECONDS));
        }
    }

    /** regression test: a recheck that keeps XHTTP only must not end the try through XHTTP
     *  that is still waiting for the site's first bytes. */
    @Test public void aWithdrawnDoorLeavesTheTryThroughTheDoorThatStays() throws Exception {
        try (ServerSocket hop = new ServerSocket(0, 4, LOCAL); ServerSocket xhttp = new ServerSocket(0, 4, LOCAL);
             LocalGate gate = new LocalGate()) {
            gate.beginBrowsing();
            Core.Door slow = door("HOP", hop), quick = door("XHTTP", xhttp);
            gate.admit(List.of(slow, quick), Map.of(slow, 100L, quick, 100L), System.nanoTime());
            hop.setSoTimeout(8000);
            xhttp.setSoTimeout(8000);
            try (Socket browser = browse(gate); Socket silent = hop.accept()) {
                browser.getOutputStream().write(HELLO);
                assertArrayEquals(HELLO, accept(silent, slow, HELLO.length));
                try (Socket core = xhttp.accept()) {
                    assertArrayEquals(HELLO, accept(core, quick, HELLO.length));
                    gate.admit(List.of(quick));            // the recheck proved XHTTP only
                    silent.setSoTimeout(3000);
                    assertEquals(-1, silent.getInputStream().read()); // HOP's try is let go
                    core.getOutputStream().write(new byte[]{'S', 'T'});
                    assertEquals('S', browser.getInputStream().read());
                    assertEquals('T', browser.getInputStream().read());
                    gate.admit(List.of());                 // nothing proven: what runs ends
                    assertEquals(-1, browser.getInputStream().read());
                }
            }
        }
    }

    /** An answer that began through a withdrawn door ends and is never repeated through another one. */
    @Test public void anAnswerThroughAWithdrawnDoorEnds() throws Exception {
        try (ServerSocket hop = new ServerSocket(0, 4, LOCAL); ServerSocket xhttp = new ServerSocket(0, 4, LOCAL);
             LocalGate gate = new LocalGate()) {
            gate.beginBrowsing();
            Core.Door first = door("HOP", hop), second = door("XHTTP", xhttp);
            gate.admit(List.of(first, second));
            hop.setSoTimeout(8000);
            try (Socket browser = browse(gate); Socket core = hop.accept()) {
                browser.getOutputStream().write(HELLO);
                assertArrayEquals(HELLO, accept(core, first, HELLO.length));
                core.getOutputStream().write('S');
                assertEquals('S', browser.getInputStream().read());
                gate.admit(List.of(second));
                assertEquals(-1, browser.getInputStream().read());
            }
            xhttp.setSoTimeout(1000);
            assertThrows(SocketTimeoutException.class, xhttp::accept);
        }
    }

    @Test public void replayRules() {
        assertTrue(LocalGate.replaySafe(HELLO, HELLO.length));
        byte[] get = "GET / HTTP/1.1\r\nHost: a\r\n\r\n".getBytes();
        assertTrue(LocalGate.replaySafe(get, get.length));
        byte[] two = "GET / HTTP/1.1\r\n\r\nGET /x HTTP/1.1\r\n\r\n".getBytes();
        assertFalse(LocalGate.replaySafe(two, two.length));
        byte[] post = "POST / HTTP/1.1\r\n\r\n".getBytes();
        assertFalse(LocalGate.replaySafe(post, post.length));
        byte[] data = {0x17, 0x03, 0x03, 0x00, 0x01, 9};
        assertFalse(LocalGate.replaySafe(data, data.length));
        assertEquals(3000, LocalGate.patience(null));
        assertEquals(1500, LocalGate.patience(100L));
        assertEquals(6000, LocalGate.patience(9000L));
    }

    @Test public void aKnownTransportGetsOneRebuildPerOutage() {
        var r = new Route.Recovery();
        assertEquals(-1, r.observe(Set.of("HOP"), 0));              // XHTTP never proven here: no rebuild
        assertEquals(-1, r.observe(Set.of("HOP", "XHTTP"), 1000));
        assertEquals(20000, r.observe(Set.of("HOP"), 2000));
        assertEquals(0, r.observe(Set.of("HOP"), 22000));          // one fresh core
        r.repair();
        assertEquals(-1, r.observe(Set.of("HOP"), 30000));         // still missing after it: no loop
        assertEquals(-1, r.observe(Set.of("HOP", "XHTTP"), 40000)); // back: the next outage may rebuild again
        assertEquals(20000, r.observe(Set.of("HOP"), 50000));
    }

    @Test public void aRebuildDuringSilenceIsNotCountedAsTried() {
        var r = new Route.Recovery();
        r.observe(Set.of("HOP", "XHTTP"), 0);
        r.observe(Set.of("XHTTP"), 1000);
        assertEquals(0, r.observe(Set.of("XHTTP"), 21000));       // HOP rebuilt once
        r.repair();
        r.couldNotCheck();                                         // the fresh core proved nothing (both cut)
        assertEquals(20000, r.observe(Set.of("XHTTP"), 30000));   // its rebuild was not spent: HOP may get one
        assertEquals(0, r.observe(Set.of("XHTTP"), 50000));
        r.repair();
        assertEquals(-1, r.observe(Set.of("XHTTP"), 60000));       // and only one
    }

    /** regression test: while pages exchange bytes through XHTTP the due rebuild of HOP waits,
     *  stays due and is not spent; it happens once they are quiet. */
    @Test public void aDueRebuildWaitsForQuietPages() {
        var r = new Route.Recovery();
        r.observe(Set.of("HOP", "XHTTP"), 0);
        r.observe(Set.of("XHTTP"), 1000);
        assertEquals(0, r.observe(Set.of("XHTTP"), 21000));   // due, pages busy: not started
        assertEquals(0, r.observe(Set.of("XHTTP"), 60000));   // still due a minute later
        r.repair();                                            // quiet: the one rebuild starts
        assertEquals(-1, r.observe(Set.of("XHTTP"), 70000));
    }

    @Test public void aBusyGateIsQuietFiveSecondsAfterTheLastByte() throws Exception {
        try (ServerSocket hop = new ServerSocket(0, 4, LOCAL); LocalGate gate = new LocalGate()) {
            gate.beginBrowsing();
            Core.Door only = door("HOP", hop);
            gate.admit(List.of(only));
            hop.setSoTimeout(8000);
            assertFalse(gate.busy());
            try (Socket browser = browse(gate); Socket core = hop.accept()) {
                browser.getOutputStream().write(HELLO);
                assertArrayEquals(HELLO, accept(core, only, HELLO.length));
                assertTrue(gate.busy());                           // asked, no answer yet
                core.getOutputStream().write('S');
                assertEquals('S', browser.getInputStream().read());
                assertTrue(gate.busy());                           // bytes just now
                Thread.sleep(5500);
                assertFalse(gate.busy());                          // an open, quiet connection
            }
        }
    }

    /** A recheck whose witnesses stayed silent while a site's bytes kept arriving through a door keeps that
     *  door and its connection (a slow link full of a download); the other door goes. */
    @Test public void aDoorCarryingASiteSurvivesASilentRecheck() throws Exception {
        try (ServerSocket hop = new ServerSocket(0, 4, LOCAL); ServerSocket xhttp = new ServerSocket(0, 4, LOCAL);
             LocalGate gate = new LocalGate()) {
            gate.beginBrowsing();
            Core.Door first = door("HOP", hop), second = door("XHTTP", xhttp);
            gate.admit(List.of(second, first));
            xhttp.setSoTimeout(8000);
            try (Socket browser = browse(gate); Socket core = xhttp.accept()) {
                browser.getOutputStream().write(HELLO);
                assertArrayEquals(HELLO, accept(core, second, HELLO.length));
                long asked = System.nanoTime();               // the recheck's witnesses are asked now
                core.getOutputStream().write('S');
                assertEquals('S', browser.getInputStream().read());
                assertEquals(List.of(second), gate.heardSince(asked));
                gate.keepOnly(gate.heardSince(asked));
                core.getOutputStream().write('T');
                assertEquals('T', browser.getInputStream().read()); // the download goes on
                assertEquals(List.of(), gate.heardSince(System.nanoTime()));
            }
        }
    }

    @Test public void aNewNetworkStartsANewRecordOfTransports() {
        var networkA = new Route.Recovery();
        networkA.observe(Set.of("HOP", "XHTTP"), 0);
        assertEquals(20000, networkA.observe(Set.of("XHTTP"), 1000)); // same network: HOP is known there
        var networkB = new Route.Recovery();                           // Route starts one per network
        assertEquals(-1, networkB.observe(Set.of("XHTTP"), 1000));
        assertEquals(-1, networkB.observe(Set.of("XHTTP"), 30000));   // no rebuild cuts what works on B
    }

    @Test public void tooFewAnswersIsNotADisagreement() {
        var hop = new Core.Door("HOP", 1, null);
        var xhttp = new Core.Door("XHTTP", 2, null);
        var thin = Probes.decide(Map.of(hop, List.of("93.184.215.14"), xhttp, List.of("93.184.215.14")));
        assertTrue(thin.doors().isEmpty());
        assertFalse(thin.conflict());
        var split = Probes.decide(Map.of(hop, List.of("93.184.215.14", "93.184.215.14"), xhttp, List.of("9.9.9.9")));
        assertTrue(split.doors().isEmpty());
        assertTrue(split.conflict());
        assertEquals(List.of(hop), Probes.decide(Map.of(hop, List.of("93.184.215.14", "93.184.215.14"))).doors());
    }

    @Test public void aTypedNationalDomainOpens() {
        assertEquals("https://xn--e1afmkfd.xn--p1ai/путь?q=1", Browser.ascii("https://пример.рф/путь?q=1"));
        assertEquals("https://xn--e1afmkfd.xn--p1ai:8443", Browser.ascii("https://пример.рф:8443"));
        assertEquals("https://example.org/a", Browser.ascii("https://example.org/a"));
        assertTrue(Browser.allowed(Browser.ascii("https://пример.рф/")));
        assertTrue(Browser.allowed(Browser.ascii("https://госуслуги.рф")));
        assertFalse(Browser.allowed(Browser.ascii("https://пример.local/")));
    }

    @Test public void anInstallWithoutTheTcpDoorIsExplained() {
        for (String code : List.of("web_ports_busy", "no_certificate", "xhttp_unavailable"))
            assertTrue(Server.warning(code).contains("XHTTP"));
        assertNull(Server.warning("unknown_code"));
        assertNull(Server.warning("legacy_keys"));
    }

    @Test public void httpOpensAsHttpsInsideIPSurf() {
        assertEquals("https://example.org/a?b=1#c", Browser.secure("http://example.org/a?b=1#c"));
        assertEquals("https://example.org", Browser.secure("http://example.org:80"));
        assertNull(Browser.secure("http://192.168.1.1/"));
        assertNull(Browser.secure("http://localhost/"));
        assertNull(Browser.secure("http://user@example.org/"));
        assertNull(Browser.secure("https://example.org/"));
    }
}

package app.ipsurf.android;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/**
 * The loopback door Gecko is configured with. Behind it the core has one door per transport (HOP,
 * XHTTP); a page passes only through a door whose exit the witness (Route, Probes) proved to be the
 * profile's address since this core started, fastest first.
 *
 * The core answers a CONNECT before it has reached anything, so a door is trusted with a connection
 * only once the site's first bytes came back through it ("commit"). Until then the gate keeps what the
 * browser sent and gives it to the next proven door when this one closes without an answer and what
 * it got cannot have had an effect at the site (a TLS handshake, or one idempotent request); for a TLS
 * handshake it also runs the next door alongside a door that stays silent longer than its patience.
 * A door that lost a connection is tried last and reported, and Route checks the exit again. A
 * committed connection that hears nothing while its door carries nothing for anyone is reported too.
 * The same design as LocalGate.swift of IPSurf for iPhone.
 */
final class LocalGate implements Closeable {
    private static final InetAddress LOOPBACK;
    static {
        try { LOOPBACK = InetAddress.getByAddress(new byte[]{127,0,0,1}); }
        catch (UnknownHostException impossible) { throw new AssertionError(impossible); }
    }
    private static final int REPLAY_LIMIT = 256 * 1024;
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);

    private final ServerSocket listener = new ServerSocket(0, 64, LOOPBACK);
    final Core.Credentials account;
    private final Set<String> inactive = new HashSet<>();
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final ScheduledExecutorService clock = Executors.newSingleThreadScheduledExecutor();
    private final Semaphore slots = new Semaphore(64);
    private final Set<Bridge> bridges = new HashSet<>();
    /** Proven doors, fastest first, with the witness's time through each (ms). */
    private List<Core.Door> proven = Collections.emptyList();
    private Map<Core.Door,Long> latency = Collections.emptyMap();
    /** A door that lost a connection before the site answered: tried last until proven again. */
    private final Map<Core.Door,Long> failedAt = new HashMap<>();
    /** When a site last answered through a door. */
    private final Map<Core.Door,Long> repliedAt = new HashMap<>();
    /** A stall being checked through its door (when it began, System.nanoTime), and per door until when a
     *  checked stall is not checked again unless a site answered through it since: {until, last reply}. */
    private final Map<Core.Door,Long> stallChecked = new HashMap<>();
    private final Map<Core.Door,long[]> stallCooldown = new HashMap<>();
    private volatile Consumer<Core.Door> failure = door -> {};
    private volatile StallProbe stallProbe;

    /** Asks through these doors at once whether each still carries a request within `millis`, and answers with the
     *  doors that did (RouteProbes.checkStall on iPhone). Route sets it; without one a stall is only reported. */
    interface StallProbe { Set<Core.Door> responding(List<Core.Door> doors, long millis) throws InterruptedException; }
    void onStall(StallProbe probe) { stallProbe = probe; }
    private boolean closed;
    private volatile boolean browsing;

    // Startup probes have their own authenticated core doors. Gecko receives no
    // connectivity until the first navigation explicitly requested from the UI.
    void beginBrowsing() { browsing = true; }

    /** Told when a door failed a connection (the door) or no door could carry one (null). */
    void onFailure(Consumer<Core.Door> listener) { failure = listener; }

    LocalGate() throws IOException { this(new Core.Credentials(), List.of()); }

    LocalGate(Core.Credentials account, List<Core.Credentials> others) throws IOException {
        this.account = account;
        for (var c : others) inactive.add(c.header());
        pool.execute(() -> {
            while (!listener.isClosed()) {
                try {
                    Socket client = listener.accept();
                    if (!slots.tryAcquire()) { client.close(); continue; }
                    pool.execute(() -> serve(client));
                } catch (IOException | RejectedExecutionException e) {
                    close();
                }
            }
        });
        clock.scheduleWithFixedDelay(this::sweep, 2, 2, TimeUnit.SECONDS);
    }

    int port() { return listener.getLocalPort(); }

    void admit(List<Core.Door> doors) { admit(doors, Map.of(), System.nanoTime()); }

    /** The doors proven since `since` (System.nanoTime), fastest first. Every connection through a
     *  withdrawn door ends; a door that failed before this proof began stays last until it answers. */
    synchronized void admit(List<Core.Door> doors, Map<Core.Door,Long> millis, long since) {
        proven = List.copyOf(doors);
        latency = Map.copyOf(millis);
        failedAt.entrySet().removeIf(e -> !proven.contains(e.getKey()) || e.getValue() < since);
        repliedAt.keySet().retainAll(proven);
        stallChecked.keySet().retainAll(proven);
        stallCooldown.keySet().retainAll(proven);
        for (Bridge b : new ArrayList<>(bridges)) b.revoke();
        notifyAll();
    }

    /** A TLS server answers a ClientHello within about the time the witness's whole request took
     *  through the same door; twice that, within 1.5-6 s, before the next door joins in. */
    static long patience(Long witnessMillis) {
        if (witnessMillis == null || witnessMillis < 0) return 3000;
        return Math.min(Math.max(witnessMillis * 2, 1500), 6000);
    }

    /** Bytes that may reach a site a second time: TLS handshake records only, or exactly one request
     *  of an idempotent method (RFC 9110 9.2.2). A POST and anything after it are never repeated. */
    static boolean replaySafe(byte[] data, int size) { return handshakeOnly(data, size) || idempotent(data, size); }

    static boolean handshakeOnly(byte[] data, int size) {
        if (size <= 0) return false;
        int offset = 0;
        while (offset < size) {
            if (data[offset] != 0x16) return false;
            if (offset + 5 > size) return true; // the rest of this record is still coming
            offset += 5 + ((data[offset + 3] & 0xff) << 8 | (data[offset + 4] & 0xff));
        }
        return true;
    }

    static boolean idempotent(byte[] data, int size) {
        String head = new String(data, 0, Math.min(size, 9), StandardCharsets.US_ASCII);
        int space = head.indexOf(' ');
        if (space < 0 || !Set.of("GET","HEAD","OPTIONS","TRACE").contains(head.substring(0, space))) return false;
        for (int i = 3; i < size; i++) {
            if (data[i-3] == '\r' && data[i-2] == '\n' && data[i-1] == '\r' && data[i] == '\n') return i == size - 1;
        }
        return true;
    }

    /** The proven doors through which a site's bytes arrived since `since` (System.nanoTime). */
    synchronized List<Core.Door> heardSince(long since) {
        var list = new ArrayList<Core.Door>();
        for (var d : proven) if (repliedAt.getOrDefault(d, 0L) >= since) list.add(d);
        return list;
    }

    /** These doors stay, every other one goes; what the gate knows about them is kept. */
    synchronized void keepOnly(List<Core.Door> doors) { admit(doors, latency, 0); }

    /** Pages exchange bytes: a connection still choosing its door, or bytes either way in the last 5 s. */
    synchronized boolean busy() {
        long now = System.nanoTime();
        for (Bridge b : bridges) if (b.committed == null && b.spoke || now - b.active < 5 * SECOND) return true;
        return false;
    }

    private synchronized List<Core.Door> acquire() throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
        while (!closed && proven.isEmpty()) {
            long left = end - System.nanoTime();
            if (left <= 0) return null;
            TimeUnit.NANOSECONDS.timedWait(this, left);
        }
        if (closed) return null;
        var list = new ArrayList<Core.Door>();
        for (var d : proven) if (!failedAt.containsKey(d)) list.add(d);
        for (var d : proven) if (failedAt.containsKey(d)) list.add(d);
        return list;
    }

    static boolean allowed(String target) {
        String[] parts = target.toLowerCase(Locale.ROOT).split(":", -1);
        if (parts.length != 2 || !parts[1].matches("[1-9][0-9]{0,4}")) return false;
        int port = Integer.parseInt(parts[1]);
        if (port == 25 || port > 65535) return false;
        String host = parts[0];
        if (Profile.publicIp(host)) return true;
        if (host.length() > 253 || host.endsWith(".localhost") || host.endsWith(".local")
                || host.endsWith(".internal") || host.endsWith(".home.arpa")) return false;
        String[] labels = host.split("\\.", -1);
        if (labels.length < 2 || !labels[labels.length-1].matches("[a-z][a-z0-9-]+")) return false;
        for (String label : labels) {
            if (!label.matches("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")) return false;
        }
        return true;
    }

    // Never consume any TLS bytes following the final CRLF.
    static String line(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        while (b.length() < 8192) {
            int c = in.read();
            if (c == '\r' && in.read() == '\n') return b.toString();
            if ((c < 32 && c != '\t') || c > 126) throw new IOException("Invalid header");
            b.append((char)c);
        }
        throw new IOException("Long header");
    }

    static Map<String,String> headers(InputStream in) throws IOException {
        Map<String,String> result = new HashMap<>();
        int left = 32768;
        while (left > 0) {
            String h = line(in);
            if (h.isEmpty()) return result;
            left -= h.length() + 2;
            int split = h.indexOf(':');
            if (split <= 0) throw new IOException("Malformed header");
            String name = h.substring(0, split).toLowerCase(Locale.ROOT);
            if (result.containsKey(name) && name.equals("proxy-authorization")) throw new IOException();
            result.put(name, h.substring(split + 1).trim());
        }
        throw new IOException("Too many headers");
    }

    static void send(Socket s, String message) throws IOException {
        s.getOutputStream().write(message.getBytes(StandardCharsets.US_ASCII));
        s.getOutputStream().flush();
    }

    /** The witness's own way through one door (Probes): CONNECT and the core's «200». */
    static Socket connect(Core.Door door, String target) throws IOException {
        Socket upstream = new Socket(Proxy.NO_PROXY);
        try {
            open(upstream, door, target);
            return upstream;
        } catch (IOException e) {
            disconnect(upstream);
            throw e;
        }
    }

    private static void open(Socket upstream, Core.Door door, String target) throws IOException {
        if (!allowed(target)) throw new IOException("Forbidden destination");
        upstream.connect(new InetSocketAddress(LOOPBACK, door.port()), 2000);
        upstream.setTcpNoDelay(true);
        upstream.setSoTimeout(8000);
        send(upstream, "CONNECT " + target + " HTTP/1.1\r\nHost: " + target +
                "\r\nProxy-Authorization: " + door.credentials().header() + "\r\n\r\n");
        InputStream in = upstream.getInputStream();
        if (!line(in).matches("HTTP/1\\.[01] 200( .*)?")) throw new IOException("Door closed");
        headers(in);
    }

    private void serve(Socket client) {
        Bridge bridge = null;
        try (client) {
            client.setSoTimeout(8000);
            InputStream in = client.getInputStream();
            String[] request = line(in).split(" ");
            Map<String,String> fields = headers(in);
            if (request.length != 3 || !request[0].equals("CONNECT") ||
                    !request[2].matches("HTTP/1\\.[01]") || !allowed(request[1])) {
                reject(client, "403 Forbidden", ""); return;
            }
            if (!browsing || inactive.contains(fields.get("proxy-authorization"))) { reject(client, "503 No navigation", ""); return; }
            if (!account.header().equals(fields.get("proxy-authorization"))) {
                reject(client, "407 Proxy Authentication Required", "Proxy-Authenticate: Basic realm=\"IPSurf\"\r\n");
                return;
            }
            List<Core.Door> doors = acquire();
            if (doors == null) { reject(client, "503 Checking exit", ""); return; }
            bridge = new Bridge(client, request[1], doors);
            synchronized (this) {
                if (closed) return;
                bridges.add(bridge);
            }
            client.setSoTimeout(300000);
            send(client, "HTTP/1.1 200 Connection Established\r\n\r\n");
            bridge.start();
            bridge.readClient(in);
        } catch (IOException | InterruptedException | RejectedExecutionException ignored) {
            // A failed CONNECT ends here. No direct path.
        } finally {
            if (bridge != null) bridge.stop();
            slots.release();
        }
    }

    private static void reject(Socket client, String status, String extra) throws IOException {
        send(client, "HTTP/1.1 " + status + "\r\n" + extra + "Content-Length: 0\r\nConnection: close\r\n\r\n");
    }

    private static void disconnect(Closeable c) {
        try { if (c != null) c.close(); } catch (IOException ignored) {}
    }

    private void report(Core.Door door) {
        var listener = failure;
        later(() -> listener.accept(door), 0);
    }

    /** Timers of a closing gate are simply not run. */
    private void later(Runnable task, long millis) {
        try { clock.schedule(task, millis, TimeUnit.MILLISECONDS); } catch (RejectedExecutionException closing) {}
    }

    /** A door lost a connection before the site answered through it: last from now on, and Route looks. */
    private synchronized void doorFailed(Core.Door door) {
        if (proven.contains(door)) failedAt.put(door, System.nanoTime());
        report(door);
    }

    /** A committed connection waits for its site while nothing at all comes through its door. A connection the
     *  browser keeps (HTTP/2) cannot move by itself: after the door's patience, at least 2 s, that door and the
     *  other proven doors are asked at once (the stall probe); a door that stays silent while another answers is
     *  left: its silent connections end, so the browser reopens them through the gate's next door, and Route
     *  re-checks. On iPhone: LocalGate.sweep and RouteProbes.checkStall. */
    private void sweep() {
        List<Core.Door> stalled = new ArrayList<>();
        synchronized (this) {
            long now = System.nanoTime();
            for (Bridge b : bridges) {
                Attempt a = b.committed;
                long asked = b.asked;
                if (a == null || asked == 0 || !proven.contains(a.door) || stallChecked.containsKey(a.door)) continue;
                long limit = Math.max(2000, patience(latency.get(a.door))) * 1000000L;
                long replied = repliedAt.getOrDefault(a.door, 0L);
                if (now - Math.max(b.heard, asked) < limit || replied >= asked) continue;
                long[] cool = stallCooldown.get(a.door);
                if (cool != null && now < cool[0] && replied <= cool[1]) continue;
                stallChecked.put(a.door, now);
                stalled.add(a.door);
            }
        }
        for (var door : stalled) checkStall(door);
    }

    private void checkStall(Core.Door door) {
        List<Core.Door> doors = new ArrayList<>();
        long started, millis;
        synchronized (this) {
            started = stallChecked.get(door);
            doors.add(door);
            for (var other : proven) if (!other.equals(door)) doors.add(other);
            Long witness = latency.get(door);
            millis = Math.min(8000, Math.max(2500, (witness == null ? 1000 : witness) * 5 / 2));
        }
        var probe = stallProbe;
        if (probe == null) { stalled(door, started, Set.of()); return; }
        try {
            pool.execute(() -> {
                Set<Core.Door> responding;
                try { responding = probe.responding(doors, millis); } catch (Exception failed) { responding = Set.of(); }
                stalled(door, started, responding);
            });
        } catch (RejectedExecutionException closing) {}
    }

    private void stalled(Core.Door door, long started, Set<Core.Door> responding) {
        boolean move = false;
        synchronized (this) {
            Long checking = stallChecked.get(door);
            if (checking == null || checking != started) return;
            stallChecked.remove(door);
            long now = System.nanoTime(), replied = repliedAt.getOrDefault(door, 0L);
            boolean healthy = responding.contains(door) || replied >= started;
            // A healthy door is not asked again for a minute unless a site answers through it in between.
            stallCooldown.put(door, new long[] {now + (healthy ? 60 : 5) * SECOND, replied});
            if (healthy || !proven.contains(door)) return;
            for (var other : proven)
                if (!other.equals(door) && (responding.contains(other) || repliedAt.getOrDefault(other, 0L) >= started)) move = true;
            if (move) {
                failedAt.put(door, now);
                long patience = patience(latency.get(door)) * 1000000L;
                for (Bridge b : new ArrayList<>(bridges)) {
                    Attempt a = b.committed;
                    if (a != null && a.door.equals(door) && now - b.heard > patience) b.stopLocked();
                }
            }
        }
        report(move ? door : null);
    }

    /** One try through one door of the core. */
    private static final class Attempt {
        final Core.Door door;
        final Socket socket = new Socket(Proxy.NO_PROXY);
        final long started = System.nanoTime();
        final Object writing = new Object();
        boolean accepted, patience;
        int sent;
        Attempt(Core.Door door) { this.door = door; }
    }

    /** One browser connection: the doors tried for it until one carries the site's answer.
     *  Its state is guarded by the gate's monitor; socket writes happen outside it. */
    private final class Bridge {
        private final Socket client;
        private final String target;
        private final ArrayDeque<Core.Door> candidates;
        private final List<Attempt> attempts = new ArrayList<>();
        private byte[] pending = new byte[16384];
        private int size;
        private boolean replayable = true, single, retried, stopped, spoke;
        volatile Attempt committed;
        volatile long heard = System.nanoTime(), asked, active = heard;
        private long marked;

        Bridge(Socket client, String target, List<Core.Door> doors) {
            this.client = client;
            this.target = target;
            this.candidates = new ArrayDeque<>(doors);
        }

        void start() {
            synchronized (LocalGate.this) { next(); }
            // A connection whose doors all stay silent ends too.
            later(() -> {
                boolean silent;
                boolean asked;
                synchronized (LocalGate.this) { silent = !stopped && committed == null; asked = spoke; }
                // A socket the browser opened and never used is no sign of a broken route.
                if (silent) { if (asked) report(null); stop(); }
            }, 40000);
        }

        /** Dial the next candidate; with nothing left and nothing running, the connection ends. */
        private void next() {
            if (stopped || committed != null) return;
            if (candidates.isEmpty() || !replayable) {
                if (attempts.isEmpty()) { report(null); stopLocked(); }
                return;
            }
            Attempt a = new Attempt(candidates.poll());
            attempts.add(a);
            try { pool.execute(() -> run(a)); }
            catch (RejectedExecutionException closing) { stopLocked(); }
        }

        private void run(Attempt a) {
            try {
                open(a.socket, a.door, target);
                a.socket.setSoTimeout(45000);
                synchronized (LocalGate.this) {
                    if (stopped || !attempts.contains(a)) return;
                    a.accepted = true;
                }
                forward(a);
                InputStream in = a.socket.getInputStream();
                byte[] chunk = new byte[65536];
                int n = in.read(chunk);
                if (n < 0) throw new EOFException();
                if (!commit(a)) return;
                OutputStream to = client.getOutputStream();
                a.socket.setSoTimeout(300000);
                do {
                    to.write(chunk, 0, n);
                    to.flush();
                    heard();
                } while ((n = in.read(chunk)) >= 0);
                stop();
            } catch (IOException | RejectedExecutionException e) {
                if (committed == a) stop(); else lost(a);
            }
        }

        private void heard() {
            long now = System.nanoTime();
            heard = now;
            active = now;
            asked = 0;
            if (now - marked > SECOND) {
                marked = now;
                synchronized (LocalGate.this) { if (committed != null) repliedAt.put(committed.door, now); }
            }
        }

        /** The site's first bytes through this door decide it. */
        private boolean commit(Attempt a) {
            List<Core.Door> silent = new ArrayList<>();
            synchronized (LocalGate.this) {
                if (stopped || committed != null || !attempts.contains(a)) return false;
                committed = a;
                for (Attempt other : attempts) {
                    if (other == a) continue;
                    disconnect(other.socket);
                    // It was asked first and stayed silent while this one answered.
                    if (other.started < a.started) silent.add(other.door);
                }
                attempts.clear();
                attempts.add(a);
                long now = System.nanoTime();
                heard = now;
                asked = 0;
                repliedAt.put(a.door, now);
                failedAt.remove(a.door);
                LocalGate.this.notifyAll();
            }
            for (var door : silent) doorFailed(door);
            forward(a);
            return true;
        }

        /** A door closed or failed before the site answered through it. */
        private void lost(Attempt a) {
            synchronized (LocalGate.this) {
                if (!attempts.remove(a)) return;
                disconnect(a.socket);
                // What already went through this door may have reached the site: another door gets it
                // only if that cannot have had an effect there.
                if (a.sent > 0 && !replaySafe(pending, size)) replayable = false;
                // The only door left closed before answering (a stream lost on the way): what may be
                // repeated is tried through it once more, after a moment.
                if (attempts.isEmpty() && candidates.isEmpty() && replayable && !retried && !stopped) {
                    retried = true;
                    candidates.add(a.door);
                    later(() -> { synchronized (LocalGate.this) { next(); } }, 300);
                    return;
                }
                if (attempts.isEmpty()) next();
            }
            doorFailed(a.door);
        }

        /** Non-handshake bytes never go to two doors at once; what cannot be repeated disables replay. */
        private void single(boolean disableReplay) {
            single = true;
            if (disableReplay) replayable = false;
            if (attempts.size() <= 1) return;
            Attempt keeper = attempts.get(0);
            for (Attempt a : attempts) if (a.accepted) { keeper = a; break; }
            for (Attempt a : attempts) if (a != keeper) disconnect(a.socket);
            attempts.clear();
            attempts.add(keeper);
        }

        /** A TLS site answers the ClientHello at once; a door silent for longer than its patience
         *  after receiving the handshake gets the next door alongside (never for other protocols). */
        private void armPatience(Attempt a) {
            if (a.patience) return;
            a.patience = true;
            later(() -> {
                synchronized (LocalGate.this) {
                    if (stopped || committed != null || single || attempts.isEmpty()
                            || attempts.get(attempts.size() - 1) != a || !replayable || !handshakeOnly(pending, size)) return;
                    if (candidates.isEmpty()) report(null);
                    next();
                }
            }, patience(latency.get(a.door)));
        }

        /** Bring a door up to date with what the browser has sent so far. */
        private void forward(Attempt a) {
            synchronized (a.writing) {
                byte[] out;
                synchronized (LocalGate.this) {
                    if (stopped || !a.accepted || !attempts.contains(a) || size <= a.sent) return;
                    boolean handshake = handshakeOnly(pending, size);
                    if (attempts.size() > 1 && !handshake) {
                        single(true);
                        if (!attempts.contains(a)) return;
                    }
                    out = Arrays.copyOfRange(pending, a.sent, size);
                    if (committed == a || !replayable && attempts.size() == 1) {
                        size = 0; // nothing of it can be sent anywhere else any more
                        a.sent = 0;
                        LocalGate.this.notifyAll();
                    } else {
                        a.sent = size;
                    }
                    if (committed == null && !single && replayable && handshake) armPatience(a);
                }
                try {
                    a.socket.getOutputStream().write(out);
                    a.socket.getOutputStream().flush();
                } catch (IOException e) {
                    if (committed == a) stop(); else lost(a);
                }
            }
        }

        /** What the browser sends: kept (bounded) until a door commits, then passed straight on. */
        void readClient(InputStream in) throws IOException, InterruptedException {
            byte[] chunk = new byte[65536];
            for (int n; (n = in.read(chunk)) >= 0;) {
                List<Attempt> targets = new ArrayList<>();
                synchronized (LocalGate.this) {
                    if (stopped) return;
                    spoke = true;
                    active = System.nanoTime();
                    if (size + n > pending.length) pending = Arrays.copyOf(pending, Math.max(size + n, pending.length * 2));
                    System.arraycopy(chunk, 0, pending, size, n);
                    size += n;
                    if (committed == null) {
                        boolean over = size > REPLAY_LIMIT;
                        if (over || !handshakeOnly(pending, size))
                            single(over || attempts.size() > 1 || !replaySafe(pending, size));
                    } else if (asked == 0) asked = System.nanoTime();
                    for (Attempt a : attempts) if (a.accepted) targets.add(a);
                }
                for (Attempt a : targets) forward(a);
                synchronized (LocalGate.this) {
                    while (!stopped && committed == null && size >= REPLAY_LIMIT) LocalGate.this.wait(1000);
                }
            }
            // The browser finished sending: the site may still answer through the committed door.
            Attempt a = committed;
            if (a == null) return;
            forward(a);
            try { a.socket.shutdownOutput(); } catch (IOException ignored) {}
            synchronized (LocalGate.this) { while (!stopped) LocalGate.this.wait(); }
        }

        /** A withdrawn door cannot carry new bytes or receive a retry. An answer that began through it
         *  ends (nothing is repeated elsewhere); while no door has answered yet, only the tries through
         *  withdrawn doors go and a try through a door that stays carries on. */
        void revoke() {
            candidates.removeIf(d -> !proven.contains(d));
            if (committed != null) {
                if (!proven.contains(committed.door)) stopLocked();
                return;
            }
            for (Attempt a : new ArrayList<>(attempts)) {
                if (proven.contains(a.door)) continue;
                attempts.remove(a);
                disconnect(a.socket);
                if (a.sent > 0 && !replaySafe(pending, size)) replayable = false;
            }
            if (!attempts.isEmpty()) return;
            if (candidates.isEmpty() || !replayable) stopLocked();
            else next();
        }

        void stop() { synchronized (LocalGate.this) { stopLocked(); } }

        private void stopLocked() {
            if (stopped) return;
            stopped = true;
            bridges.remove(this);
            disconnect(client);
            for (Attempt a : attempts) disconnect(a.socket);
            attempts.clear();
            LocalGate.this.notifyAll();
        }
    }

    @Override public synchronized void close() {
        closed = true;
        admit(Collections.emptyList());
        disconnect(listener);
        pool.shutdownNow();
        clock.shutdownNow();
    }
}

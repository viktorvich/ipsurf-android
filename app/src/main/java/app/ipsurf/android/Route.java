package app.ipsurf.android;

import android.content.*;
import android.net.*;
import android.os.*;
import java.net.*;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;

final class Route extends ConnectivityManager.NetworkCallback implements ServiceConnection {
    private final Context app;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ScheduledThreadPoolExecutor serial = new ScheduledThreadPoolExecutor(1);
    private ScheduledFuture<?> timer;
    private Network network;
    private String dial;
    private IBinder engine;
    private long generation;
    private Browser browser;
    private State state = new State("Ожидаем сеть",null,null);
    /** What the person sees: the words of the bar, the time zone once pages may go (null until then), an exit
     *  waiting for the person's word, and the country sites take the exit for (null on «Напрямую»). */
    record State(String text,String zone,String proposal,Probes.Region region) {
        State(String text,String zone,String proposal) { this(text,zone,proposal,null); }
        boolean ready() { return zone != null; }
    }
    final LocalGate gate;
    /** The connection in use: the profile's own, or a new key to the same server while it is tried. */
    volatile Profile profile;
    /** While a new key is tried: the saved access it replaces only once it proved the exit (review
     *  regression test), and since when the tries failed. */
    private Profile previous;
    private long trialSince = -1;
    private final Library library;
    /** The profile and the server this process goes out through. */
    private final String id, server;
    /** The device's own time zone, read before Gecko is given the profile's («Напрямую» keeps it). */
    private final boolean trusted;
    private final String ownZone = java.util.TimeZone.getDefault().getID();
    /** The first door of the last proof: a subscription is fetched through it (never the device's own way). */
    private volatile Core.Door proven;
    private final ConnectivityManager manager;
    private boolean closed;
    /** Checks wait while the app is not on screen; the one that came due runs on return. */
    private boolean foreground = true;
    private Runnable due;
    /** The running core's doors once a proof admitted them, and when a failure last asked for a check. */
    private Core.Door[] running;
    private long troubleAt;
    /** Seconds to the next look while a door is missing: 30 for a fresh core, doubling to 300. */
    private long missingDelay = 30;
    /** No proof yet (as on iPhone): the same core is asked again after 1, 2, 4, 8, 15 s, and a fresh
     *  core starts only after 20 s without a proof, then 40, 80, 120 s, never every few seconds. */
    private long unprovenSince = -1, unprovenPatience = 20000, retryDelay = 1000;
    /** Which transports worked is a fact of one network: a new network starts a new record. */
    private Recovery recovery = new Recovery();
    /** The links under the default network (a VPN reports the transports of the one it runs over). */
    private int link = -1;
    static final long TRIAL = 40000;

    Route(Context context, Library library) throws Exception {
        app = context.getApplicationContext();
        this.library = library;
        id = library.id();
        server = library.serverId();
        Profile saved = Objects.requireNonNull(library.profile());
        Profile next = library.next();
        trusted = library.trusted(server);
        profile = next != null ? next : saved;
        previous = next != null ? saved : null;
        var others = new ArrayList<Core.Credentials>();
        library.all().keys().forEachRemaining(id -> {
            if (!id.equals(library.id())) others.add(library.account(id));
        });
        gate = new LocalGate(library.account(library.id()),others);
        // The exit -> time zone cache keeps the running profile's exit only: no list of past servers.
        var region = app.getSharedPreferences("region",Context.MODE_PRIVATE);
        var stale = region.edit();
        for (String exit : region.getAll().keySet()) if (!exit.equals(profile.exit())) stale.remove(exit);
        stale.apply();
        gate.onFailure(door -> recheckSoon());
        gate.onStall(Probes::responding);
        manager = app.getSystemService(ConnectivityManager.class);
        serial.setRemoveOnCancelPolicy(true);
        if (!app.bindService(new Intent(app, Engine.class), this,Context.BIND_AUTO_CREATE)) {
            gate.close();
            throw new IllegalStateException();
        }
        manager.registerDefaultNetworkCallback(this);
    }

    synchronized void close() {
        if (closed) return;
        closed = true;
        ++generation;
        browser = null;
        gate.close();
        manager.unregisterNetworkCallback(this);
        app.unbindService(this);
        serial.shutdownNow();
    }
    synchronized void attach(Browser b) {
        browser = b;
        if (b != null) b.update(state);
    }
    @Override public synchronized void onServiceConnected(ComponentName name, IBinder service) {
        engine = service;
        restart();
    }
    @Override public synchronized void onServiceDisconnected(ComponentName name) {
        engine = null;
        restart();
        // Android reconnects this binding itself, except when it killed :core for a call made while
        // the freezer held it (FREEZER BINDER TRANSACTION, measured on the Fold 16.12): then bind again.
        ui.postDelayed(() -> { synchronized (this) { if (engine == null) rebind(); } },3000);
    }
    @Override public synchronized void onBindingDied(ComponentName name) {
        engine = null;
        restart();
        rebind();
    }
    private void rebind() {
        if (closed) return;
        try { app.unbindService(this); } catch (IllegalArgumentException notBound) { /* already gone */ }
        if (!app.bindService(new Intent(app, Engine.class), this,Context.BIND_AUTO_CREATE))
            show(generation,"Ядро не запускается · повторить",null,null);
    }
    @Override public synchronized void onAvailable(Network n) {
        if (!n.equals(network)) { recovery = new Recovery(); link = -1; }
        network = n;
        dial = null;
        restart();
    }
    /** A VPN of another app (Clash Meta on the Fold) stays the same Network when it moves between Wi-Fi
     *  and mobile data; only its transports change. For the doors that is a new network, as on iPhone
     *  (pathChanged): a new record of transports and a fresh core. */
    @Override public synchronized void onCapabilitiesChanged(Network n, NetworkCapabilities caps) {
        if (!n.equals(network)) return;
        int next = links(caps);
        if (link == -1 || next == link) { link = next; return; }
        link = next;
        recovery = new Recovery();
        settle();
    }
    /** Pages wait from this moment and a fresh core starts once the path has been still for 1.5 s (as on
     *  iPhone): a move between links comes in steps (Wi-Fi, both, mobile data) and costs one core. */
    private void settle() {
        long current = ++generation;
        running = null;
        due = null;
        gate.admit(List.of());
        if (timer != null) timer.cancel(false);
        show(current,previous != null ? "Проверяем новый ключ" : "Проверяем выход",null,null);
        ui.postDelayed(() -> { synchronized (this) { if (current == generation) restart(); } },1500);
    }
    static int links(NetworkCapabilities caps) {
        int bits = 0;
        for (int t : new int[]{NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.TRANSPORT_CELLULAR,
                NetworkCapabilities.TRANSPORT_ETHERNET, NetworkCapabilities.TRANSPORT_BLUETOOTH})
            if (caps.hasTransport(t)) bits |= 1 << t;
        return bits;
    }
    @Override public synchronized void onLinkPropertiesChanged(Network n, LinkProperties props) {
        if (!n.equals(network)) return;
        String next = address(profile.host(), props);
        if (!next.equals(dial)) { dial = next; restart(); }
    }
    @Override public synchronized void onLost(Network n) {
        if (n.equals(network)) { network = null; dial = null; recovery = new Recovery(); restart(); }
    }

    static String address(String host, LinkProperties props) {
        if (Profile.ipv4(host) == -1) return host;
        if (Build.VERSION.SDK_INT < 30 || props == null || props.getNat64Prefix() == null) return host;
        for (RouteInfo route : props.getRoutes())
            if (route.isDefaultRoute() && route.getDestination().getAddress() instanceof Inet4Address) return host;
        IpPrefix prefix = props.getNat64Prefix();
        if (prefix.getPrefixLength() != 96) return host;
        return synthesize(prefix.getAddress().getAddress(), host);
    }
    static String synthesize(byte[] prefix,String host) {
        Profile.require(prefix.length == 16 && Profile.endpoint(host));
        byte[] address = prefix.clone();
        int ip = Profile.ipv4(host);
        for (int i=0; i<4; i++) address[15-i] = (byte)(ip >>> (i*8));
        try { return InetAddress.getByAddress(address).getHostAddress(); }
        catch (UnknownHostException impossible) { throw new AssertionError(impossible); }
    }

    synchronized void restart() {
        if (closed) return;
        long current = ++generation;
        running = null;
        due = null;
        unprovenSince = -1;
        retryDelay = 1000;
        recovery.interrupt();
        if (network == null || dial == null) trialSince = -1; // a new access gets its 40 s only with a network
        gate.admit(List.of());
        if (timer != null) timer.cancel(true);
        IBinder service = engine;
        show(current, network == null || dial == null ? "Ожидаем сеть" :
                service == null ? "Запускаем ядро" : previous != null ? "Проверяем новый ключ" : "Проверяем выход",null,null);
        if (service == null) return;
        if (network != null && dial != null) timer = serial.schedule(() -> check(current,null),0,TimeUnit.SECONDS);
        else serial.execute(() -> { try { Engine.run(service,null,null); } catch (Exception ignored) {} });
    }

    private void show(long current,String message,String zone,String proposal) { show(current,message,zone,proposal,null); }
    private void show(long current,String message,String zone,String proposal,Probes.Region region) {
        state = new State(message,zone,proposal,region);
        ui.post(() -> {
            synchronized (this) {
                if (current == generation && browser != null) browser.update(state);
            }
        });
    }

    private void check(long current,Core.Door[] alive) {
        IBinder service;
        String address;
        synchronized (this) {
            if (current != generation) return;
            if (!foreground) { due = () -> check(current,alive); return; }
            service = engine;
            address = dial;
            if (alive == null) missingDelay = 30;
            if (previous != null && trialSince < 0) trialSince = SystemClock.elapsedRealtime();
        }
        String step = "ядро";
        Core.Door[] doors = alive;
        long started = System.nanoTime();
        boolean disagree = false;
        if (profile.direct()) { direct(current,service,alive); return; }
        try {
            if (doors == null) doors = Engine.run(service,profile,address);
            step = "выход";
            started = System.nanoTime();
            var result = Probes.verify(doors);
            synchronized (this) {
                if (current != generation || !service.isBinderAlive()) return;
                if (result.doors().isEmpty()) {
                    if (result.conflict()) { gate.admit(List.of()); disagree = true; step = "нет согласия о выходе"; }
                    throw new IllegalStateException();
                }
                if (!result.ip().equals(profile.exit()) && profile.exit().isEmpty() && previous == null && trusted) {
                    // A server of a subscription the person chose knowing its address would change: its first proven
                    // exit is its own from now on (a later change still asks).
                    profile = new Profile(result.ip(), profile.links());
                    Profile settled = profile;
                    ui.post(() -> {
                        try {
                            var entry = library.servers().optJSONObject(server);
                            if (entry != null) library.settle(server, settled.key(entry.optString("name")));
                        } catch (RuntimeException unsaved) { /* asked again after the next start */ }
                    });
                }
                if (!result.ip().equals(profile.exit())) {
                    gate.admit(List.of());
                    show(current,profile.exit().isEmpty() ? "Подтвердите адрес выхода" :
                            "Адрес выхода изменился",null,result.ip());
                    return;
                }
                if (state.ready()) gate.admit(result.doors(),result.millis(),started);
            }
            step = "страна";
            var cache = app.getSharedPreferences("region",Context.MODE_PRIVATE);
            Probes.Region region = Probes.Region.read(cache.getString(profile.exit(),""));
            if (region == null) {
                try { region = Probes.region(result.doors().get(0)); }
                catch (IOException unknown) {
                    // Pages wait with the reason: the server's clock is not known (regression test).
                    step = "часовой пояс сервера не известен: " + unknown.getMessage();
                    throw unknown;
                }
                cache.edit().putString(profile.exit(),region.json()).apply();
            }
            String zone = region.zone();
            StringJoiner kinds = new StringJoiner(" + ");
            for (var d : result.doors()) kinds.add(d.kind());
            // A door that did not show the exit is said, not hidden: «HOP · резерв XHTTP не отвечает».
            StringJoiner silent = new StringJoiner(" + ");
            for (var d : doors) if (!result.doors().contains(d)) silent.add(d.kind());
            String spare = silent.length() == 0 ? "" : " · резерв " + silent + " не отвечает";
            synchronized (this) {
                if (current != generation || !service.isBinderAlive()) return;
                gate.admit(result.doors(),result.millis(),started);
                show(current,kinds + spare + " · " + zone + " · выход проверен",zone,null,region);
                proven = result.doors().get(0);
                if (previous != null) {
                    // The new key reached its exit: now it replaces the saved access.
                    previous = null;
                    trialSince = -1;
                    ui.post(() -> { try { library.promote(server); } catch (RuntimeException unsaved) { /* tried again next start */ } });
                }
                running = doors;
                unprovenSince = -1;
                unprovenPatience = 20000;
                retryDelay = 1000;
                Set<String> proven = new HashSet<>();
                for (var d : result.doors()) proven.add(d.kind());
                long repair = foreground ? recovery.observe(proven,SystemClock.elapsedRealtime()) : -1;
                // The rebuild of a missing door ends every connection: it waits while pages exchange
                // bytes through the door that works (regression test).
                if (repair == 0 && !gate.busy()) { recovery.repair(); restart(); return; }
                // All doors proven: the next look in 10 min (as on iPhone). A door missing: sooner,
                // 30 s doubling to 5 min, or when its one rebuild is due. Failures ask at once.
                boolean missing = result.doors().size() < doors.length;
                long delay = missing ? (repair > 0 ? Math.min(missingDelay * 1000,repair) : missingDelay * 1000) : 600000;
                Core.Door[] same = doors;
                if (repair == 0) {
                    long until = SystemClock.elapsedRealtime() + missingDelay * 1000;
                    missingDelay = Math.min(missingDelay * 2,300);
                    timer = serial.schedule(() -> whenIdle(current,same,until),5000,TimeUnit.MILLISECONDS);
                    return;
                }
                missingDelay = missing ? Math.min(missingDelay * 2,300) : 30;
                timer = serial.schedule(() -> check(current,same),delay,TimeUnit.MILLISECONDS);
            }
            return;
        } catch (Exception ignored) { /* no key material or URI in logs */ }
        synchronized (this) {
            if (current != generation) return;
            // No witness answered, yet a site's bytes kept arriving through doors of this same core while
            // they were asked (a slow link full of a download): those doors work, the round proved nothing
            // against them. They stay; the round is repeated once pages are quiet.
            List<Core.Door> carrying = disagree || alive == null || running == null ? List.of() : gate.heardSince(started);
            if (!carrying.isEmpty() && state.ready()) {
                gate.keepOnly(carrying);
                StringJoiner kinds = new StringJoiner(" + ");
                for (var d : carrying) kinds.add(d.kind());
                show(current,kinds + " · " + state.zone() + " · выход проверен",state.zone(),null,state.region());
                long until = SystemClock.elapsedRealtime() + 60000;
                Core.Door[] same = doors;
                timer = serial.schedule(() -> whenIdle(current,same,until),5000,TimeUnit.MILLISECONDS);
                return;
            }
            running = null;
            gate.admit(List.of());
            recovery.couldNotCheck();
            long now = SystemClock.elapsedRealtime();
            if (previous != null && trialSince >= 0 && now - trialSince >= TRIAL) {
                // The new key did not reach its exit in 40 s: the saved access goes on as it was.
                Profile tried = profile;
                profile = previous;
                previous = null;
                trialSince = -1;
                ui.post(() -> {
                    try { library.reject(server); } catch (RuntimeException unsaved) { /* tried again next start */ }
                    synchronized (this) { if (browser != null) browser.trialFailed(tried); }
                });
                restart();
                return;
            }
            show(current,(previous != null ? "Новый ключ · ожидаем сервер · " : "Ожидаем сервер · ") + step + " · повторить",null,null);
            if (unprovenSince < 0) unprovenSince = now - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            Core.Door[] same = doors;
            boolean fresh = same == null || now - unprovenSince >= unprovenPatience;
            if (fresh && same != null) {
                unprovenSince = now;
                unprovenPatience = Math.min(unprovenPatience * 2,120000);
            }
            long delay = fresh && same != null ? 0 : retryDelay;
            retryDelay = Math.min(retryDelay * 2,15000);
            timer = serial.schedule(() -> check(current,fresh ? null : same),delay,TimeUnit.MILLISECONDS);
        }
    }

    /** «Напрямую»: the core's one door goes the device's own way; there is no exit to prove, the zone is the
     *  device's own. A core that does not start is asked again, as any other. */
    private void direct(long current,IBinder service,Core.Door[] alive) {
        try {
            Core.Door[] doors = alive != null ? alive : Engine.run(service,profile,"");
            synchronized (this) {
                if (current != generation || !service.isBinderAlive()) return;
                gate.admit(List.of(doors),Map.of(),System.nanoTime());
                running = doors;
                proven = doors[0];
                retryDelay = 1000;
                show(current,"Напрямую · сайты видят ваш адрес",ownZone,null,null);
            }
        } catch (Exception failed) {
            android.util.Log.w("IPSurf", "direct: " + failed);
            synchronized (this) {
                if (current != generation) return;
                running = null;
                gate.admit(List.of());
                show(current,"Напрямую · ядро не запустилось · повторить",null,null);
                long delay = retryDelay;
                retryDelay = Math.min(retryDelay * 2,15000);
                timer = serial.schedule(() -> check(current,null),delay,TimeUnit.MILLISECONDS);
            }
        }
    }

    /** The door a subscription is fetched through: the profile's proven exit, or on «Напрямую» the device's way. */
    Core.Door door() { return state.ready() ? proven : null; }
    boolean direct() { return profile.direct(); }

    /** A rebuild came due while pages exchange bytes: it starts once they are quiet for 5 s, and the
     *  regular look still comes after the usual pause. */
    private void whenIdle(long current,Core.Door[] same,long until) {
        synchronized (this) {
            if (current != generation) return;
            if (!foreground) { due = () -> whenIdle(current,same,until); return; }
            if (gate.busy() && SystemClock.elapsedRealtime() < until) {
                timer = serial.schedule(() -> whenIdle(current,same,until),5000,TimeUnit.MILLISECONDS);
                return;
            }
        }
        check(current,same);
    }

    /** A page's connection failed through a door, or a committed one stalls: one proof round,
     *  at most every 15 s, without dropping what works. */
    synchronized void recheckSoon() {
        if (closed || running == null || !state.ready()) return;
        long now = SystemClock.elapsedRealtime();
        long delay = Math.max(0,troubleAt + 15000 - now);
        if (timer != null && !timer.isDone() && timer.getDelay(TimeUnit.MILLISECONDS) <= delay) return;
        if (timer != null) timer.cancel(false);
        troubleAt = now + delay;
        long current = generation;
        var doors = running;
        timer = serial.schedule(() -> check(current,doors),delay,TimeUnit.MILLISECONDS);
    }

    /** The app left the screen (no checks, no rebuilds) or came back: after a long absence a fresh
     *  core once Android has thawed :core (as on iPhone, after the path settles), else the check that
     *  came due. A call into a still frozen :core gets it killed. */
    synchronized void foreground(boolean on,boolean longAway) {
        foreground = on;
        if (!on) { recovery.interrupt(); return; }
        if (closed) return;
        if (longAway) {
            // Pages wait from this moment (as on iPhone): nothing new goes through the core that slept,
            // and what the person sees says the exit is being checked, not that it was.
            settle();
            return;
        }
        if (due == null) return;
        Runnable task = due;
        due = null;
        if (timer != null) timer.cancel(false);
        timer = serial.schedule(task,1500,TimeUnit.MILLISECONDS);
    }

    /** Rebuild a known transport once per outage while another one still works (TransportRecovery
     *  of IPSurf for iPhone): a kind proven before on this network and missing for 20 s gets one
     *  fresh core; a kind never proven on this network (XHTTP behind a filter) never causes one. */
    static final class Recovery {
        private final Set<String> known = new HashSet<>(), attempted = new HashSet<>(), repairing = new HashSet<>();
        private final Map<String,Long> missingSince = new HashMap<>();

        private final Set<String> due = new HashSet<>();

        void interrupt() { missingSince.clear(); }
        /** No proof this round: a rebuild in flight is not counted as tried (repairCouldNotBeChecked). */
        void couldNotCheck() { interrupt(); repairing.clear(); }
        /** The fresh core for the kinds observe found due starts now. */
        void repair() { repairing.addAll(due); due.clear(); interrupt(); }

        /** -1: regular; 0: a fresh core is due (repair() when it starts); above 0: look again after that many ms. */
        long observe(Set<String> proven, long now) {
            known.addAll(proven);
            attempted.addAll(repairing);
            attempted.removeAll(proven);
            repairing.clear();
            Set<String> missing = new HashSet<>(known);
            missing.removeAll(proven);
            missing.removeAll(attempted);
            missingSince.keySet().retainAll(missing);
            for (String kind : missing) missingSince.putIfAbsent(kind,now);
            due.clear();
            if (missingSince.isEmpty()) return -1;
            long remaining = 20000 - (now - Collections.min(missingSince.values()));
            if (remaining > 0) return remaining;
            due.addAll(missing);
            return 0;
        }
    }
}

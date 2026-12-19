package app.ipsurf.android;

import org.json.JSONObject;
import javax.net.ssl.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.TimeUnit;

final class Probes {
    private static final String[] WITNESSES = {"checkip.amazonaws.com","api.ipify.org","ipv4.icanhazip.com"};
    private record Reply(Core.Door door, String ip, long millis) {}

    static List<Core.Door> verdict(String expected, Map<Core.Door,List<String>> observations) {
        List<Core.Door> verified = new ArrayList<>();
        for (var entry : observations.entrySet()) {
            for (String actual : entry.getValue()) {
                if (!expected.equals(actual)) return Collections.emptyList(); // Includes partial, conflicting doors.
            }
            if (entry.getValue().size() >= 2) verified.add(entry.getKey());
        }
        return verified;
    }

    /** The exit all doors agree on, the doors that proved it (fastest first) and the time the
     *  quickest witness request took through each (ms). */
    record Decision(String ip, List<Core.Door> doors, boolean conflict, Map<Core.Door,Long> millis) {}
    static Decision decide(Map<Core.Door,List<String>> seen) { return decide(seen, Map.of()); }
    static Decision decide(Map<Core.Door,List<String>> seen, Map<Core.Door,Long> millis) {
        Set<String> all = new HashSet<>();
        for (var replies : seen.values()) all.addAll(replies);
        if (all.size() != 1) return new Decision("",List.of(),all.size() > 1,Map.of());
        String ip = all.iterator().next();
        var confirmed = new ArrayList<>(verdict(ip,seen));
        // Too few answers is not a disagreement: the person sees «нет согласия» only for different addresses.
        if (!Profile.publicIp(ip)) return new Decision("", List.of(),true,Map.of());
        if (confirmed.isEmpty()) return new Decision("", List.of(),false,Map.of());
        confirmed.sort(Comparator.comparingLong(d -> millis.getOrDefault(d, Long.MAX_VALUE)));
        return new Decision(ip,confirmed,false,millis);
    }

    static Decision verify(Core.Door[] doors) throws InterruptedException {
        int count = doors.length * WITNESSES.length;
        ExecutorService worker = Executors.newFixedThreadPool(count);
        CompletionService<Reply> results = new ExecutorCompletionService<>(worker);
        Map<Core.Door,List<String>> observed = new LinkedHashMap<>();
        Map<Core.Door,Long> millis = new HashMap<>();
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
            for (Core.Door door : doors) for (String host : WITNESSES) {
                results.submit(() -> {
                    long start = System.nanoTime();
                    String ip = get(door, host, "/").trim();
                    return new Reply(door, ip, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
                });
            }
            while (count-- > 0) {
                Future<Reply> next = results.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
                if (next == null) break;
                try {
                    Reply reply = next.get();
                    if (Profile.ipv4(reply.ip()) != -1) {
                        observed.computeIfAbsent(reply.door(), k -> new ArrayList<>()).add(reply.ip());
                        millis.merge(reply.door(), reply.millis(), Math::min);
                    }
                } catch (ExecutionException unavailable) { /* one witness may be silent */ }
            }
            return decide(observed, millis);
        } finally { worker.shutdownNow(); }
    }

    /** What sites take the exit for: the country most of seven independent location services give (the ones big
     *  sites use: ipinfo, ipwho.is, MaxMind by api.ip.sb, IP2Location, Cloudflare, Apple, Google), the time zone the
     *  services agreeing on it give most often, and Google's own country when it differs (Google decides alone what
     *  language and region its services show). Measured 18.12.2026 for a Helsinki VPS: FI 5, US 1, GB 1 (Google). */
    record Region(String country, String zone, int votes, int total, String google) {
        String json() {
            try { return Core.object("country",country,"zone",zone,"votes",votes,"total",total,"google",google,
                    "at",System.currentTimeMillis()).toString(); }
            catch (Exception impossible) { throw new AssertionError(impossible); }
        }
        static Region read(String json) {
            try {
                var o = new JSONObject(json);
                if (System.currentTimeMillis() - o.getLong("at") > TimeUnit.DAYS.toMillis(7)) return null;
                return new Region(o.getString("country"), o.getString("zone"), o.getInt("votes"), o.getInt("total"),
                        o.optString("google", ""));
            } catch (Exception old) { return null; }
        }
    }
    record Answer(String source, String country, String zone) {}
    private static final String[][] LOCATORS = {
        {"ipinfo", "ipinfo.io", "/json"},
        {"ipwho.is", "ipwho.is", "/?fields=country_code,timezone"},
        {"MaxMind", "api.ip.sb", "/geoip"},
        {"IP2Location", "api.ip2location.io", "/"},
        {"Cloudflare", "www.cloudflare.com", "/cdn-cgi/trace"},
        {"Apple", "gspe1-ssl.ls.apple.com", "/pep/gcc"},
        {"Google", "www.youtube.com", "/sw.js_data"},
    };

    static Region region(Core.Door door) throws IOException, InterruptedException {
        ExecutorService worker = Executors.newFixedThreadPool(LOCATORS.length);
        CompletionService<Answer> results = new ExecutorCompletionService<>(worker);
        List<Answer> answers = new ArrayList<>();
        try {
            for (String[] l : LOCATORS) results.submit(() -> answer(l[0], get(door, l[1], l[2])));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7);
            for (int left = LOCATORS.length; left > 0; left--) {
                Future<Answer> next = results.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
                if (next == null) break;
                try { Answer a = next.get(); if (a != null) answers.add(a); }
                catch (ExecutionException silent) { /* one service may be silent or refuse */ }
            }
        } finally { worker.shutdownNow(); }
        return decideRegion(answers);
    }

    /** The country most of the services give — a real majority: at least two of them and more than any other
     *  country (regression test: one vote of three is a guess). Without it, no country and no zone:
     *  pages wait rather than show a clock that is not the server's (the owner, 18.12: «если так нельзя сделать,
     *  то он должен блокировать выход»). The zone: the one the agreeing services give most (ties: the service
     *  asked first), else the country's own when it has one. */
    static Region decideRegion(List<Answer> answers) throws IOException {
        if (answers.size() < 3) throw new IOException("ответили " + answers.size() + " служб из " + LOCATORS.length);
        Map<String,Integer> votes = new java.util.LinkedHashMap<>();
        for (Answer a : answers) votes.merge(a.country(), 1, Integer::sum);
        var tally = new ArrayList<>(votes.entrySet());
        tally.sort((x, y) -> y.getValue() - x.getValue());
        int best = tally.get(0).getValue();
        if (best < 2 || (tally.size() > 1 && tally.get(1).getValue() == best)) {
            var said = new java.util.StringJoiner(" · ");
            for (var e : tally) said.add(e.getKey() + " " + e.getValue());
            throw new IOException("службы не согласны о стране: " + said);
        }
        String country = tally.get(0).getKey();
        String google = "";
        for (Answer a : answers) if (a.source().equals("Google")) google = a.country();
        Map<String,Integer> zones = new HashMap<>();
        String zone = null;
        for (String[] l : LOCATORS) for (Answer a : answers)
            if (a.source().equals(l[0]) && a.country().equals(country) && a.zone() != null) {
                int n = zones.merge(a.zone(), 1, Integer::sum);
                if (zone == null || n > zones.get(zone)) zone = a.zone();
            }
        if (zone == null) zone = defaultZone(country);
        if (zone == null) throw new IOException("службы не назвали часовой пояс страны " + country);
        return new Region(country, zone, best, answers.size(), google.equals(country) ? "" : google);
    }
    static Answer answer(String source, String country, String zone) { return new Answer(source, country, zone); }

    /** The zone most people of a country live in (as on iPhone and Mac); else its only zone. A country of several
     *  zones none of the services named stays without one. */
    static String defaultZone(String country) {
        String known = switch (country) {
            case "FI" -> "Europe/Helsinki"; case "SE" -> "Europe/Stockholm"; case "DE" -> "Europe/Berlin";
            case "NL" -> "Europe/Amsterdam"; case "LV" -> "Europe/Riga"; case "LT" -> "Europe/Vilnius";
            case "EE" -> "Europe/Tallinn"; case "PL" -> "Europe/Warsaw"; case "GB" -> "Europe/London";
            case "FR" -> "Europe/Paris"; case "UZ" -> "Asia/Tashkent"; case "KZ" -> "Asia/Almaty";
            case "TR" -> "Europe/Istanbul"; case "AE" -> "Asia/Dubai"; case "RU" -> "Europe/Moscow";
            case "US" -> "America/New_York"; case "JP" -> "Asia/Tokyo"; case "SG" -> "Asia/Singapore";
            case "AM" -> "Asia/Yerevan"; case "GE" -> "Asia/Tbilisi";
            default -> null;
        };
        if (known != null) return known;
        try {
            var ids = android.icu.util.TimeZone.getAvailableIDs(
                    android.icu.util.TimeZone.SystemTimeZoneType.CANONICAL_LOCATION, country, null);
            return ids.size() == 1 ? ids.iterator().next() : null;
        } catch (Throwable unavailable) { return null; }
    }

    /** One service's country (ISO 3166 alpha-2) and IANA time zone, read from its own format. */
    static Answer answer(String source, String body) {
        try {
            String country = null, zone = null;
            switch (source) {
                case "ipinfo" -> { var o = new JSONObject(body); country = o.optString("country"); zone = o.optString("timezone"); }
                case "ipwho.is" -> {
                    var o = new JSONObject(body);
                    country = o.optString("country_code");
                    var tz = o.opt("timezone");
                    zone = tz instanceof JSONObject t ? t.optString("id") : String.valueOf(tz);
                }
                case "MaxMind" -> { var o = new JSONObject(body); country = o.optString("country_code"); zone = o.optString("timezone"); }
                case "IP2Location" -> country = new JSONObject(body).optString("country_code");
                case "Cloudflare" -> {
                    for (String line : body.split("\n")) if (line.startsWith("loc=")) country = line.substring(4).trim();
                }
                case "Apple" -> country = body.trim();
                case "Google" -> {
                    // )]}' then [["en-GB","GB",null,"<address>",...: the second string is the country Google chose.
                    var m = java.util.regex.Pattern.compile("\\[\\[\"[A-Za-z-]+\",\"([A-Z]{2})\"").matcher(body);
                    if (m.find()) country = m.group(1);
                }
            }
            if (country == null || !country.matches("[A-Z]{2}") || country.equals("XX") || country.equals("T1")) return null;
            if (zone != null && !(zone.contains("/") && ZoneId.getAvailableZoneIds().contains(zone))) zone = null;
            return new Answer(source, country, zone);
        } catch (Exception unreadable) { return null; }
    }

    /** Which of these doors carry a request within `millis`: a HEAD to each witness through each door at once,
     *  any HTTP answer counts (RouteProbes.checkStall on iPhone). Done when the first door (the stalled one)
     *  answers, when every try ended, or at the time limit. */
    static Set<Core.Door> responding(List<Core.Door> doors, long millis) throws InterruptedException {
        if (doors.isEmpty()) return Set.of();
        Core.Door first = doors.get(0);
        int count = doors.size() * WITNESSES.length;
        ExecutorService worker = Executors.newFixedThreadPool(count);
        CompletionService<Core.Door> results = new ExecutorCompletionService<>(worker);
        Set<Core.Door> answered = new HashSet<>();
        try {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
            for (Core.Door door : doors) for (String host : WITNESSES)
                results.submit(() -> { head(door, host, (int) millis); return door; });
            while (count-- > 0) {
                Future<Core.Door> next = results.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
                if (next == null) break;
                try { answered.add(next.get()); } catch (ExecutionException silent) { continue; }
                if (answered.contains(first)) break;
            }
        } finally {
            worker.shutdownNow();
        }
        return answered;
    }

    private static void head(Core.Door door, String host, int millis) throws IOException {
        SSLSocketFactory factory = (SSLSocketFactory)SSLSocketFactory.getDefault();
        try (var tunnel = LocalGate.connect(door, host + ":443");
             SSLSocket tls = (SSLSocket)factory.createSocket(tunnel, host, 443, true)) {
            tunnel.setSoTimeout(millis);
            tls.setSoTimeout(millis);
            SSLParameters params = tls.getSSLParameters();
            params.setEndpointIdentificationAlgorithm("HTTPS");
            tls.setSSLParameters(params);
            tls.startHandshake();
            LocalGate.send(tls, "HEAD / HTTP/1.1\r\nHost: " + host + "\r\nConnection: close\r\n\r\n");
            if (!LocalGate.line(new BufferedInputStream(tls.getInputStream())).matches("HTTP/1\\.[01] [1-5][0-9][0-9]( .*)?"))
                throw new IOException();
        }
    }

    // The only TCP connect is to a literal loopback address. Layer TLS *after* the proxy
    // accepts the hostname. No platform URL handler, system proxy, redirects or DNS.
    private static String get(Core.Door door, String host, String path) throws IOException {
        SSLSocketFactory factory = (SSLSocketFactory)SSLSocketFactory.getDefault();
        try (var tunnel = LocalGate.connect(door, host + ":443");
             SSLSocket tls = (SSLSocket)factory.createSocket(tunnel, host, 443, true)) {
            tls.setSoTimeout(6500);
            SSLParameters params = tls.getSSLParameters();
            params.setEndpointIdentificationAlgorithm("HTTPS");
            tls.setSSLParameters(params);
            tls.startHandshake();
            LocalGate.send(tls, "GET " + path + " HTTP/1.1\r\nHost: " + host
                    + "\r\nAccept-Encoding: identity\r\nConnection: close\r\n\r\n");
            InputStream in = new BufferedInputStream(tls.getInputStream());
            if (!LocalGate.line(in).matches("HTTP/1\\.[01] 200( .*)?")) throw new IOException();
            Map<String,String> headers = LocalGate.headers(in);
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            if ("chunked".equalsIgnoreCase(headers.get("transfer-encoding"))) {
                while (true) {
                    int length = Integer.parseInt(LocalGate.line(in).split(";")[0].trim(), 16);
                    if (length == 0) break;
                    read(in, body, length);
                    if (!LocalGate.line(in).isEmpty()) throw new IOException();
                }
            } else if (headers.containsKey("content-length")) {
                read(in, body, Integer.parseInt(headers.get("content-length")));
            } else {
                for (int b; (b = in.read()) != -1;) {
                    if (body.size() >= 16384) throw new IOException();
                    body.write(b);
                }
            }
            return body.toString(StandardCharsets.UTF_8.name());
        }
    }

    private static void read(InputStream in, ByteArrayOutputStream body, int length) throws IOException {
        if (length < 0 || length > 16384 - body.size()) throw new IOException();
        byte[] chunk = new byte[length];
        new DataInputStream(in).readFully(chunk);
        body.write(chunk);
    }
}

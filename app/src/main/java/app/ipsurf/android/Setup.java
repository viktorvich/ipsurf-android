package app.ipsurf.android;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.qrcode.QRCodeWriter;
import org.json.*;
import java.util.*;
import android.graphics.Typeface;
import java.util.concurrent.*;
import java.nio.charset.StandardCharsets;

final class Setup {
    static final int SCAN=71, SSH=72, IMPORT=73;
    private final Browser b;
    private final Library lib;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private Panel.Sheet form;
    private EditText formHost,formPort,formUser,formName;
    private TextView keyButton;
    private byte[] privateKey;
    /** The install form's login: the password, a key the person gave (privateKey) or this phone's own key. */
    private boolean phoneKey;
    private boolean busy;
    /** Subscriptions are refreshed once per proven door of this process. */
    private Core.Door refreshedThrough;
    Setup(Browser b,Library lib) { this.b=b; this.lib=lib; }
    void close() { wipe(); io.shutdown(); }
    private void wipe() {
        if (privateKey != null) Arrays.fill(privateKey,(byte)0);
        privateKey=null;
    }

    // ---- Profiles: each one a browser of its own, going out through the server it chose ----

    private String serverLine(String sid) {
        if (Library.DIRECT.equals(sid)) return "Напрямую · сайты видят ваш адрес";
        var s=lib.servers().optJSONObject(sid);
        if (s == null) return "Сервер удалён";
        var p=Library.access(s);
        String flag=Browser.flagOf(s.optString("country"));
        return (flag.isEmpty() ? "" : flag+" ")+s.optString("name")+" · "+(p.exit().isEmpty() ? "выход ещё не проверен" : "сайты видят "+p.exit())
                +(s.optBoolean("gone") ? " · нет в подписке" : "");
    }

    void profiles() {
        if (busy) { b.note("Дождитесь ответа сервера"); return; }
        var sheet=b.new Sheet("Профили");
        String direct=lib.directId();
        lib.all().keys().forEachRemaining(id -> { if (!id.equals(direct)) row(sheet,id); });
        if (direct != null) row(sheet,direct);
        sheet.end();
        sheet.item(R.drawable.ic_plus,"Новый профиль",()->chooseServer(null));
        sheet.item(R.drawable.ic_server,"Серверы и подписки",this::catalog);
        sheet.line("У каждого профиля свои вкладки, входы, избранное, история и часы. Сервер профиля можно сменить: "+
                "его данные останутся.");
        sheet.show();
    }
    private void row(Panel.Sheet sheet,String id) {
        var p=lib.all().optJSONObject(id);
        boolean current=id.equals(lib.id());
        sheet.choice(p.optString("name"),serverLine(p.optString("server"))+(current ? " · нажмите для настроек" : ""),current,()->{
            if (current) details();
            else { lib.select(id); b.switched(); }
        });
    }

    /** The active profile: its server (to change), what sites see, and what can be done with it. */
    void details() {
        if (lib.current() == null) { profiles(); return; }
        var sheet=b.new Sheet(lib.title());
        String pid=lib.id();
        if (lib.direct(pid)) {
            sheet.value(R.drawable.ic_shield_line,"Сайты видят","адрес этого подключения",null);
            sheet.line("«Напрямую» — профиль без сервера: свои вкладки и входы, сайты открываются обычным путём телефона "+
                    "(его сетью и VPN, если он включён) и видят ваш адрес, страну и часовой пояс. Защиты движка — WebRTC, "+
                    "DNS, QUIC, адреса локальной сети — те же, что в других профилях.");
        } else {
            var profile=lib.profile();
            String sid=lib.serverId();
            sheet.value(R.drawable.ic_server,"Сервер",lib.serverName(),()->chooseServer(pid));
            sheet.value(R.drawable.ic_shield_line,"Сайты видят",profile.exit().isEmpty() ? "ещё не проверен" : profile.exit(),null);
            sheet.value(R.drawable.ic_globe,"Подключения",doors(profile),()->serverDetails(sid));
            sheet.end();
            sheet.item(R.drawable.ic_pencil,"Переименовать профиль",()->b.edit("Название",lib.title(),s->{lib.update("name",s);b.refresh();}));
        }
        sheet.end();
        sheet.danger("Очистить данные сайтов",()->b.ask("Очистить данные сайтов?",
                "Вы выйдете из аккаунтов этого профиля.","Очистить",()->{lib.clearWeb();b.switched();}));
        if (!lib.direct(pid)) {
            var s=lib.server();
            boolean alone=s != null && !s.has("source") && lib.users(lib.serverId()).size() == 1;
            var admin=alone ? s.optJSONObject("admin") : null;
            sheet.danger("Удалить профиль",()->b.ask("Удалить профиль «"+lib.title()+"»?",
                    "Вкладки, входы и данные этого профиля будут удалены с телефона."+(alone ? " Сервер «"+s.optString("name")+
                            "» уйдёт из списка, доступ на нём останется." : "")+(admin == null ? "" : " Ключ управления будет потерян."),
                    "Удалить",this::removeProfile));
        }
        sheet.show();
    }
    private void removeProfile() {
        var admin=lib.remove();
        if (admin != null) try { DeviceIdentity.delete(admin.optString("device")); }
        catch (Exception failed) { b.note("Не удалось удалить ключ Android Keystore"); }
        b.switched();
    }

    static String doors(Profile p) {
        if (p.direct()) return "без сервера";
        boolean tcp=false,udp=false;
        for (String link : p.links()) if (Profile.isTcp(link)) tcp=true; else udp=true;
        return tcp && udp ? "UDP и TCP" : udp ? "только UDP (HOP)" : "только TCP";
    }

    /** Every server the person has: their own and those of each subscription. {@code profile}: the profile that
     *  changes its server (after a warning: the address and country sites see change), or null for a new profile. */
    void chooseServer(String profile) {
        var sheet=b.new Sheet(profile == null ? "Сервер нового профиля" : "Сервер профиля «"+lib.all().optJSONObject(profile).optString("name")+"»");
        String chosen=profile == null ? null : lib.all().optJSONObject(profile).optString("server");
        var own=lib.ownServers();
        if (!own.isEmpty()) {
            sheet.header("Мои серверы");
            for (String sid : own) offerServer(sheet,sid,sid.equals(chosen),profile);
        }
        for (var it=lib.sources().keys(); it.hasNext();) {
            String src=it.next();
            var list=lib.sourceServers(src);
            if (list.isEmpty()) continue;
            sheet.header(lib.sources().optJSONObject(src).optString("name"));
            for (String sid : list) offerServer(sheet,sid,sid.equals(chosen),profile);
        }
        sheet.end();
        sheet.item(R.drawable.ic_qr,"Добавить ключ или подписку",this::importKey);
        sheet.item(R.drawable.ic_server,"Установить на свой сервер",this::install);
        if (profile != null) sheet.line("Смена сервера меняет IP-адрес и страну, которые видят сайты. Вкладки, входы и закладки "+
                "профиля остаются.");
        sheet.show();
    }
    private void offerServer(Panel.Sheet sheet,String sid,boolean chosen,String profile) {
        var s=lib.servers().optJSONObject(sid);
        var p=Library.access(s);
        String flag=Browser.flagOf(s.optString("country"));
        String detail=String.join(" + ",doorNames(p))+(p.exit().isEmpty() ? "" : " · "+p.exit())+(s.optBoolean("gone") ? " · нет в подписке" : "");
        sheet.choice((flag.isEmpty() ? "" : flag+"  ")+s.optString("name"),detail,chosen,()->{
            if (chosen) return;
            if (profile == null) {
                b.edit("Название профиля",s.optString("name"),name->{
                    try { lib.newProfile(name,sid); b.switched(); } catch (Exception failed) { b.note("Не удалось создать профиль"); }
                });
                return;
            }
            String name=lib.all().optJSONObject(profile).optString("name");
            b.ask("Сменить сервер на «"+s.optString("name")+"»?",
                    "Сменятся IP-адрес и страна, которые видят сайты: для них вы зайдёте из другого места. "+
                    "Вкладки, входы и закладки профиля «"+name+"» останутся. Страницы откроются, как только выход нового "+
                    "сервера будет проверен.","Сменить",()->{
                try { lib.assign(profile,sid); b.switched(); } catch (Exception failed) { b.note("Не удалось сменить сервер"); }
            });
        });
    }
    /** HOP, XHTTP, REALITY…: what each link of the server is, read from the link itself (no core needed). */
    static List<String> doorNames(Profile p) {
        var names=new ArrayList<String>();
        for (String link : p.links()) {
            String l=link.toLowerCase(Locale.ROOT);
            names.add(!Profile.isTcp(link) ? "HOP" : l.startsWith("ss://") ? "SS" : l.contains("type=xhttp") ? "XHTTP"
                    : l.contains("type=grpc") ? "gRPC" : l.contains("type=ws") ? "WS" : l.contains("security=reality") ? "REALITY" : "TLS");
        }
        return names;
    }

    // ---- Servers and subscriptions ----

    void catalog() {
        var sheet=b.new Sheet("Серверы и подписки");
        var own=lib.ownServers();
        if (!own.isEmpty()) {
            sheet.header("Мои серверы");
            for (String sid : own) {
                var s=lib.servers().optJSONObject(sid);
                var p=Library.access(s);
                sheet.choice(s.optString("name"),p.host()+" · "+String.join(" + ",doorNames(p)),false,()->serverDetails(sid));
            }
        }
        if (lib.sources().length() > 0) {
            sheet.header("Подписки");
            for (var it=lib.sources().keys(); it.hasNext();) {
                String src=it.next();
                var o=lib.sources().optJSONObject(src);
                String state=o.has("error") ? "не обновилась: "+o.optString("error") : "обновлена "+ago(o.optLong("updated"));
                sheet.choice(o.optString("name"),lib.sourceServers(src).size()+" серв. · "+state,false,()->sourceDetails(src));
            }
        }
        sheet.end();
        sheet.item(R.drawable.ic_qr,"Добавить ключ или подписку",this::importKey);
        sheet.item(R.drawable.ic_server,"Установить на свой сервер",this::install);
        if (lib.sources().length() > 0) sheet.item(R.drawable.ic_reload,"Обновить подписки",()->refreshAll(true));
        sheet.line("Подписка — ссылка https://… на список серверов, который ведёт её владелец (как в Stash, Clash или v2rayNG). "+
                "IPSurf загружает её через сервер профиля, поэтому владелец подписки видит адрес сервера, а не телефона; "+
                "своим путём телефона — только после вашего «Загрузить».");
        sheet.show();
    }

    static String ago(long at) {
        long m=Math.max(0,(System.currentTimeMillis()-at)/60000);
        return m < 1 ? "только что" : m < 60 ? m+" мин назад" : m < 48*60 ? (m/60)+" ч назад" : (m/1440)+" дн назад";
    }

    private void serverDetails(String sid) {
        var s=lib.servers().optJSONObject(sid);
        if (s == null) return;
        var p=Library.access(s);
        var sheet=b.new Sheet(s.optString("name"));
        sheet.value(R.drawable.ic_server,"Адрес",p.host(),null);
        sheet.value(R.drawable.ic_shield_line,"Сайты видят",p.exit().isEmpty() ? "ещё не проверен" : p.exit(),null);
        String flag=Browser.flagOf(s.optString("country"));
        if (!flag.isEmpty()) sheet.value(R.drawable.ic_globe,"Страна",flag+"  "+Browser.countryName(s.optString("country")),null);
        sheet.value(R.drawable.ic_globe,"Подключения",String.join(" + ",doorNames(p)),null);
        if (doors(p).equals("только UDP (HOP)")) sheet.line("Запасного TCP-входа нет: в сети без UDP сайты через этот сервер не откроются.");
        var users=lib.users(sid);
        if (!users.isEmpty()) {
            var names=new ArrayList<String>();
            for (String u : users) names.add("«"+lib.all().optJSONObject(u).optString("name")+"»");
            sheet.line("Выбран в профилях: "+String.join(", ",names)+".");
        }
        sheet.end();
        if (!s.has("source")) sheet.item(R.drawable.ic_pencil,"Переименовать",()->b.edit("Название",s.optString("name"),n->lib.renameServer(sid,n)));
        var admin=s.optJSONObject("admin");
        if (admin != null) {
            sheet.item(R.drawable.ic_share,"Поделиться доступом",()->b.edit("Имя нового устройства", Server.device(),
                    name->manage(sid,admin,"add-device",name)));
            sheet.item(R.drawable.ic_devices,"Устройства",()->manage(sid,admin,"list-devices",null));
        } else if (!s.has("source")) sheet.line("Этот сервер добавлен ключом. Управляйте им там, где его установили.");
        if (!s.has("source") && users.isEmpty()) {
            sheet.end();
            sheet.danger("Удалить сервер",()->b.ask("Удалить сервер «"+s.optString("name")+"»?",
                    "Он уйдёт из списка на этом телефоне. Доступ на самом сервере останется."+(admin == null ? "" : " Ключ управления будет потерян."),
                    "Удалить",()->{
                        var gone=lib.removeServer(sid);
                        if (gone != null) try { DeviceIdentity.delete(gone.optString("device")); } catch (Exception ignored) {}
                        b.note("Сервер удалён");
                    }));
        }
        sheet.show();
    }

    private void sourceDetails(String src) {
        var o=lib.sources().optJSONObject(src);
        if (o == null) return;
        var sheet=b.new Sheet(o.optString("name"));
        String url=o.optString("url");
        sheet.value(R.drawable.ic_globe,"Адрес",url.isEmpty() ? "вставлена текстом" : java.net.URI.create(url).getHost(),null);
        sheet.value(R.drawable.ic_clock,"Обновлена",ago(o.optLong("updated")),null);
        sheet.value(R.drawable.ic_server,"Серверов",String.valueOf(lib.sourceServers(src).size()),null);
        if (o.has("error")) sheet.line("Последняя попытка: "+o.optString("error")+".");
        sheet.end();
        if (!url.isEmpty()) sheet.item(R.drawable.ic_reload,"Обновить",()->addSubscription(url,src));
        sheet.item(R.drawable.ic_pencil,"Переименовать",()->b.edit("Название",o.optString("name"),n->{Library.put(o,"name",n);lib.save();}));
        sheet.end();
        sheet.danger("Удалить подписку",()->b.ask("Удалить подписку «"+o.optString("name")+"»?",
                "Её серверы уйдут из списка. Профили, которые выбрали её сервер, продолжат работать через него, пока вы не "+
                        "смените сервер.","Удалить",()->lib.removeSource(src)));
        sheet.show();
    }

    // ---- Adding: a key, links, a subscription link or its text ----

    void importKey() {
        var sheet=b.new Sheet("Ключ или подписка");
        var key=sheet.field("ipbrowser://, hy2://, vless://, ссылка подписки https://… или её текст",true);
        key.setSingleLine(false);
        key.setMaxLines(4);
        sheet.confirm("Добавить",()->{
            String value=key.getText().toString();
            if (value.isBlank()) return;
            sheet.dialog.dismiss();
            offer(value);
        });
        sheet.line("Ключ даёт владелец сервера. Подписка — ссылка на список серверов (Stash, Clash, v2rayNG и другие): "+
                "её серверы можно выбрать в любом профиле.");
        sheet.item(R.drawable.ic_qr,"Сканировать QR-код",()->b.startActivityForResult(new Intent(b,Scan.class),SCAN));
        sheet.item(R.drawable.ic_file,"Открыть файл",()->pick(IMPORT));
        sheet.show();
        sheet.dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
    }

    void offer(String input) {
        if (busy || input == null) return;
        String text=input.trim();
        if (Sources.link(text) && !text.contains("\n")) { addSubscription(text,null); return; }
        begin("Ключ доступа");
        progress("Проверяем ключ…");
        io.execute(()->{
            try {
                var found=Kit.servers(b,text);
                b.runOnUiThread(()->{ end(); found(text,found); });
            } catch (Exception unusable) {
                b.runOnUiThread(()->{ end(); b.ask("Это не ключ доступа","В тексте нет сервера, через который IPSurf может "+
                        "открывать сайты безопасно: нужны ключ IPSurf, ссылки hy2:// vless:// trojan:// ss:// с шифрованием до сервера "+
                        "или подписка. Проверьте ссылку целиком.","Повторить",this::importKey); });
            }
        });
    }
    private void found(String text,Kit.Found found) {
        if (found.servers().size() > 1) {
            try {
                String src=lib.source(null,"Список серверов","",Sources.DEFAULT_HOURS,found.servers());
                added(src,found);
            } catch (Exception failed) { b.note("Не удалось сохранить серверы"); }
            return;
        }
        // One server: a key keeps the exit its server proved («ip=»); raw links get theirs at the first connection.
        var choice=found.servers().get(0);
        Profile profile;
        try {
            var key=text.startsWith("ipbrowser://") ? Profile.parse(text) : null;
            profile=key != null && Arrays.equals(key.links(),choice.links()) ? key : Profile.checked("",choice.links());
        } catch (Exception invalid) { profile=Profile.checked("",choice.links()); }
        String name=text.startsWith("ipbrowser://") ? Profile.name(text) : choice.name().isEmpty() ? "Мой сервер" : choice.name();
        single(profile,name);
    }
    private void single(Profile profile,String name) {
        String existing=lib.find(profile.host());
        if (existing != null) {
            var entry=lib.servers().optJSONObject(existing);
            if (Library.access(entry).same(profile)) { b.note("Сервер уже добавлен"); return; }
            // A new key to a server this phone has (its VPS was reinstalled, its owner sent a new one): the same
            // server in every profile that uses it, tried first; it replaces the saved access only once it reached
            // the exit. Cancel leaves it as it was.
            b.ask("Обновить доступ к «"+entry.optString("name")+"»?",
                    "Это новый ключ к серверу "+profile.host()+". Сначала проверим его: если он не подключится, "+
                    "останется прежний доступ. Профили останутся теми же: входы в аккаунты, данные сайтов, "+
                    "вкладки и закладки сохранятся.","Обновить",()->{
                try {
                    lib.propose(existing,profile);
                    var users=lib.users(existing);
                    if (!users.isEmpty() && !users.contains(lib.id())) lib.select(users.get(0));
                    b.switched();
                } catch (Exception failure) { b.note("Не удалось сохранить сервер"); }
            });
            return;
        }
        String pid=lib.id();
        boolean canSwitch=lib.current() != null && !lib.direct(pid);
        var d=new AlertDialog.Builder(b).setTitle("Добавить сервер?")
                .setMessage(name+"\nВход "+profile.host()+"\nВыход "+(profile.exit().isEmpty() ? "проверим перед подключением" : profile.exit()))
                .setPositiveButton("Новый профиль",(x,w)->{
                    try { lib.add(profile,name,null); b.switched(); } catch (Exception failure) { b.note("Не удалось сохранить сервер"); }
                })
                .setNegativeButton("Отмена",null);
        if (canSwitch) d.setNeutralButton("В «"+lib.title()+"»",(x,w)->{
            try { String sid=lib.addServer(profile,name,null); lib.assign(pid,sid); b.switched(); }
            catch (Exception failure) { b.note("Не удалось сохранить сервер"); }
        });
        d.show();
    }

    /** A subscription link: fetched through the profile's proven door; without one, the device's own way after the
     *  person agreed (its owner then sees this connection's address). {@code src}: the subscription to refresh. */
    private void addSubscription(String url,String src) {
        Core.Door door=b.serverDoor();
        if (door != null) { fetchSource(door,url,src,true); return; }
        b.ask("Загрузить подписку напрямую?",DIRECT_WHY,"Загрузить",()->fetchSource(null,url,src,true));
    }
    /** Why a subscription asks before it goes the phone's own way (no server proven, or «Напрямую» open). */
    private static final String DIRECT_WHY="Сейчас нет проверенного выхода через сервер (или открыт профиль «Напрямую»), поэтому "+
            "список загрузится обычным путём телефона: владелец подписки увидит адрес этого подключения. Сайты так не "+
            "открываются — только список серверов. Сами по себе подписки обновляются только через сервер.";
    private void fetchSource(Core.Door door,String url,String src,boolean shown) {
        if (shown) { begin("Подписка"); progress("Загружаем список серверов…"); }
        io.execute(()->{
            try {
                var fetched=Sources.fetch(door,url);
                var found=Kit.servers(b,fetched.body());
                b.runOnUiThread(()->{
                    if (shown) end();
                    try {
                        var old=src == null ? null : lib.sources().optJSONObject(src);
                        String name=old != null ? old.optString("name") : fetched.title();
                        String id=lib.source(old != null ? src : null,name,url,fetched.hours(),found.servers());
                        if (shown && old == null) added(id,found);
                        else if (shown) b.note("Подписка обновлена: "+lib.sourceServers(id).size()+" серв.");
                        b.refresh();
                    } catch (Exception failed) { if (shown) b.note("Не удалось сохранить подписку"); }
                });
            } catch (Exception failed) {
                String why=failed instanceof IllegalArgumentException ? "в ней нет подходящих серверов"
                        : failed.getMessage() == null ? "сервер подписки не ответил" : failed.getMessage();
                b.runOnUiThread(()->{
                    if (src != null) lib.sourceFailed(src,why);
                    if (shown) { end(); b.ask("Подписка не загрузилась",why.substring(0,1).toUpperCase(Locale.ROOT)+why.substring(1)+
                            ". Проверьте ссылку у владельца подписки.","Повторить",()->addSubscription(url,src)); }
                });
            }
        });
    }
    /** What a new subscription brought, and where its servers go: this profile or a new one. */
    private void added(String src,Kit.Found found) {
        var sheet=b.new Sheet(lib.sources().optJSONObject(src).optString("name"));
        sheet.line(found.servers().size()+" серв."+(found.skipped() > 0 ? " Пропущено "+found.skipped()+
                ": без шифрования до сервера или в формате, которого IPSurf не открывает." : "")+
                " Выберите сервер — для этого профиля или для нового.");
        String pid=lib.id();
        if (lib.current() != null && !lib.direct(pid)) sheet.item(R.drawable.ic_server,"Сервер для «"+lib.title()+"»",()->chooseServer(pid));
        sheet.item(R.drawable.ic_plus,"Новый профиль",()->chooseServer(null));
        sheet.show();
    }
    /** After a door proved its exit: subscriptions older than their interval are fetched through it, quietly. */
    void proven(Core.Door door) {
        // Quietly only through a server: on «Напрямую» the subscription's owner would see this phone's address
        // (regression test).
        if (door == null || b.direct() || door.equals(refreshedThrough)) return;
        refreshedThrough=door;
        refreshAll(false);
    }
    private void refreshAll(boolean shown) {
        Core.Door door=b.serverDoor();
        if (door == null) {
            if (shown) b.ask("Обновить подписки напрямую?",DIRECT_WHY,"Обновить",()->refreshEach(null,true));
            return;
        }
        refreshEach(door,shown);
    }
    private void refreshEach(Core.Door door,boolean shown) {
        long now=System.currentTimeMillis();
        int asked=0;
        for (var it=lib.sources().keys(); it.hasNext();) {
            String src=it.next();
            var o=lib.sources().optJSONObject(src);
            String url=o.optString("url");
            if (url.isEmpty()) continue;
            long due=o.optLong("updated")+o.optLong("interval",Sources.DEFAULT_HOURS)*3600_000L;
            if (!shown && (now < due || now-o.optLong("tried") < 1800_000L)) continue;
            fetchSource(door,url,src,false);
            asked++;
        }
        if (shown) b.note(asked == 0 ? "Нечего обновлять" : "Обновляем подписки…");
    }

    private void pick(int code) {
        b.startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
                .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_LOCAL_ONLY,true),code);
    }
    boolean result(int code,int status,Intent data) {
        if (code != SCAN && code != SSH && code != IMPORT) return false;
        if (status != Activity.RESULT_OK || data == null) return true;
        if (code == SCAN) { offer(data.getStringExtra("value")); return true; }
        Uri uri=data.getData();
        if (uri == null || !"content".equals(uri.getScheme())) return true;
        io.execute(()->{
            try (var in=b.getContentResolver().openInputStream(uri)) {
                byte[] bytes=Server.read(in,code == IMPORT ? Sources.LIMIT : 65536);
                b.runOnUiThread(()->{
                    if (code == IMPORT) offer(new String(bytes,StandardCharsets.UTF_8));
                    else if (form != null && form.dialog.isShowing()) { useKey(bytes,"из файла"); return; }
                    Arrays.fill(bytes,(byte)0);
                });
            } catch (Exception failure) { b.runOnUiThread(()->b.note("Не удалось прочитать файл")); }
        });
        return true;
    }

    // ---- Installing IPSurf on the person's own server ----

    void install() { install(null); }
    private TextView passwordLabel;
    private EditText formPassword;
    /** {@code saved}: the form as it was when Android stopped the app behind the file picker
     *  (address, port, user, name; never the password or the key). */
    private void install(Bundle saved) {
        if (busy) return;
        wipe();
        phoneKey=false;
        var sheet=form=b.new Sheet("Свой сервер");
        sheet.header("Ваш сервер");
        var host=formHost=sheet.field("Адрес сервера","203.0.113.10",false);
        host.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_URI|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        var user=formUser=sheet.field("Пользователь","root",false);
        user.setText("root");
        var port=formPort=sheet.field("Порт SSH","22",false);
        port.setInputType(InputType.TYPE_CLASS_NUMBER);
        port.setText("22");
        var name=formName=sheet.field("Название","необязательно",false);
        sheet.header("Вход");
        keyButton=sheet.value(R.drawable.ic_key,"Ключ SSH","нет · вход по паролю",this::keyMenu);
        var password=formPassword=sheet.field("Пароль","пароль root из письма хостера",true);
        if (saved != null) {
            host.setText(saved.getString("host",""));
            port.setText(saved.getString("port","22"));
            user.setText(saved.getString("user","root"));
            name.setText(saved.getString("name",""));
        }
        sheet.line("Новый сервер с Ubuntu или Debian. Войти можно паролем или ключом SSH: своим (вставить или открыть файл "+
                "OpenSSH, PEM или PuTTY) или ключом этого телефона, который добавляют у хостера. Приложение само настроит "+
                "серверную часть; пароль и ваш ключ не сохраняются. Сервер, который уже есть в списке (например, "+
                "переустановленный VPS), ставится заново на то же место.");
        sheet.group().add(b.item(0,0,"Где взять сервер?",b.LABEL,null,R.drawable.ic_chevron,()->explain("Где взять сервер?",
                "Арендуйте VPS у любого хостера: 1 ядро, 1 ГБ памяти, Ubuntu 22.04/24.04 или Debian 12, один публичный IPv4 — "+
                "обычно 3–6 $ в месяц. Выбирайте страну, адрес которой должны видеть сайты. После оплаты придёт письмо "+
                "с IP-адресом и паролем root — введите их здесь.")));
        sheet.group().add(b.item(0,0,"Что будет установлено?",b.LABEL,null,R.drawable.ic_chevron,()->explain("Что будет установлено?",
                "Серверная часть IPSurf: Hysteria 2 для UDP-подключения и Xray-core для TCP-подключения по порту 443 рядом "+
                "с небольшим сайтом со своим сертификатом (если хостер позволяет его выпустить). Только официальные выпуски "+
                "с GitHub, сверенные по контрольной сумме. Защита SSH от подбора пароля (fail2ban) и автоматические обновления "+
                "безопасности. Сервер выходит в интернет только по IPv4 и не пускает к локальным адресам.")));
        sheet.confirm("Установить",()->{
            String ip=host.getText().toString().trim();
            String title=name.getText().toString().trim();
            try {
                if (privateKey == null && !phoneKey && password.length()==0) { b.note("Нужен пароль или ключ"); return; }
                var server=new Server(b,ip,Integer.parseInt(port.getText().toString()),
                        user.getText().toString().trim(),this::progress);
                String existing=lib.find(ip);
                Runnable go=()->{
                    byte[] secret=password.getText().toString().getBytes(StandardCharsets.UTF_8);
                    password.setText("");
                    byte[] key=privateKey;
                    privateKey=null;
                    boolean phone=phoneKey;
                    sheet.dialog.dismiss();
                    var admin=existing == null ? null : lib.servers().optJSONObject(existing).optJSONObject("admin");
                    // The SSH key this phone already trusts for that server is checked first; a changed one is
                    // shown by its fingerprint before the password goes out.
                    String pin=admin != null && admin.optString("host").equals(ip) ? admin.optString("pin") : "";
                    runInstall(server,title.isEmpty() ? "Мой сервер" : title,secret,key,phone,pin,Server.device(),existing);
                };
                if (existing == null) { go.run(); return; }
                b.ask("Установить заново на «"+lib.servers().optJSONObject(existing).optString("name")+"»?",
                        "Сервер "+ip+" уже есть в списке. После установки он получит новый доступ во всех профилях, "+
                        "а входы в аккаунты, данные сайтов, вкладки и закладки останутся. Если установка не удастся, "+
                        "останется как был.","Установить",go);
            } catch (Exception invalid) { b.note("Проверьте IPv4, порт и пользователя"); }
        });
        sheet.dialog.setOnDismissListener(d->{ wipe(); if (form == sheet) form=null; });
        sheet.show();
        sheet.dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
    }
    private void useKey(byte[] bytes,String how) {
        wipe();
        privateKey=bytes;
        phoneKey=false;
        String type=keyType(bytes);
        keyButton.setText(type == null ? how : type+" · "+how);
        formPassword.setHint("пароль ключа, если он есть");
    }
    /** The kind of a private key a person gave (JSch reads OpenSSH, PEM, PKCS#8 and PuTTY), or null if unreadable. */
    static String keyType(byte[] bytes) {
        try {
            var kp=com.jcraft.jsch.KeyPair.load(new com.jcraft.jsch.JSch(),bytes.clone(),null);
            String t=switch (kp.getKeyType()) {
                case com.jcraft.jsch.KeyPair.RSA -> "RSA";
                case com.jcraft.jsch.KeyPair.ECDSA -> "ECDSA";
                case com.jcraft.jsch.KeyPair.ED25519 -> "Ed25519";
                default -> "ключ";
            };
            boolean locked=kp.isEncrypted();
            kp.dispose();
            return t+(locked ? ", с паролем" : "");
        } catch (Exception unreadable) { return null; }
    }
    private void keyMenu() {
        var sheet=b.new Sheet("Ключ SSH");
        sheet.item(R.drawable.ic_pencil,"Вставить текст ключа",()->{
            var paste=b.new Sheet("Закрытый ключ");
            var field=paste.field("Текст закрытого ключа: OpenSSH, PEM или PuTTY",true);
            field.setSingleLine(false);
            field.setMaxLines(8);
            paste.confirm("Готово",()->{
                byte[] bytes=field.getText().toString().trim().getBytes(StandardCharsets.UTF_8);
                field.setText("");
                if (keyType(bytes) == null) { Arrays.fill(bytes,(byte)0); b.note("Это не закрытый ключ SSH"); return; }
                paste.dialog.dismiss();
                if (form != null && form.dialog.isShowing()) useKey(bytes,"вставлен");
            });
            paste.line("OpenSSH, PEM (RSA, EC), PKCS#8 или PuTTY (.ppk). Если ключ защищён паролем, введите его в поле «Пароль».");
            paste.dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            paste.show();
        });
        sheet.item(R.drawable.ic_file,"Открыть файл ключа",()->pick(SSH));
        sheet.item(R.drawable.ic_key,"Ключ этого телефона",this::phoneKeySheet);
        if (privateKey != null || phoneKey) sheet.item(R.drawable.ic_close,"Без ключа — по паролю",()->{
            wipe(); phoneKey=false; keyButton.setText("нет · вход по паролю"); formPassword.setHint("пароль root из письма хостера");
        });
        sheet.show();
    }
    /** A key made in Android Keystore for logging in to the person's servers: it never leaves the phone; its public
     *  line is added at the hoster (SSH keys in the panel) or to ~/.ssh/authorized_keys of the server. */
    private void phoneKeySheet() {
        DeviceIdentity identity;
        try { identity=new DeviceIdentity(LOGIN,true); }
        catch (Exception failed) { b.note("Android Keystore не поддерживает ключи Ed25519"); return; }
        String line=identity.line()+" ipsurf-android";
        var sheet=b.new Sheet("Ключ этого телефона");
        sheet.line("Добавьте эту строку у хостера (раздел «SSH-ключи», до создания или переустановки сервера) или в файл "+
                "~/.ssh/authorized_keys на сервере. Закрытая часть ключа хранится в защищённом хранилище телефона и не покидает его.");
        var t=b.text(line,13,b.LABEL);
        t.setTextIsSelectable(true);
        t.setTypeface(Typeface.MONOSPACE);
        t.setPadding(b.dp(16),b.dp(12),b.dp(16),b.dp(12));
        t.setBackground(b.rounded(b.SHEET_CARD,b.dp(14)));
        sheet.add(t);
        sheet.item(R.drawable.ic_share,"Скопировать",()->{
            b.getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("SSH",line));
            b.note("Скопировано");
        });
        sheet.item(R.drawable.ic_share,"Отправить…",()->b.startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND)
                .setType("text/plain").putExtra(Intent.EXTRA_TEXT,line),"Ключ SSH")));
        sheet.item(R.drawable.ic_key,"Войти этим ключом",()->{
            if (form == null || !form.dialog.isShowing()) return;
            wipe();
            phoneKey=true;
            keyButton.setText("ключ этого телефона");
            formPassword.setHint("не нужен");
        });
        sheet.show();
    }
    static final String LOGIN="login";
    private void explain(String title,String text) {
        var sheet=b.new Sheet(title);
        sheet.line(text);
        sheet.show();
    }
    /** Android may stop the app while the file picker is open: the form comes back without secrets. */
    void save(Bundle out) {
        if (form == null || !form.dialog.isShowing()) return;
        var f=new Bundle();
        f.putString("host",formHost.getText().toString());
        f.putString("port",formPort.getText().toString());
        f.putString("user",formUser.getText().toString());
        f.putString("name",formName.getText().toString());
        out.putBundle("setup.install",f);
    }
    void restore(Bundle saved) {
        Bundle f=saved == null ? null : saved.getBundle("setup.install");
        if (f != null) install(f);
    }

    private AlertDialog waiting;
    private void begin(String title) {
        busy=true;
        waiting=new AlertDialog.Builder(b).setTitle(title).setMessage("Подключаемся по SSH…").setCancelable(false).show();
    }
    private void progress(String s) { b.runOnUiThread(()->{ if (waiting!=null) waiting.setMessage(s); }); }
    private void end() { busy=false; if (waiting != null) waiting.dismiss(); waiting=null; }
    /** {@code target}: the server already in the list at that address; it gets the new access in place. */
    private void runInstall(Server server,String title,byte[] pass,byte[] key,boolean phone,String pin,String device,String target) {
        begin("Установка");
        Runnable clear=()->{Arrays.fill(pass,(byte)0);if (key!=null) Arrays.fill(key,(byte)0);};
        var before=target == null ? null : lib.servers().optJSONObject(target);
        var oldAdmin=before == null ? null : before.optJSONObject("admin");
        String retire=oldAdmin != null && oldAdmin.optString("host").equals(Library.access(before).host())
                ? oldAdmin.optString("device") : null;
        io.execute(()->{
            try {
                if (key != null) {
                    var kp=com.jcraft.jsch.KeyPair.load(new com.jcraft.jsch.JSch(),key.clone(),null);
                    boolean open=!kp.isEncrypted() || kp.decrypt(pass.clone());
                    kp.dispose();
                    if (!open) throw new Server.Problem(pass.length == 0 ? "Ключ SSH защищён паролем: введите его в поле «Пароль»."
                            : "Пароль ключа SSH не подходит.");
                }
                var login=phone ? new DeviceIdentity(LOGIN,false) : null;
                var out=server.install(pass,key,login,pin,device,retire);
                clear.run();
                b.runOnUiThread(()->{
                    end();
                    try {
                        if (target != null && lib.servers().has(target)) {
                            var replaced=lib.replace(target,out.profile(),out.admin());
                            if (replaced != null && !replaced.optString("device").equals(device))
                                try { DeviceIdentity.delete(replaced.optString("device")); } catch (Exception ignored) {}
                            var users=lib.users(target);
                            if (!users.isEmpty() && !users.contains(lib.id())) lib.select(users.get(0));
                            else if (users.isEmpty()) lib.newProfile(lib.servers().optJSONObject(target).optString("name"),target);
                        } else lib.add(out.profile(),title,out.admin());
                    } catch (Exception failed) { b.note("Сервер установлен, профиль не записан. Устройство " + device); return; }
                    finished(out);
                });
            } catch (Server.Confirm check) {
                b.runOnUiThread(()->{
                    end();
                    new AlertDialog.Builder(b).setTitle(check.changed ? "Ключ сервера SSH изменился" : "Ключ сервера SSH")
                            .setMessage((check.changed ? "Сервер отвечает другим ключом, чем при прошлой установке. "+
                                    "Так бывает после переустановки VPS. Сверьте новый отпечаток с данными хостера.\n\n" :
                                    "Сверьте отпечаток с данными хостера перед входом.\n\n")+check.fingerprint)
                            .setNegativeButton("Отмена",(d,w)->clear.run()).setOnCancelListener(d->clear.run())
                            .setPositiveButton("Доверять",(d,w)->runInstall(server,title,pass,key,phone,check.fingerprint,device,target)).show();
                });
            } catch (Exception failed) {
                clear.run();
                b.runOnUiThread(()->{end(); b.ask("Не удалось установить сервер",message(failed)+"\nУстройство "+device,
                        "Повторить",this::install);});
            }
        });
    }
    /** The new profile opens. What the server could not set up is said once, with what it means:
     *  without the TCP door a network that blocks UDP leaves this profile without a way. */
    private void finished(Server.Installed out) {
        var lines=new ArrayList<String>();
        for (String code : out.warnings()) {
            String text=Server.warning(code);
            if (text != null && !lines.contains(text)) lines.add(text);
        }
        if (!out.xhttp() && lines.stream().noneMatch(l->l.contains("XHTTP")))
            lines.add("Запасной TCP-вход (XHTTP) на сервере не настроен: работает только UDP (HOP).");
        if (!out.xhttp()) lines.add("В сети, которая режет UDP, этот профиль не откроет сайты. "+
                "Освободите на сервере порты 80 и 443 (TCP) и установите его заново — профиль сохранится.");
        if (lines.isEmpty()) { b.switched(); return; }
        new AlertDialog.Builder(b).setTitle("Сервер установлен").setMessage(String.join("\n\n",lines))
                .setCancelable(false).setPositiveButton("Понятно",(d,w)->b.switched()).show();
    }

    private String message(Exception e) {
        return e instanceof Server.Problem ? e.getMessage() : "Проверьте соединение и формат ключа SSH.";
    }
    private void manage(String sid,JSONObject admin,String action,String device) {
        begin("Устройства");
        io.execute(()->{
            try {
                var result=Server.manage(b,admin,action,device);
                b.runOnUiThread(()->{
                    end();
                    try {
                        switch (action) {
                            case "list-devices" -> {
                                var sheet=b.new Sheet("Устройства");
                                JSONArray names=result.getJSONArray("devices");
                                for (int i=0;i<names.length();i++) {
                                    String n=names.getString(i);
                                    boolean me=n.equals(admin.optString("device"));
                                    sheet.choice(n,me ? "это устройство" : "нажмите, чтобы отозвать доступ",false,()->b.ask("Отозвать доступ?",
                                            n+(me ? "\nЭтот телефон больше не подключится к серверу и потеряет управление им." : ""),
                                            "Отозвать",()->manage(sid,admin,"revoke-device",n)));
                                }
                                sheet.line("Каждое устройство входит на сервер своим ключом. Отозванное больше не подключится.");
                                sheet.show();
                            }
                            case "revoke-device" -> {
                                Profile.require(device.equals(result.getString("revoked")));
                                if (device.equals(admin.optString("device"))) {
                                    try { DeviceIdentity.delete(device); } catch (Exception ignored) {}
                                    var s=lib.servers().optJSONObject(sid);
                                    if (s != null) { s.remove("admin"); lib.save(); }
                                    b.ask("Доступ этого телефона отозван","Сервер больше не пускает этот телефон. Выберите для "+
                                            "профилей с ним другой сервер или удалите их.","Серверы",this::catalog);
                                } else b.note("Доступ отозван");
                            }
                            case "add-device" -> {
                                Profile.require(device.equals(result.getString("device")));
                                Profile p=Server.result(result,admin.getString("host"));
                                var s=lib.servers().optJSONObject(sid);
                                share(p.key(s == null ? "Мой сервер" : s.optString("name")),device);
                            }
                        }
                    } catch (Exception bad) { b.note("Проверьте список устройств на сервере"); }
                });
            } catch (Exception failed) { b.runOnUiThread(()->{end(); b.note(message(failed));}); }
        });
    }
    private void share(String value,String device) throws Exception {
        var matrix=new QRCodeWriter().encode(value,BarcodeFormat.QR_CODE,900,900);
        Bitmap bmp=Bitmap.createBitmap(900,900,Bitmap.Config.RGB_565);
        for (int y=0;y<900;y++) for (int x=0;x<900;x++) bmp.setPixel(x,y,matrix.get(x,y)?Color.BLACK:Color.WHITE);
        var sheet=b.new Sheet("Поделиться доступом");
        sheet.line(device+" · этот код даёт доступ к серверу. Покажите его только получателю.");
        ImageView qr=new ImageView(b);
        qr.setAdjustViewBounds(true);
        qr.setImageBitmap(bmp);
        qr.setBackground(b.rounded(Color.WHITE,b.dp(18)));
        qr.setPadding(b.dp(14),b.dp(14),b.dp(14),b.dp(14));
        qr.setClipToOutline(true);
        sheet.add(qr);
        sheet.item(R.drawable.ic_share,"Отправить ключ…",()->b.startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND)
                .setType("text/plain").putExtra(Intent.EXTRA_TEXT,value),"Поделиться доступом")));
        sheet.dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        sheet.show();
    }
}

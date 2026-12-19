package app.ipsurf.android;

import android.app.*;
import android.content.*;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.*;
import android.graphics.drawable.*;
import android.net.Uri;
import android.os.*;
import android.text.*;
import android.view.*;
import android.view.inputmethod.*;
import android.widget.*;
import org.json.*;
import org.mozilla.geckoview.*;
import java.util.*;

public final class Browser extends Panel implements GeckoSession.PromptDelegate,
        GeckoSession.NavigationDelegate, GeckoSession.ProgressDelegate, GeckoSession.ContentDelegate,
        GeckoSession.ScrollDelegate {
    private static final String TEST="resource://android/assets/selftest.html";
    private static final String SELF="ipsurf:test";
    private static Route route;
    private static GeckoRuntime runtime;
    private static Library library;
    private static boolean shield;
    private final ArrayList<Tab> tabs=new ArrayList<>();
    private static final class Tab {
        String url, document="", title="";
        GeckoSession session;
        Bitmap thumb;
        boolean back,forward,pending;
        Tab(String url) { this.url=url; pending=!url.isEmpty(); }
        // A provisional destination never identifies a previous document.
        String address() { return document.isEmpty() ? url : document; }
    }
    private Tab active;
    private GeckoView web;
    private EditText bar;
    private FrameLayout root;
    private LinearLayout home,panel,profileButton,compact;
    /** Behind the status bar: the colour of the page's top edge, so the page seems to go on under the clock and
     *  the camera (as on iPhone); the app's own background over the start page. */
    private View band;
    private TextView compactText;
    private ImageView compactShield;
    /** System bars and keyboard (px), the bar's last full height, and the bar's state: the full floating bar, or
     *  (reading down a page) the small capsule with the site's name, as IPSurf for iPhone. */
    private int insetTop,insetNav,insetIme,insetLeft,insetRight,panelHeight;
    private boolean collapsed;
    private int scrollAnchor,scrollLast,scrollDirection;
    private long sampledAt;
    private ImageView shieldIcon;
    private ImageButton backButton,forwardButton,reloadButton;
    private TextView banner,cancelEdit,tabCount,profileLabel;
    private ProgressBar progress;
    private Boolean arrangedWide;
    private int nightMode;
    /** What went wrong with the page or the engine, said once on the bar until the next page starts. */
    private String problem;
    private boolean loading,stopped;
    private Setup setup;
    private Transfers files;
    private SelfUpdate update;
    private Route.State state=new Route.State("Нет сервера · сеть закрыта",null,null);
    private boolean starting,leaving;
    private String prompted;
    private String upgraded;
    private long upgradedAt;
    private long background;
    private final Handler ui=new Handler(Looper.getMainLooper());

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        try {
            nightMode=getResources().getConfiguration().uiMode&Configuration.UI_MODE_NIGHT_MASK;
            if (library==null) {
                library=new Library(this);
                library.collect();
                Library.erase(new java.io.File(getCacheDir(),"uploads"));
            }
            setup=new Setup(this,library);
            files=new Transfers(this);
            update=new SelfUpdate(this);
            layout();
            if (library.current()!=null) {
                JSONArray urls=library.current().getJSONArray("tabs");
                for (int i=0;i<urls.length();i++) tabs.add(new Tab(urls.getString(i)));
                active=tabs.get(library.current().optInt("selected",0));
                if (route==null) route=new Route(this,library);
                route.attach(this);
            } else {
                active=new Tab("");
                tabs.add(active);
                update(state);
            }
            incoming(getIntent());
            setup.restore(saved);
            if (saved==null) root.post(this::whatsNew);
        } catch (Exception failed) {
            setContentView(text("Не удалось открыть хранилище или запустить локальный прокси. Сеть закрыта.",18,LABEL));
        }
    }

    /** The page fills the screen: under the status bar (whose band takes the page's colour) and under the floating
     *  bar and the gesture area (as on iPhone). Gecko is told how much of its bottom the bar covers (its dynamic
     *  toolbar), so fixed footers sit above the bar and the end of a page can be read above it. */
    private void layout() {
        root=new FrameLayout(this);
        // Hardware Enter leaves Android in keyboard navigation mode. Give focus
        // a stable destination instead of letting it return to the first field.
        root.setFocusableInTouchMode(true);
        // ...without Android's grey focus highlight over the whole screen in that mode.
        root.setDefaultFocusHighlightEnabled(false);
        web=new GeckoView(this);
        root.addView(web,new FrameLayout.LayoutParams(-1,-1));
        ScrollView scroll=new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        home=stack();
        scroll.addView(home);
        root.addView(scroll,new FrameLayout.LayoutParams(-1,-1));
        progress=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);
        progress.setVisibility(View.INVISIBLE);
        root.addView(progress,new FrameLayout.LayoutParams(-1,dp(3),Gravity.TOP));
        band=new View(this);
        root.addView(band,new FrameLayout.LayoutParams(-1,0,Gravity.TOP));
        panel=stack();
        root.addView(panel,new FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM));
        compact=row();
        compact.setPadding(dp(14),0,dp(16),0);
        compact.setContentDescription("Показать панель");
        compactShield=new ImageView(this);
        compact.addView(compactShield,new LinearLayout.LayoutParams(dp(18),dp(18)));
        compactText=strong("",15,LABEL);
        compactText.setMaxLines(1);
        compactText.setEllipsize(TextUtils.TruncateAt.END);
        compactText.setMaxWidth(dp(200));
        compactText.setPadding(dp(8),0,0,0);
        compact.addView(compactText);
        compact.setOnClickListener(v->collapse(false));
        compact.setVisibility(View.GONE);
        root.addView(compact,new FrameLayout.LayoutParams(-2,dp(40),Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL));
        root.setOnApplyWindowInsetsListener((v,i)->{
            insetTop=i.getSystemWindowInsetTop();
            insetLeft=i.getSystemWindowInsetLeft();
            insetRight=i.getSystemWindowInsetRight();
            if (Build.VERSION.SDK_INT>=30) {
                insetNav=i.getInsets(WindowInsets.Type.navigationBars()).bottom;
                insetIme=i.getInsets(WindowInsets.Type.ime()).bottom;
            } else {
                insetNav=i.getStableInsetBottom();
                insetIme=Math.max(0,i.getSystemWindowInsetBottom()-insetNav);
            }
            place();
            // WindowInsets.CONSUMED is API 30: on Android 10 reading it stops the app at its first layout.
            return Build.VERSION.SDK_INT>=30 ? WindowInsets.CONSUMED : consumed(i);
        });
        panel.addOnLayoutChangeListener((v,l,t,r,bottom,ol,ot,or,ob)->{
            int h=bottom-t;
            if (h>0 && h!=panelHeight) { panelHeight=h; root.post(this::place); }
        });
        setContentView(root);
        if (Build.VERSION.SDK_INT>=30) getWindow().setDecorFitsSystemWindows(false);
        else root.setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE|View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                |View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        chrome();
        if (Build.VERSION.SDK_INT>=33) getOnBackInvokedDispatcher().registerOnBackInvokedCallback(0,this::back);
    }
    /** Where the page, the bar and the capsule go for the current insets and state. A page's own text field with
     *  the keyboard up hides the bar (as on iPhone); the address field keeps it above the keyboard. */
    private void place() {
        if (panel==null || web==null) return;
        root.setPadding(insetLeft,0,insetRight,0);
        boolean keyboard=insetIme>0, editing=bar!=null && bar.hasFocus();
        boolean page=pageShown();
        boolean hide=keyboard && !editing && page;
        boolean small=collapsed && page && !editing && !hide;
        var bl=(FrameLayout.LayoutParams)band.getLayoutParams();
        bl.height=insetTop;
        var wl=(FrameLayout.LayoutParams)web.getLayoutParams();
        wl.topMargin=insetTop;
        wl.bottomMargin=keyboard ? insetIme : 0;
        ((FrameLayout.LayoutParams)progress.getLayoutParams()).topMargin=insetTop;
        ((FrameLayout.LayoutParams)panel.getLayoutParams()).setMargins(dp(8),0,dp(8),Math.max(insetNav,insetIme)+dp(6));
        ((FrameLayout.LayoutParams)compact.getLayoutParams()).bottomMargin=insetNav+dp(4);
        panel.setVisibility(hide || small ? View.GONE : View.VISIBLE);
        compact.setVisibility(small ? View.VISIBLE : View.GONE);
        int full=(panelHeight>0 ? panelHeight : dp(100))+dp(6)+(keyboard ? 0 : insetNav);
        int shown=hide ? 0 : small ? dp(44)+insetNav : full;
        web.setDynamicToolbarMaxHeight(hide ? 0 : full);
        web.setVerticalClipping(hide ? 0 : shown-full);
        ((View)home.getParent()).setPadding(0,insetTop,0,full+dp(8));
        root.requestLayout();
    }
    /** A page is on screen (not the start page). */
    private boolean pageShown() {
        return active!=null && !active.url.isEmpty() && ready() && active.session!=null && web.getVisibility()==View.VISIBLE;
    }
    /** Reading down a page folds the bar into the capsule; going up, reaching the top, a new page or a tap on the
     *  capsule brings it back (ChromeScroll of IPSurf for iPhone: 30 px down to fold, 18 px up to unfold). */
    private void collapse(boolean on) {
        if (collapsed==on) return;
        if (on && (!pageShown() || problem!=null || (bar!=null && bar.hasFocus()))) return;
        collapsed=on;
        if (on) compactLine();
        android.transition.TransitionManager.beginDelayedTransition(root,new android.transition.AutoTransition().setDuration(160));
        place();
        ui.postDelayed(this::sampleBand,320);
    }
    private void compactLine() {
        if (compactText==null || active==null) return;
        String f=ready() ? flag() : "";
        compactText.setText((f.isEmpty() ? "" : f+"  ")+host(active.address()));
        compactShield.setImageResource(direct() ? R.drawable.ic_shield_direct : R.drawable.ic_shield_ok);
        compact.setBackground(rounded(CHROME,dp(20)));
        compact.setElevation(night() ? 0 : dp(5));
    }
    @Override public void onScrollChanged(GeckoSession s,int x,int y) {
        if (active==null || s!=active.session) return;
        if (y<=2) { scrollAnchor=y; scrollLast=y; collapse(false); return; }
        int direction=Integer.signum(y-scrollLast);
        if (direction!=0 && direction!=scrollDirection) { scrollAnchor=scrollLast; scrollDirection=direction; }
        scrollLast=y;
        if (!collapsed && y-scrollAnchor>=30) collapse(true);
        else if (collapsed && scrollAnchor-y>=18) collapse(false);
        ui.removeCallbacks(sampler);
        ui.postDelayed(sampler,450);
    }
    private final Runnable sampler=this::sampleBand;
    /** The status bar's band takes the colour of the page's top edge, with clock and icons in the shade that reads
     *  on it; over the start page, the app's background. One capture at most every 1.5 s. */
    private void sampleBand() {
        if (band==null) return;
        if (!pageShown() || web.getSession()!=active.session) { paintBand(BG); return; }
        long now=SystemClock.elapsedRealtime();
        if (now-sampledAt<1500) return;
        sampledAt=now;
        try {
            web.capturePixels().accept(picture->{
                if (picture==null) return;
                int c=topColour(picture);
                picture.recycle();
                if (pageShown()) paintBand(c);
            },failed->{});
        } catch (Exception unavailable) { /* the band keeps its colour */ }
    }
    static int topColour(Bitmap picture) {
        int w=picture.getWidth(), y=Math.min(2,picture.getHeight()-1);
        if (w<=0 || y<0) return Color.WHITE;
        var count=new HashMap<Integer,Integer>();
        int best=0, colour=Color.WHITE;
        for (int k=1;k<32;k++) {
            int p=picture.getPixel(w*k/32,y)|0xFF000000, q=p&0xFFF8F8F8;
            int n=count.merge(q,1,Integer::sum);
            if (n>best) { best=n; colour=p; }
        }
        return colour;
    }
    private void paintBand(int colour) {
        band.setBackgroundColor(colour|0xFF000000);
        double lum=(0.2126*Color.red(colour)+0.7152*Color.green(colour)+0.0722*Color.blue(colour))/255;
        if (Build.VERSION.SDK_INT>=30 && getWindow().getInsetsController()!=null)
            getWindow().getInsetsController().setSystemBarsAppearance(lum>0.55 ? WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS : 0,
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS);
    }
    /** The floating bar of IPSurf for iPhone: the address with its shield, then back, forward, the profile with
     *  its country, the tabs and the menu. An unfolded Fold gets it in one row. Built again when the width class
     *  or the phone's light/dark setting changes. */
    private void chrome() {
        String typed=bar!=null && bar.hasFocus() ? bar.getText().toString() : null;
        arrangedWide=wide();
        panel.removeAllViews();
        root.setBackgroundColor(BG);
        bars();
        progress.setProgressTintList(ColorStateList.valueOf(ACCENT));
        progress.setProgressBackgroundTintList(ColorStateList.valueOf(Color.TRANSPARENT));
        panel.setBackground(rounded(CHROME,dp(24)));
        panel.setElevation(night() ? 0 : dp(6));
        panel.setPadding(dp(6),dp(6),dp(6),dp(4));

        banner=strong("",14,ORANGE);
        banner.setBackground(rounded(alpha(ORANGE,0.14f),dp(14)));
        banner.setPadding(dp(12),dp(9),dp(12),dp(9));
        banner.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_shield_wait,0,0,0);
        banner.setCompoundDrawablePadding(dp(10));
        banner.setGravity(Gravity.CENTER_VERTICAL);
        banner.setOnClickListener(v->connection());
        banner.setVisibility(View.GONE);
        var bl=new LinearLayout.LayoutParams(-1,-2);
        bl.bottomMargin=dp(6);
        panel.addView(banner,bl);

        var capsule=row();
        capsule.setBackground(rounded(CAPSULE,dp(14)));
        capsule.setPadding(dp(1),0,0,0);
        shieldIcon=new ImageView(this);
        shieldIcon.setContentDescription("Соединение");
        shieldIcon.setBackground(ripple(true));
        shieldIcon.setOnClickListener(v->connection());
        // The shield draws at 26 dp where it always stood; the place to touch it is 44 dp, like the bar's other buttons
        // (regression test: 68×68 px, about 26 dp, against Android's 48 dp guidance).
        shieldIcon.setPadding(dp(9),dp(9),dp(9),dp(9));
        capsule.addView(shieldIcon,new LinearLayout.LayoutParams(dp(44),dp(44)));
        bar=input("Поиск или адрес",false);
        bar.setPadding(dp(10),0,dp(4),0);
        bar.setSelectAllOnFocus(true);
        bar.setOnFocusChangeListener((v,focused)->editing(focused));
        bar.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_URI|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        bar.setImeOptions(EditorInfo.IME_ACTION_GO|EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        bar.setOnEditorActionListener((v,a,e)->{
            if (a==EditorInfo.IME_ACTION_GO || e!=null && e.getKeyCode()==KeyEvent.KEYCODE_ENTER) {
                if (e==null || e.getAction()==KeyEvent.ACTION_DOWN) request(bar.getText().toString());
                return true;
            }
            return false;
        });
        flex(capsule,bar);
        reloadButton=tool(R.drawable.ic_reload,"Обновить",this::reload);
        capsule.addView(reloadButton);
        cancelEdit=strong("Отмена",17,ACCENT);
        cancelEdit.setPadding(dp(12),0,dp(8),0);
        cancelEdit.setGravity(Gravity.CENTER);
        cancelEdit.setVisibility(View.GONE);
        cancelEdit.setOnClickListener(v->leaveBar());

        backButton=tool(R.drawable.ic_back,"Назад",this::back);
        forwardButton=tool(R.drawable.ic_forward,"Вперёд",this::forward);
        profileButton=row();
        profileLabel=strong("",16,LABEL);
        profileLabel.setMaxLines(1);
        profileLabel.setEllipsize(TextUtils.TruncateAt.END);
        // The commands keep their place at any width and font size: the profile's name gets what is left (review
        // regression test: at 320 dp and a large font «Меню» fell off the bar).
        int screen=getResources().getConfiguration().screenWidthDp;
        profileLabel.setMaxWidth(dp(arrangedWide ? 240 : Math.max(48,Math.min(170,screen-4*46-42-16))));
        profileButton.addView(profileLabel);
        var down=icon(R.drawable.ic_down,LABEL,16);
        ((LinearLayout.LayoutParams)down.getLayoutParams()).leftMargin=dp(4);
        profileButton.addView(down);
        profileButton.setPadding(dp(12),0,dp(10),0);
        profileButton.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33808080),null,rounded(Color.WHITE,dp(14))));
        profileButton.setContentDescription("Профили и серверы");
        profileButton.setOnClickListener(v->setup.profiles());
        var tabsButton=new FrameLayout(this);
        var tabsIcon=new ImageView(this);
        tabsIcon.setImageResource(R.drawable.ic_tabs);
        tabsIcon.setImageTintList(ColorStateList.valueOf(ACCENT));
        tabsButton.addView(tabsIcon,new FrameLayout.LayoutParams(dp(24),dp(24),Gravity.CENTER));
        tabCount=text("",10,ACCENT);
        tabCount.setTypeface(BOLD);
        tabCount.setGravity(Gravity.CENTER);
        tabCount.setTranslationX(-dp(2.5f));
        tabCount.setTranslationY(dp(2.5f));
        tabsButton.addView(tabCount,new FrameLayout.LayoutParams(-1,-1));
        tabsButton.setBackground(ripple(true));
        tabsButton.setContentDescription("Вкладки");
        tabsButton.setOnClickListener(v->listTabs());
        var menu=tool(R.drawable.ic_more,"Меню",this::menu);
        var line=row();
        if (arrangedWide) {
            line.addView(backButton);
            line.addView(forwardButton);
            var cl=new LinearLayout.LayoutParams(0,dp(44),1);
            cl.leftMargin=dp(6);
            cl.rightMargin=dp(4);
            line.addView(capsule,cl);
            line.addView(cancelEdit,new LinearLayout.LayoutParams(-2,dp(44)));
            line.addView(profileButton,new LinearLayout.LayoutParams(-2,dp(44)));
            line.addView(tool(R.drawable.ic_plus,"Новая вкладка",()->newTab("")));
            line.addView(tabsButton,new LinearLayout.LayoutParams(dp(46),dp(44)));
            line.addView(menu);
            panel.addView(line);
        } else {
            var top=row();
            top.addView(capsule,new LinearLayout.LayoutParams(0,dp(46),1));
            top.addView(cancelEdit,new LinearLayout.LayoutParams(-2,dp(46)));
            panel.addView(top);
            line.setPadding(0,dp(4),0,0);
            line.addView(backButton);
            line.addView(forwardButton);
            space(line);
            line.addView(profileButton,new LinearLayout.LayoutParams(-2,dp(44)));
            space(line);
            line.addView(tabsButton,new LinearLayout.LayoutParams(dp(46),dp(44)));
            line.addView(menu);
            panel.addView(line);
        }
        if (typed!=null) { bar.requestFocus(); bar.setText(typed); }
    }
    @Override protected void onNewIntent(Intent intent) { super.onNewIntent(intent); incoming(intent); }
    private void incoming(Intent intent) {
        if (Intent.ACTION_VIEW.equals(intent.getAction()) && intent.getData()!=null) {
            String value=intent.getDataString();
            setIntent(new Intent(this,Browser.class));
            setup.offer(value);
        }
    }
    @Override public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        int mode=c.uiMode&Configuration.UI_MODE_NIGHT_MASK;
        if (mode!=nightMode && panel!=null) {
            nightMode=mode;
            palette();
            chrome();
        }
        if (active!=null) refresh();
    }
    void refresh() {
        if (leaving || active==null) return;
        if (arrangedWide==null || arrangedWide!=wide()) chrome();
        nav();
        String flag=ready() ? flag() : "";
        profileLabel.setText((flag.isEmpty() ? "" : flag+"  ")+library.title());
        banner.setText(problem);
        banner.setVisibility(problem==null ? View.GONE : View.VISIBLE);
        showAddress();
        boolean show=active.url.isEmpty() || !ready() || active.session==null;
        web.setVisibility(show ? View.INVISIBLE : View.VISIBLE);
        ((View)home.getParent()).setVisibility(show ? View.VISIBLE : View.GONE);
        if (show) start(); else home.removeAllViews();
        if (show || problem!=null) collapsed=false;
        if (collapsed) compactLine();
        place();
        if (show) paintBand(BG);
    }
    /** The shield, the arrows, reload and the tab count follow the page without rebuilding anything. */
    private void nav() {
        if (shieldIcon==null || active==null) return;
        boolean on=ready();
        shieldIcon.setImageResource(on ? (direct() ? R.drawable.ic_shield_direct : R.drawable.ic_shield_ok)
                : state.proposal()!=null ? R.drawable.ic_shield_bad : R.drawable.ic_shield_wait);
        backButton.setAlpha(active.back || !active.url.isEmpty() || tabs.size()>1 ? 1f : 0.35f);
        boolean ahead=active.forward && active.session!=null && on;
        forwardButton.setEnabled(ahead);
        forwardButton.setAlpha(ahead ? 1f : 0.35f);
        reloadButton.setImageResource(loading && on ? R.drawable.ic_stop : R.drawable.ic_reload);
        reloadButton.setContentDescription(loading && on ? "Остановить" : "Обновить");
        reloadButton.setVisibility(active.url.isEmpty() || bar.hasFocus() ? View.GONE : View.VISIBLE);
        tabCount.setText(tabs.size()>99 ? ":)" : String.valueOf(tabs.size()));
    }
    /** The new-tab page of IPSurf for iPhone: favourites and recent sites, the server one small line at the
     *  top - until there is no server or no verified exit, then that is the one thing the page shows. */
    private void start() {
        home.removeAllViews();
        int width=getResources().getConfiguration().screenWidthDp;
        int side=wide() ? 40 : 20;
        home.setPadding(dp(side),dp(22),dp(side),dp(28));
        home.setGravity(Gravity.CENTER_HORIZONTAL);
        var page=stack();
        int content=Math.min(width-2*side,680);
        home.addView(page,new LinearLayout.LayoutParams(dp(content),-2));
        if (library.current()==null) {
            var art=new ImageView(this);
            art.setImageResource(R.drawable.ipsurf_art);
            art.setBackground(rounded(Color.BLACK,dp(24)));
            art.setClipToOutline(true);
            var al=new LinearLayout.LayoutParams(dp(96),dp(96));
            al.gravity=Gravity.CENTER_HORIZONTAL;
            al.topMargin=dp(wide() ? 30 : 12);
            page.addView(art,al);
            var name=text("IPSurf",34,LABEL);
            name.setTypeface(BOLD);
            name.setGravity(Gravity.CENTER);
            name.setPadding(0,dp(14),0,0);
            page.addView(name);
            var motto=text("Все сайты — с IP вашего сервера",17,SECONDARY);
            motto.setGravity(Gravity.CENTER);
            motto.setPadding(0,dp(4),0,dp(22));
            page.addView(motto);
            page.addView(card(R.drawable.ic_server,ACCENT,"Подключите свой сервер",
                    "IPSurf открывает все сайты через ваш собственный сервер — сайты видят только его адрес. "+
                    "Установите его на свой VPS в несколько нажатий или добавьте ключ, который вам дали.",
                    pill("Установить на свой сервер",true,setup::install),
                    pill("У меня есть ключ, QR или подписка",false,setup::importKey)));
            if (library.directId()!=null) {
                var lp=new LinearLayout.LayoutParams(-1,-2);
                lp.topMargin=dp(14);
                page.addView(pill("Открыть сайты напрямую",false,()->{library.select(library.directId());switched();}),lp);
                var hint=text("Профиль «Напрямую» — без сервера: сайты видят ваш адрес.",13,SECONDARY);
                hint.setGravity(Gravity.CENTER);
                hint.setPadding(0,dp(6),0,0);
                page.addView(hint);
            }
        } else if (!ready()) {
            String proposed=state.proposal();
            String old=route==null ? "" : route.profile.exit();
            if (proposed!=null) page.addView(card(R.drawable.ic_shield_bad,0,
                    old.isEmpty() ? "Подтвердите выход" : "Адрес выхода изменился",
                    "Сайты увидели бы "+proposed+(old.isEmpty() ? "" : " вместо "+old)+
                    ". Ничего не отправлено. Примите адрес, только если вы сами переносили сервер или сверили его у владельца сервера.",
                    pill("Проверить адрес",true,this::connection),pill("Серверы",false,setup::profiles)));
            else page.addView(card(R.drawable.ic_shield_wait,0,"Подключаемся к «"+library.title()+"»",
                    state.text()+(active.url.isEmpty() ? "" : direct() ? "\n\nАдрес сохранён. Страница откроется напрямую, как только будет сеть."
                            : "\n\nАдрес сохранён. Откроем страницу, как только выход будет проверен."),
                    pill("Повторить",true,this::connection),pill("Серверы",false,setup::profiles)));
        } else {
            var status=row();
            status.setPadding(dp(4),dp(2),dp(4),dp(4));
            status.addView(icon(direct() ? R.drawable.ic_shield_direct : R.drawable.ic_shield_ok,0,18));
            var said=text(direct() ? "Напрямую · сайты видят ваш адрес"
                    : "Сайты видят только "+route.profile.exit()+" · "+library.title(),14,SECONDARY);
            said.setPadding(dp(8),0,0,0);
            flex(status,said);
            status.setOnClickListener(v->connection());
            page.addView(status);
            var marks=library.current().optJSONArray("marks");
            var recent=recent(8);
            if (marks!=null && marks.length()>0) {
                page.addView(heading("Избранное"));
                int columns=Math.max(4,content/88);
                LinearLayout line=null;
                for (int i=0;i<marks.length();i++) {
                    if (i%columns==0) {
                        line=row();
                        line.setGravity(Gravity.TOP);
                        page.addView(line,new LinearLayout.LayoutParams(-1,-2));
                    }
                    flex(line,favourite(marks.optString(i)));
                }
                for (int i=marks.length()%columns;i>0 && i<columns;i++) space(line);
            }
            if (!recent.isEmpty()) {
                page.addView(heading("Недавние"));
                var list=new Group(CARD);
                for (String url:recent) list.add(site(url,()->request(url)));
                page.addView(list.view);
            }
            if ((marks==null || marks.length()==0) && recent.isEmpty()) {
                var lp=new LinearLayout.LayoutParams(-1,-2);
                lp.topMargin=dp(18);
                page.addView(card(R.drawable.ic_globe,ACCENT,"Введите адрес внизу",
                        (direct() ? "Профиль без сервера: сайты увидят адрес и часовой пояс этого телефона. Защиты движка те же. "
                                : "Сайты откроются через ваш сервер «"+library.serverName()+"»: они увидят только его адрес и его часовой пояс. ")+
                        "Избранное и недавние сайты появятся здесь.",pill("Проверка утечек",false,()->request(SELF))),lp);
            } else {
                var check=pill("Проверка утечек",false,()->request(SELF));
                var lp=new LinearLayout.LayoutParams(-1,-2);
                lp.topMargin=dp(26);
                page.addView(check,lp);
            }
        }
    }
    private TextView heading(String s) {
        var t=text(s,22,LABEL);
        t.setTypeface(BOLD);
        t.setPadding(dp(4),dp(24),0,dp(10));
        return t;
    }
    private View card(int iconRes,int tint,String title,String message,Button... buttons) {
        var c=stack();
        c.setBackground(rounded(CARD,dp(20)));
        c.setPadding(dp(18),dp(18),dp(18),dp(18));
        var head=row();
        var i=icon(iconRes,tint,28);
        ((LinearLayout.LayoutParams)i.getLayoutParams()).rightMargin=dp(10);
        head.addView(i);
        var t=strong(title,18,LABEL);
        flex(head,t);
        c.addView(head);
        var m=text(message,15,SECONDARY);
        m.setPadding(0,dp(10),0,dp(6));
        m.setLineSpacing(dp(2),1);
        c.addView(m);
        for (var b:buttons) {
            var lp=new LinearLayout.LayoutParams(-1,-2);
            lp.topMargin=dp(10);
            c.addView(b,lp);
        }
        return c;
    }
    private View favourite(String url) {
        var box=stack();
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(dp(2),dp(6),dp(2),dp(10));
        box.addView(tile(host(url),60));
        var name=text(shortAddress(url),12,LABEL);
        name.setMaxLines(1);
        name.setEllipsize(TextUtils.TruncateAt.END);
        name.setGravity(Gravity.CENTER);
        name.setPadding(0,dp(6),0,0);
        box.addView(name,new LinearLayout.LayoutParams(-1,-2));
        box.setBackground(ripple(false));
        box.setOnClickListener(v->request(url));
        box.setOnLongClickListener(v->{
            ask("Убрать из избранного?",shortAddress(url),"Убрать",()->{unmark(url);refresh();});
            return true;
        });
        return box;
    }
    /** A site in a list: its tile, the site's name and the page under it. */
    private View site(String url,Runnable open) {
        var r=row();
        r.setPadding(dp(14),dp(9),dp(14),dp(9));
        var t=tile(host(url),34);
        ((LinearLayout.LayoutParams)t.getLayoutParams()).rightMargin=dp(12);
        r.addView(t);
        var texts=stack();
        var name=text(shortAddress(url),16,LABEL);
        name.setMaxLines(1);
        name.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(name);
        String path=url;
        try { var u=java.net.URI.create(url); path=(u.getRawPath()==null ? "" : u.getRawPath())+(u.getRawQuery()==null ? "" : "?"+u.getRawQuery()); }
        catch (Exception ignored) {}
        if (path.length()>1) {
            var p=text(Uri.decode(path),13,SECONDARY);
            p.setMaxLines(1);
            p.setEllipsize(TextUtils.TruncateAt.END);
            texts.addView(p);
        }
        flex(r,texts);
        r.setForeground(ripple(false));
        r.setOnClickListener(v->open.run());
        return r;
    }
    /** The latest pages of this profile's history, one per address. */
    private List<String> recent(int count) {
        var out=new ArrayList<String>();
        var list=library.current().optJSONArray("history");
        for (int i=list==null ? -1 : list.length()-1;i>=0 && out.size()<count;i--) {
            String url=list.optString(i);
            if (allowed(url) && !out.contains(url)) out.add(url);
        }
        return out;
    }
    static String host(String url) {
        try {
            String h=java.net.URI.create(url).getHost();
            return h==null ? "" : java.net.IDN.toUnicode(h);
        } catch (Exception invalid) { return ""; }
    }
    /** What the bar shows when it is not being edited: the site's name, as on the iPhone. */
    static String shortAddress(String url) {
        if (url.isEmpty()) return "";
        if (url.equals(SELF)) return "Проверка утечек";
        String h=host(url);
        if (h.isEmpty()) return url;
        return h.startsWith("www.") ? h.substring(4) : h;
    }
    private String tabTitle(Tab t) {
        if (!t.title.isEmpty()) return t.title;
        if (t.url.isEmpty()) return "Начальная страница";
        return shortAddress(t.address());
    }
    /** The flag of the country sites take the exit for (most location services agree on it). */
    String flag() { return state.region()==null ? "" : flagOf(state.region().country()); }
    static String flagOf(String country) {
        if (country==null || !country.matches("[A-Z]{2}")) return "";
        return new String(Character.toChars(0x1F1E6+country.charAt(0)-'A'))+new String(Character.toChars(0x1F1E6+country.charAt(1)-'A'));
    }
    static String countryName(String country) {
        if (country==null || !country.matches("[A-Z]{2}")) return "";
        return new Locale("",country).getDisplayCountry(new Locale("ru"));
    }
    /** The door a subscription is fetched through, or null while no exit is proven. */
    Core.Door door() { return route==null ? null : route.door(); }
    /** The door a subscription may take without asking: a server's proven exit; never «Напрямую»'s own way. */
    Core.Door serverDoor() { return route==null || route.direct() ? null : route.door(); }
    /** The flag of the country the exit's time zone belongs to. */
    static String flag(String zone) {
        try {
            if (zone==null) return "";
            String r=android.icu.util.TimeZone.getRegion(zone);
            if (r==null || !r.matches("[A-Z]{2}")) return "";
            return new String(Character.toChars(0x1F1E6+r.charAt(0)-'A'))+new String(Character.toChars(0x1F1E6+r.charAt(1)-'A'));
        } catch (Exception unknown) { return ""; }
    }
    static String country(String zone) {
        try {
            String r=android.icu.util.TimeZone.getRegion(zone);
            if (r!=null && r.matches("[A-Z]{2}")) return new Locale("",r).getDisplayCountry(new Locale("ru"));
        } catch (Exception unknown) {}
        return zone==null ? "" : zone;
    }
    private void showAddress() {
        if (bar==null || bar.hasFocus() || active==null) return;
        bar.setText(shortAddress(active.address()));
    }
    private void editing(boolean focused) {
        cancelEdit.setVisibility(focused ? View.VISIBLE : View.GONE);
        if (focused) collapse(false);
        place();
        if (focused && active!=null) {
            bar.setText(active.address());
            bar.post(bar::selectAll);
        } else showAddress();
        nav();
    }
    private void leaveBar() {
        root.requestFocus();
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(bar.getWindowToken(),0);
        showAddress();
    }
    private void reload() {
        if (active.session==null || !ready()) { if (!active.url.isEmpty()) request(active.url); return; }
        if (loading) { stopped=true; active.session.stop(); }
        else active.session.reload();
    }
    private void forward() { if (active.session!=null && ready()) active.session.goForward(); }
    boolean ready() { return state.ready() && shield && !leaving; }
    boolean direct() { return route!=null && route.direct(); }
    void update(Route.State next) {
        if (leaving || isDestroyed()) return;
        state=next;
        if (!state.ready()) {
            if (active!=null && active.session!=null && !active.url.isEmpty()) active.pending=true;
            files.cancel();
            progress.setVisibility(View.INVISIBLE);
            loading=false;
        } else if (!shield && !starting) {
            starting=true;
            try {
                if (runtime==null) runtime=RuntimeConfig.start(this,library.partition(),route.gate.port(),state.zone());
                runtime.getWebExtensionController().ensureBuiltIn("resource://android/assets/shield/","shield@ipsurf.app")
                        .accept(extension->{starting=false;shield=true;if (!isDestroyed() && !leaving) display();},
                                failed->{starting=false;problem="Щит не загружен: страницы закрыты";refresh();});
            } catch (Exception failed) { starting=false;problem="Настройки Gecko недоступны: страницы закрыты";refresh();return; }
        }
        display();
        if (state.ready() && route!=null) {
            setup.proven(route.door());
            if (!direct()) update.proven(route.door());
            var region=state.region();
            var server=library.server();
            if (region!=null && server!=null && !region.country().equals(server.optString("country"))) {
                Library.put(server,"country",region.country());
                library.save();
            }
        }
        if (state.proposal()!=null && !state.proposal().equals(prompted)) {
            prompted=state.proposal();
            connection();
        }
    }
    private void connection() {
        if (route==null) { setup.profiles();return; }
        String proposed=state.proposal();
        if (proposed!=null) {
            String old=route.profile.exit();
            ask(old.isEmpty()?"Подтвердите выход":"Адрес выхода изменился",
                    "Сайты увидят "+proposed+(old.isEmpty()?"":" вместо "+old)+". Страницы закрыты. Проверьте адрес у владельца сервера.",
                    "Принять новый адрес",()->{
                if (!proposed.equals(state.proposal())) return;
                library.settle(library.serverId(),new Profile(proposed,route.profile.links()).key(library.serverName()));
                switched();
            });
        } else if (!ready()) route.restart();
        else {
            var sheet=new Sheet("Соединение");
            if (direct()) {
                sheet.value(R.drawable.ic_shield_line,"Сайты видят","ваш адрес",null);
                sheet.value(R.drawable.ic_clock,"Часовой пояс",state.zone(),null);
                sheet.line("Профиль «"+library.title()+"» без сервера: страницы идут обычным путём телефона. Защиты движка те же: "+
                        "WebRTC, QUIC и адреса локальной сети закрыты, DNS идёт только через ядро.");
                sheet.item(R.drawable.ic_server,"Профили",setup::profiles);
                sheet.item(R.drawable.ic_shield_line,"Проверка утечек",()->request(SELF));
                sheet.show();
                return;
            }
            var region=state.region();
            sheet.value(R.drawable.ic_shield_line,"Сайты видят",route.profile.exit(),null);
            if (region!=null) {
                sheet.value(R.drawable.ic_globe,"Страна",flagOf(region.country())+"  "+countryName(region.country())+
                        " · "+region.votes()+" из "+region.total(),null);
                if (!region.google().isEmpty()) sheet.value(R.drawable.ic_globe,"Google видит",
                        flagOf(region.google())+"  "+countryName(region.google()),null);
            }
            sheet.value(R.drawable.ic_clock,"Часовой пояс",state.zone(),null);
            sheet.value(R.drawable.ic_server,"Сервер",library.serverName(),()->setup.chooseServer(library.id()));
            sheet.line(state.text()+". Страницы идут только через ваш сервер; без него они не открываются. Страну "+
                    "называют геобазы, которыми пользуются сайты (ipinfo, ipwho.is, MaxMind, IP2Location, Cloudflare, Apple, "+
                    "Google): флаг — то, что говорит большинство."+(region!=null && !region.google().isEmpty() ?
                    " Google определяет адрес по своей базе и может показать язык и регион другой страны." : ""));
            sheet.item(R.drawable.ic_reload,"Проверить снова",route::restart);
            sheet.item(R.drawable.ic_shield_line,"Проверка утечек",()->request(SELF));
            sheet.show();
        }
    }
    /** A new access to this profile's server did not reach its exit: the saved one is back in use. */
    void trialFailed(Profile tried) {
        if (leaving || isDestroyed()) return;
        ask("Новый ключ не подключился","За 40 секунд через новый ключ к "+tried.host()+" выход не проверился. "+
                "«"+library.title()+"» работает с прежним доступом. Если сервер переустановлен и прежний ключ "+
                "больше не действует, замените его всё равно.","Заменить всё равно",()->{
            try { library.replace(library.id(),tried,null); switched(); }
            catch (Exception failure) { note("Не удалось сохранить сервер"); }
        });
    }
    void switched() {
        if (leaving) return;
        leaving=true;
        if (route!=null) route.close();
        files.cancel();
        closeSessions();
        var messenger=new Messenger(new Handler(Looper.getMainLooper(),m->{
            Runnable quit=()->android.os.Process.killProcess(android.os.Process.myPid());
            if (runtime==null) quit.run();
            else {
                runtime.setDelegate(quit::run);
                runtime.shutdown();
                ui.postDelayed(quit,4000);
            }
            return true;
        }));
        startActivity(new Intent(this,SwitchProfile.class).putExtra("source",messenger));
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (setup!=null) setup.save(out);
    }
    /** A typed national domain (пример.рф) in the form the network uses (xn--…); other text as typed. */
    static String ascii(String url) {
        try {
            int start=url.indexOf("://")+3, end=start;
            if (start<3) return url;
            while (end<url.length() && "/?#".indexOf(url.charAt(end))<0) end++;
            String authority=url.substring(start,end);
            if (authority.chars().allMatch(c->c<128) || authority.contains("@")) return url;
            int colon=authority.lastIndexOf(':');
            boolean port=colon>0 && authority.substring(colon+1).matches("[0-9]{1,5}");
            String host=port?authority.substring(0,colon):authority;
            return url.substring(0,start)+java.net.IDN.toASCII(host)+(port?authority.substring(colon):"")+url.substring(end);
        } catch (Exception invalid) { return url; }
    }
    static boolean allowed(String url) {
        try {
            var uri=java.net.URI.create(url);
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost()!=null && uri.getRawUserInfo()==null
                    && LocalGate.allowed(uri.getHost()+":"+(uri.getPort()<0?443:uri.getPort()));
        } catch (Exception invalid) { return false; }
    }
    private void request(String address) {
        String url=address.trim();
        root.requestFocus();
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(bar.getWindowToken(),0);
        showAddress();
        if (url.isEmpty()) return;
        if (url.startsWith("ipbrowser:") || url.startsWith("hy2:") || url.startsWith("vless:")) {
            setup.offer(url);return;
        }
        if (!url.equals(SELF)) {
            if (!url.contains("://")) {
                if (url.contains(" ") || !url.contains(".") && !url.contains(":") && !url.equals("localhost")
                        && !url.matches("[0-9]+")) {
                    String search=library.current()==null?"":library.current().optString("search");
                    url=("google".equals(search)?"https://www.google.com/search?q=":"https://duckduckgo.com/?q=")+Uri.encode(url);
                } else url="https://"+url;
            }
            url=ascii(url);
            if (secure(url)!=null) url=secure(url);
            if (!allowed(url)) { note("Адрес недоступен");return; }
        }
        active.url=url;
        active.title="";
        active.pending=true;
        problem=null;
        saveTabs();
        display();
    }
    private void display() {
        if (ready() && !active.url.isEmpty()) {
            if (active.session==null) active.session=session();
            if (web.getSession()!=active.session) {
                if (web.getSession()!=null) web.releaseSession();
                web.setSession(active.session);
            }
            if (active.pending) {
                active.pending=false;
                route.gate.beginBrowsing();
                String url=active.url;
                if (SELF.equals(url)) active.session.loadUri(TEST+"#zone="+Uri.encode(state.zone())+
                        "&exit="+Uri.encode(route.profile.exit())+"&profile="+library.id()+"&dnsGuard=1"+
                        // «Напрямую» has no server: the page tells the phone's own address and clock instead of comparing.
                        "&direct="+(direct()?"1":"0"));
                else if (allowed(url)) active.session.loadUri(url);
            }
        }
        refresh();
    }
    private GeckoSession session() {
        var s=unopened();
        s.open(runtime);
        return s;
    }
    private GeckoSession unopened() {
        var s=new GeckoSession(new GeckoSessionSettings.Builder().contextId(library.id()).build());
        s.setPromptDelegate(this);
        s.setNavigationDelegate(this);
        s.setProgressDelegate(this);
        s.setContentDelegate(this);
        s.setScrollDelegate(this);
        return s;
    }
    /** A window a site opens on a tap (window.open, target=_blank): GeckoView opens the session returned here as
     *  that window, so window.opener and postMessage between the two keep working (a sign-in popup hands its
     *  result back this way). It is a new tab of the same profile and the same gate. */
    @Override public GeckoResult<GeckoSession> onNewSession(GeckoSession s,String uri) {
        if (!ready() || s!=active.session || !allowed(uri)) return null;
        var tab=new Tab(uri);
        tab.pending=false; // GeckoView itself loads the address into it
        tab.session=unopened();
        tabs.add(tab);
        ui.post(()->select(tab)); // shown once GeckoView has opened it with its opener
        return GeckoResult.fromValue(tab.session);
    }
    private Tab find(GeckoSession session) {
        for (var t:tabs) if (t.session==session) return t;
        return null;
    }
    private void saveTabs() {
        if (leaving || library.current()==null) return;
        JSONArray list=new JSONArray();
        for (var t:tabs) list.put(t.url);
        Library.put(library.current(),"tabs",list);
        library.update("selected",tabs.indexOf(active));
    }
    private void select(Tab t) {
        if (!tabs.contains(t)) return;
        files.cancel();
        if (web.getSession()!=null) web.releaseSession();
        active=t;
        loading=false;
        problem=null;
        progress.setVisibility(View.INVISIBLE);
        root.requestFocus();
        showAddress();
        saveTabs();
        display();
    }
    private void newTab(String url) {
        if (library.current()==null) {setup.profiles();return;}
        var tab=new Tab(url);
        tabs.add(tab);
        select(tab);
    }
    private void close(Tab t) {
        if (t==null) return;
        if (t.session!=null) {
            if (web.getSession()==t.session) web.releaseSession();
            t.session.close();
        }
        if (t.thumb!=null) t.thumb.recycle();
        t.thumb=null;
        int i=tabs.indexOf(t);
        tabs.remove(t);
        if (tabs.isEmpty()) tabs.add(new Tab(""));
        select(active==t ? tabs.get(Math.min(i,tabs.size()-1)) : active);
    }
    /** The tabs as cards with the picture of each page, as on the iPhone. The page in front is photographed
     *  first; the others keep the picture they had when they were last in front. */
    private void listTabs() {
        if (leaving) return;
        boolean[] shown={false};
        Runnable open=()->{ if (!shown[0]) { shown[0]=true; showTabs(); } };
        if (snap(active,open)) ui.postDelayed(open,700);
    }
    /** A small picture of the tab in front for the tab cards, taken when its page has loaded and when the
     *  cards open. False when there is nothing to photograph (then {@code then} has already run). */
    private boolean snap(Tab front,Runnable then) {
        if (leaving || front!=active || front.session==null || web.getSession()!=front.session
                || web.getVisibility()!=View.VISIBLE || !ready()) { then.run(); return false; }
        try {
            web.capturePixels().accept(picture->{
                if (picture!=null && picture.getWidth()>0 && tabs.contains(front)) {
                    int w=Math.min(480,picture.getWidth());
                    var small=Bitmap.createScaledBitmap(picture,w,Math.round(picture.getHeight()*(float)w/picture.getWidth()),true);
                    if (small!=picture) picture.recycle();
                    if (front.thumb!=null) front.thumb.recycle();
                    front.thumb=small;
                } else if (picture!=null) picture.recycle();
                then.run();
            },failed->then.run());
        } catch (Exception failed) { then.run(); return false; }
        return true;
    }
    private void showTabs() {
        if (leaving || isFinishing() || isDestroyed()) return;
        var d=new Dialog(this,android.R.style.Theme_DeviceDefault_DayNight);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        var page=stack();
        page.setBackgroundColor(BG);
        page.setOnApplyWindowInsetsListener((v,i)->{
            v.setPadding(i.getSystemWindowInsetLeft(),i.getSystemWindowInsetTop(),
                    i.getSystemWindowInsetRight(),i.getSystemWindowInsetBottom());
            return i;
        });
        var head=row();
        head.setPadding(dp(14),dp(10),dp(14),dp(8));
        var add=tool(R.drawable.ic_plus,"Новая вкладка",()->{d.dismiss();newTab("");});
        add.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33808080),rounded(CAPSULE,dp(22)),null));
        head.addView(add,new LinearLayout.LayoutParams(dp(44),dp(44)));
        var title=strong("",17,LABEL);
        title.setGravity(Gravity.CENTER);
        title.setMaxLines(1);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setPadding(dp(8),0,dp(8),0);
        flex(head,title);
        head.addView(capsule("Готово",LABEL,CAPSULE,d::dismiss));
        page.addView(head);
        var scroll=new ScrollView(this);
        var grid=stack();
        grid.setPadding(dp(12),0,dp(12),dp(24));
        scroll.addView(grid);
        page.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        fillTabs(grid,d,title);
        d.setContentView(page);
        var w=d.getWindow();
        w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT);
        w.setBackgroundDrawable(new ColorDrawable(BG));
        w.setStatusBarColor(BG);
        w.setNavigationBarColor(BG);
        d.show();
    }
    private void fillTabs(LinearLayout grid,Dialog d,TextView title) {
        String f=ready() ? flag() : "";
        title.setText((f.isEmpty() ? "" : f+"  ")+library.title()+" · Вкладки: "+tabs.size());
        grid.removeAllViews();
        int columns=wide() ? (getResources().getConfiguration().screenWidthDp>=900 ? 4 : 3) : 2;
        int gap=dp(12);
        int width=(getResources().getDisplayMetrics().widthPixels-dp(24)-gap*(columns-1))/columns;
        LinearLayout line=null;
        for (int i=0;i<tabs.size();i++) {
            if (i%columns==0) {
                line=row();
                line.setGravity(Gravity.TOP);
                var lp=new LinearLayout.LayoutParams(-1,-2);
                lp.topMargin=gap;
                grid.addView(line,lp);
            }
            var lp=new LinearLayout.LayoutParams(width,-2);
            if (i%columns>0) lp.leftMargin=gap;
            line.addView(tabCard(tabs.get(i),width,d,grid,title),lp);
        }
    }
    private View tabCard(Tab tab,int width,Dialog d,LinearLayout grid,TextView title) {
        var card=stack();
        card.setBackground(rounded(CARD,dp(16)));
        card.setClipToOutline(true);
        var head=row();
        head.setPadding(dp(12),0,0,0);
        var name=strong(tabTitle(tab),14,LABEL);
        name.setMaxLines(1);
        name.setEllipsize(TextUtils.TruncateAt.END);
        flex(head,name);
        var x=new ImageButton(this);
        x.setImageResource(R.drawable.ic_close);
        x.setImageTintList(ColorStateList.valueOf(SECONDARY));
        x.setBackground(ripple(true));
        x.setContentDescription("Закрыть вкладку");
        x.setOnClickListener(v->{close(tab);fillTabs(grid,d,title);});
        head.addView(x,new LinearLayout.LayoutParams(dp(42),dp(42)));
        card.addView(head);
        var face=new FrameLayout(this);
        int height=Math.round(width*1.3f);
        if (tab.thumb!=null) {
            face.setBackgroundColor(Color.WHITE);
            var picture=new ImageView(this);
            picture.setImageBitmap(tab.thumb);
            picture.setScaleType(ImageView.ScaleType.MATRIX);
            var m=new Matrix();
            float s=(float)width/tab.thumb.getWidth();
            m.setScale(s,s);
            picture.setImageMatrix(m);
            face.addView(picture,new FrameLayout.LayoutParams(-1,-1));
        } else {
            face.setBackgroundColor(alpha(LABEL,0.04f));
            View mark;
            if (tab.url.isEmpty()) {
                var art=new ImageView(this);
                art.setImageResource(R.drawable.ipsurf_art);
                art.setBackground(rounded(Color.BLACK,dp(14)));
                art.setClipToOutline(true);
                mark=art;
            } else mark=tile(host(tab.address()),60);
            face.addView(mark,new FrameLayout.LayoutParams(dp(60),dp(60),Gravity.CENTER));
        }
        card.addView(face,new LinearLayout.LayoutParams(-1,height));
        if (tab==active) {
            var ring=new GradientDrawable();
            ring.setCornerRadius(dp(16));
            ring.setStroke(dp(3),ACCENT);
            ring.setColor(Color.TRANSPARENT);
            card.setForeground(ring);
        } else card.setForeground(ripple(false));
        card.setContentDescription(tabTitle(tab));
        card.setOnClickListener(v->{d.dismiss();select(tab);});
        return card;
    }
    private void addItem(String key,String url) {
        if (!allowed(url) || leaving) return;
        var list=library.current().optJSONArray(key);
        for (int i=0;i<list.length();i++) if (url.equals(list.optString(i))) {list.remove(i);break;}
        if (key.equals("history") && list.length()>=300) list.remove(0);
        list.put(url);
        library.save();
    }
    private boolean marked(String url) {
        var list=library.current().optJSONArray("marks");
        for (int i=0;list!=null && i<list.length();i++) if (url.equals(list.optString(i))) return true;
        return false;
    }
    private void unmark(String url) {
        var list=library.current().optJSONArray("marks");
        for (int i=list.length()-1;i>=0;i--) if (url.equals(list.optString(i))) list.remove(i);
        library.save();
    }
    private void libraryList(String key,String title) {
        var sheet=new Sheet(title);
        var list=library.current().optJSONArray(key);
        if (list.length()==0) sheet.line("Здесь пока пусто");
        for (int i=list.length()-1;i>=0;i--) {
            String url=list.optString(i);
            sheet.group().add(site(url,()->{sheet.dialog.dismiss();request(url);}));
        }
        if (list.length()>0) {
            sheet.end();
            sheet.danger("Очистить",()->ask("Очистить список?",title+" · "+library.title(),
                    "Очистить",()->{library.update(key,new JSONArray());refresh();}));
        }
        sheet.show();
    }
    private void menu() {
        var sheet=new Sheet(library.current()==null ? "IPSurf" : library.title());
        if (library.current()!=null) {
            if (!active.url.isEmpty() && active.session!=null && ready()) {
                sheet.item(R.drawable.ic_reload,"Обновить",()->active.session.reload());
                sheet.item(R.drawable.ic_search,"Найти на странице",()->edit("Найти на странице","",s->
                        active.session.getFinder().find(s,GeckoSession.FINDER_FIND_FORWARD)));
                if (allowed(active.url)) {
                    String url=active.url;
                    if (marked(url)) sheet.item(R.drawable.ic_star,"Убрать из избранного",()->{unmark(url);note("Убрано из избранного");});
                    else sheet.item(R.drawable.ic_star,"В избранное",()->{addItem("marks",url);note("Добавлено в избранное");});
                }
                sheet.item(R.drawable.ic_home,"Начальная страница",()->{var old=active;newTab("");close(old);});
                sheet.end();
            }
            sheet.item(R.drawable.ic_plus,"Новая вкладка",()->newTab(""));
            sheet.item(R.drawable.ic_star,"Избранное",()->libraryList("marks","Избранное"));
            sheet.item(R.drawable.ic_clock,"История",()->libraryList("history","История"));
            sheet.item(R.drawable.ic_shield_line,"Проверка утечек",()->request(SELF));
            sheet.end();
            sheet.item(R.drawable.ic_settings,"Настройки",this::settings);
        }
        sheet.item(R.drawable.ic_server,"Профили и серверы",setup::profiles);
        sheet.show();
    }
    /** Four short parts, the same on iPhone, Mac and Android: the profile (its server and connection), search,
     *  servers and subscriptions, privacy; the version last. Nothing else to switch. */
    private void settings() {
        var options=new Sheet("Настройки");
        options.header("Профиль «"+library.title()+"»");
        if (!library.direct(library.id())) options.value(R.drawable.ic_server,"Сервер",library.serverName(),()->setup.chooseServer(library.id()));
        String seen=!ready() ? "проверяется" : direct() ? "ваш адрес" : (flag().isEmpty() ? "" : flag()+"  ")+route.profile.exit();
        options.value(R.drawable.ic_shield_line,"Сайты видят",seen,this::connection);
        options.value(R.drawable.ic_devices,"Профили",String.valueOf(library.all().length()),setup::profiles);
        options.header("Поиск");
        boolean google="google".equals(library.current().optString("search"));
        options.choice("DuckDuckGo",null,!google,()->library.update("search","duck"));
        options.choice("Google",null,google,()->library.update("search","google"));
        options.header("Серверы");
        options.item(R.drawable.ic_server,"Серверы и подписки",setup::catalog);
        options.header("Приватность");
        options.item(R.drawable.ic_shield_line,"Проверка утечек",()->request(SELF));
        options.danger("Очистить данные сайтов",()->ask("Очистить данные сайтов?",
                "Вы выйдете из аккаунтов профиля «"+library.title()+"».","Очистить",()->{library.clearWeb();switched();}));
        options.header("Приложение");
        options.value(R.drawable.ic_reload,"Обновление",update.summary(),update::checkNow);
        options.line("IPSurf "+version()+" · GeckoView. Поиск отправляется только по нажатию, через сервер профиля. "+
                "Камера нужна только для QR-кода.");
        options.show();
    }

    @Override public GeckoResult<PromptResponse> onAuthPrompt(GeckoSession s,AuthPrompt prompt) {
        int f=prompt.authOptions.flags;
        var account=route.gate.account;
        boolean proxy=(f & AuthPrompt.AuthOptions.Flags.PROXY)!=0 &&
                (f & (AuthPrompt.AuthOptions.Flags.HOST|AuthPrompt.AuthOptions.Flags.PREVIOUS_FAILED))==0;
        return GeckoResult.fromValue(proxy && ready() && find(s)!=null ?
                prompt.confirm(account.user(),account.password()):prompt.dismiss());
    }
    @Override public GeckoResult<PromptResponse> onFilePrompt(GeckoSession s,FilePrompt prompt) {
        return s==active.session ? files.pick(prompt):GeckoResult.fromValue(prompt.dismiss());
    }
    @Override public void onExternalResponse(GeckoSession s,WebResponse r) {
        // An attachment is not a document navigation. Restoring its URL
        // otherwise prompts to download it again on every profile switch.
        var tab=find(s);
        if (tab!=null && !leaving) {
            tab.url=tab.document;
            tab.pending=false;
            saveTabs();
            if (tab==active) refresh();
        }
        if (s==active.session && ready()) files.save(r);
        else if (r.body!=null) try { r.body.close(); } catch (Exception ignored) {}
    }
    @Override protected void onActivityResult(int code,int status,Intent data) {
        super.onActivityResult(code,status,data);
        if (!setup.result(code,status,data)) files.result(code,status,data);
    }

    @Override public GeckoResult<AllowOrDeny> onLoadRequest(GeckoSession s,LoadRequest r) {
        if (!ready() || find(s)==null) return GeckoResult.fromValue(AllowOrDeny.DENY);
        if (allowed(r.uri) || r.isDirectNavigation && r.uri.startsWith(TEST+"#")) {
            if (r.target!=TARGET_WINDOW_NEW) return GeckoResult.fromValue(AllowOrDeny.ALLOW);
            // A site's own window on a tap goes on to onNewSession: the tab it gets stays the site's window.
            return GeckoResult.fromValue(r.hasUserGesture && s==active.session && allowed(r.uri)
                    ? AllowOrDeny.ALLOW : AllowOrDeny.DENY);
        }
        // A web address never leaves IPSurf: http:// opens as https:// here (the gate carries only
        // TLS), a private or local one is refused. Only other schemes may go to another app.
        String secure=secure(r.uri);
        long now=SystemClock.elapsedRealtime();
        if (secure!=null && (!secure.equals(upgraded) || now-upgradedAt>10000)) {
            upgraded=secure;
            upgradedAt=now;
            if (r.target!=TARGET_WINDOW_NEW) ui.post(()->{ if (find(s)!=null) s.loadUri(secure); });
            else if (r.hasUserGesture && s==active.session) ui.post(()->newTab(secure));
        } else if (secure!=null) {
            if (s==active.session) note("Сайт не открывается по HTTPS"); // it sends https back to http
        } else if (s==active.session && r.hasUserGesture) {
            if (web(r.uri)) note("Адрес недоступен");
            else external(r.uri);
        }
        return GeckoResult.fromValue(AllowOrDeny.DENY);
    }
    /** https:// for an http:// address of a public site, else null. */
    static String secure(String url) {
        try {
            var uri=java.net.URI.create(url);
            if (!"http".equalsIgnoreCase(uri.getScheme()) || uri.getHost()==null || uri.getRawUserInfo()!=null) return null;
            String https="https://"+uri.getHost()+(uri.getPort()<0||uri.getPort()==80?"":":"+uri.getPort())
                    +(uri.getRawPath()==null?"":uri.getRawPath())
                    +(uri.getRawQuery()==null?"":"?"+uri.getRawQuery())
                    +(uri.getRawFragment()==null?"":"#"+uri.getRawFragment());
            return allowed(https)?https:null;
        } catch (Exception invalid) { return null; }
    }
    static boolean web(String url) {
        String scheme=Uri.parse(url).getScheme();
        return scheme!=null && Set.of("http","https","ws","wss","ftp").contains(scheme.toLowerCase(Locale.ROOT));
    }
    private void external(String uri) {
        try {
            Uri destination=Uri.parse(uri);
            if ("intent".equals(destination.getScheme()))
                destination=Intent.parseUri(uri,Intent.URI_INTENT_SCHEME).getData();
            if (destination==null || destination.getScheme()==null ||
                    web(destination.toString()) ||
                    Set.of("javascript","chrome","about","blob","file","data","content","resource","intent","ipbrowser",
                            "hy2","vless","android-app").contains(destination.getScheme().toLowerCase(Locale.ROOT))) return;
            Intent open=new Intent(Intent.ACTION_VIEW,destination).addCategory(Intent.CATEGORY_BROWSABLE);
            ask("Открыть в другом приложении?",destination.getScheme()+" · приложение получит ссылку и может выйти в сеть без IPSurf.",
                    "Открыть",()->{ try { startActivity(open); } catch (Exception failed) {note("Нет приложения для ссылки");} });
        } catch (Exception ignored) { note("Ссылка недоступна"); }
    }
    @Override public void onLocationChange(GeckoSession s,String url,
            List<GeckoSession.PermissionDelegate.ContentPermission> permissions,Boolean gesture) {
        var t=find(s);
        if (t==null || !ready() || url==null || !(allowed(url)||url.startsWith(TEST+"#"))) return;
        t.document=t.url=url.startsWith(TEST)?SELF:url;
        if (t==active) showAddress();
        saveTabs();
    }
    @Override public void onCanGoBack(GeckoSession s,boolean can) { var t=find(s);if (t!=null)t.back=can;if (t==active) nav(); }
    @Override public void onCanGoForward(GeckoSession s,boolean can) { var t=find(s);if (t!=null)t.forward=can;if (t==active) nav(); }
    @Override public void onTitleChange(GeckoSession s,String title) {
        var t=find(s);
        if (t!=null) t.title=title==null ? "" : title.trim();
    }
    @Override public void onPageStart(GeckoSession s,String url) {
        if (s!=active.session || !ready()) return;
        loading=true;
        stopped=false;
        scrollAnchor=scrollLast=0;
        collapse(false);
        if (problem!=null) { problem=null; refresh(); } else nav();
    }
    @Override public void onProgressChange(GeckoSession s,int percent) {
        if (s==active.session && ready()) {
            progress.setVisibility(percent<100?View.VISIBLE:View.INVISIBLE);
            progress.setProgress(percent);
        }
    }
    @Override public void onPageStop(GeckoSession s,boolean ok) {
        var t=find(s);
        if (t==null || !ready()) return;
        if (ok) addItem("history",t.document);
        else if (!t.pending && !t.document.isEmpty() && !t.url.equals(t.document)) {
            t.url=t.document;
            saveTabs();
        }
        if (t==active) {
            loading=false;
            progress.setVisibility(View.INVISIBLE);
            problem=ok || stopped ? null : "Страница не загрузилась · "+state.text();
            stopped=false;
            refresh();
            if (ok) ui.postDelayed(()->snap(t,()->{}),900);
            sampledAt=0;
            ui.postDelayed(this::sampleBand,600);
        }
    }
    @Override public void onFirstContentfulPaint(GeckoSession s) {
        if (active!=null && s==active.session) { sampledAt=0; ui.postDelayed(this::sampleBand,150); }
    }
    @Override public void onCloseRequest(GeckoSession s) { close(find(s)); }
    @Override public void onCrash(GeckoSession s) {
        var t=find(s);
        if (t==null || leaving) return;
        if (t==active) web.releaseSession();
        t.session=null;
        t.pending=true;
        if (t==active) display();
    }
    private void back() {
        if (bar.hasFocus()) leaveBar();
        else if (active.back && active.session!=null && ready()) active.session.goBack();
        else if (!active.url.isEmpty() || tabs.size()>1) close(active);
        else moveTaskToBack(true);
    }
    @Override public void onBackPressed() { back(); }
    /** What this version brought, said once after an update (Android has no store page that tells it). */
    static final String[] WHATS_NEW={
        "Щит «Соединение» в адресной строке нажимается легче: место для пальца 44 dp вместо 26 dp.",
        "Обновления внутри приложения: новая версия приходит с ipsurf.org через сервер профиля (сайт не видит адрес "+
            "телефона), проверяется подписью IPSurf и сертификатом приложения; Меню → Настройки → Обновление.",
        "Серверы и подписки отдельно от профилей: «Добавить ключ или подписку» (https://…, Clash/Stash, Xray), "+
            "любой сервер для профиля, смена сервера на лету — с предупреждением, что сменятся адрес и страна.",
        "Профиль «Напрямую» есть всегда: свои вкладки и входы, сайты видят ваш адрес.",
        "Страна и флаг — по большинству служб, которыми пользуются сайты; что видит Google, сказано отдельно. "+
            "Нет согласия служб — страницы ждут, а не показывают часы телефона.",
        "Подписки сами обновляются только через сервер; своим путём телефона — только по вашему «Загрузить». "+
            "Обновление подписки сохраняет принятый адрес выхода.",
        "Полосы сверху и снизу прозрачные, нижняя панель уходит при прокрутке; «Меню» на месте при крупном шрифте.",
        "Вход на свой сервер — по паролю или SSH-ключу (Ed25519, ECDSA, RSA).",
    };
    private void whatsNew() {
        try {
            var info=getPackageManager().getPackageInfo(getPackageName(),0);
            var seen=getSharedPreferences("app",MODE_PRIVATE);
            String now=info.versionName, was=seen.getString("seen",null);
            seen.edit().putString("seen",now).apply();
            if (now.equals(was) || (was==null && info.lastUpdateTime<=info.firstInstallTime) || leaving || isDestroyed()) return;
            var sheet=new Sheet("IPSurf "+now);
            sheet.line("Приложение обновлено"+(was==null ? "" : " с "+was)+". Что нового:");
            for (String line:WHATS_NEW) sheet.line("•  "+line);
            sheet.line("Версия всегда видна внизу настроек (Меню → Настройки).");
            sheet.show();
        } catch (Exception unknown) { /* nothing to say */ }
    }
    private String version() {
        try { return getPackageManager().getPackageInfo(getPackageName(),0).versionName; }
        catch (Exception unknown) { return ""; }
    }
    @Override protected void onStop() {
        background=SystemClock.elapsedRealtime();
        if (route!=null) route.foreground(false,false);
        super.onStop();
    }
    @Override protected void onStart() {
        super.onStart();
        if (route!=null) route.foreground(true,background>0 && SystemClock.elapsedRealtime()-background>60000);
        background=0;
    }
    private void closeSessions() {
        if (web!=null && web.getSession()!=null) web.releaseSession();
        for (var tab:tabs) if (tab.session!=null) {tab.session.close();tab.session=null;}
    }
    @Override public void onDestroy() {
        if (route!=null) route.attach(null);
        if (files!=null) files.close();
        if (update!=null) update.close();
        if (setup!=null) setup.close();
        closeSessions();
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    private static WindowInsets consumed(WindowInsets i) { return i.consumeSystemWindowInsets(); }
}

package app.ipsurf.android;

import android.app.*;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.*;
import android.graphics.drawable.*;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.view.*;
import android.view.inputmethod.EditorInfo;
import android.widget.*;
import java.util.function.Consumer;

/** IPSurf's look on Android: the same app as IPSurf for iPhone - the phone's light or dark colours,
 *  one floating bar, grouped lists and sheets that rise from the bottom. Behaviour lives elsewhere. */
abstract class Panel extends Activity {
    // Per instance: a JVM unit test loads Browser for its address rules without Android fonts.
    final Typeface SEMIBOLD=Typeface.create(Typeface.DEFAULT,600,false), BOLD=Typeface.create(Typeface.DEFAULT,700,false);
    int BG,CARD,SHEET,SHEET_CARD,CHROME,CAPSULE,LABEL,SECONDARY,SEPARATOR,ACCENT,GREEN,ORANGE,RED;

    @Override protected void onCreate(Bundle saved) { super.onCreate(saved); palette(); }
    /** The colours of the phone's current light or dark setting (values / values-night). */
    void palette() {
        BG=getColor(R.color.bg); CARD=getColor(R.color.card); SHEET=getColor(R.color.sheet);
        SHEET_CARD=getColor(R.color.sheet_card); CHROME=getColor(R.color.chrome); CAPSULE=getColor(R.color.capsule);
        LABEL=getColor(R.color.label); SECONDARY=getColor(R.color.secondary); SEPARATOR=getColor(R.color.separator);
        ACCENT=getColor(R.color.accent); GREEN=getColor(R.color.green); ORANGE=getColor(R.color.orange); RED=getColor(R.color.red);
    }
    boolean night() {
        return (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)==Configuration.UI_MODE_NIGHT_YES;
    }
    /** Transparent status and navigation bars with the icon shade of the phone's light or dark setting. */
    void bars() {
        var w=getWindow();
        // Edge to edge: the page shows under both bars (the status bar's band takes its colour in Browser).
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(Color.TRANSPARENT);
        w.setNavigationBarContrastEnforced(false);
        w.setStatusBarContrastEnforced(false);
        w.getDecorView().setBackgroundColor(BG);
        int light=WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS|WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        if (android.os.Build.VERSION.SDK_INT>=30 && w.getInsetsController()!=null)
            w.getInsetsController().setSystemBarsAppearance(night()?0:light,light);
    }
    int dp(float value) { return Math.round(value*getResources().getDisplayMetrics().density); }
    boolean wide() { return getResources().getConfiguration().screenWidthDp>=600; }
    static int alpha(int color,float a) { return (Math.round(a*255)<<24)|(color&0xffffff); }
    LinearLayout stack() {
        LinearLayout l=new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }
    LinearLayout row() {
        LinearLayout l=new LinearLayout(this);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }
    static void flex(LinearLayout l,View child) { l.addView(child,new LinearLayout.LayoutParams(0,-2,1)); }
    View space(LinearLayout l) {
        var s=new View(this);
        l.addView(s,new LinearLayout.LayoutParams(0,1,1));
        return s;
    }
    GradientDrawable rounded(int color,float radius) {
        var shape=new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(radius);
        return shape;
    }
    Drawable ripple(boolean borderless) {
        var a=obtainStyledAttributes(new int[]{borderless ? android.R.attr.selectableItemBackgroundBorderless
                : android.R.attr.selectableItemBackground});
        var d=a.getDrawable(0);
        a.recycle();
        return d;
    }
    TextView text(String value,float size,int color) {
        var t=new TextView(this);
        t.setText(value);
        t.setTextSize(size);
        t.setTextColor(color);
        return t;
    }
    TextView strong(String value,float size,int color) {
        var t=text(value,size,color);
        t.setTypeface(SEMIBOLD);
        return t;
    }
    ImageView icon(int res,int tint,float size) {
        var i=new ImageView(this);
        i.setImageResource(res);
        if (tint!=0) i.setImageTintList(ColorStateList.valueOf(tint));
        i.setLayoutParams(new LinearLayout.LayoutParams(dp(size),dp(size)));
        return i;
    }
    /** An icon button of the bar: 44 dp to touch, tinted like the iPhone's. */
    ImageButton tool(int res,String description,Runnable action) {
        var b=new ImageButton(this);
        b.setImageResource(res);
        b.setImageTintList(ColorStateList.valueOf(ACCENT));
        b.setBackground(ripple(true));
        b.setScaleType(ImageView.ScaleType.CENTER);
        b.setContentDescription(description);
        b.setTooltipText(description);
        b.setOnClickListener(v->action.run());
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(46),dp(44)));
        return b;
    }
    /** The large buttons of a card: filled for the main action, tinted for the second. */
    Button pill(String label,boolean prominent,Runnable action) {
        Button b=new Button(this,null,0,0);
        b.setAllCaps(false);
        b.setText(label);
        b.setTextSize(17);
        b.setTypeface(SEMIBOLD);
        b.setGravity(Gravity.CENTER);
        b.setTextColor(prominent ? Color.WHITE : ACCENT);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33808080),
                rounded(prominent ? ACCENT : alpha(ACCENT,night() ? 0.22f : 0.12f),dp(14)),null));
        b.setMinHeight(dp(50));
        b.setMinimumHeight(dp(50));
        b.setPadding(dp(18),dp(6),dp(18),dp(6));
        b.setStateListAnimator(null);
        b.setOnClickListener(v->action.run());
        return b;
    }
    Button primary(String label,Runnable action) { return pill(label,true,action); }
    Button button(String label,Runnable action) { return pill(label,false,action); }
    /** The small round buttons of a header (Готово, Отмена, Установить). */
    Button capsule(String label,int textColor,int background,Runnable action) {
        Button b=new Button(this,null,0,0);
        b.setAllCaps(false);
        b.setText(label);
        b.setTextSize(16);
        b.setTypeface(SEMIBOLD);
        b.setGravity(Gravity.CENTER);
        b.setTextColor(textColor);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33808080),rounded(background,dp(20)),null));
        b.setMinHeight(dp(40));
        b.setMinimumHeight(dp(40));
        b.setMinWidth(dp(40));
        b.setMinimumWidth(dp(40));
        b.setPadding(dp(16),0,dp(16),0);
        b.setStateListAnimator(null);
        b.setOnClickListener(v->action.run());
        return b;
    }
    EditText input(String hint,boolean secret) {
        EditText field=new EditText(this);
        field.setHint(hint);
        field.setSingleLine();
        field.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS|
                (secret ? InputType.TYPE_TEXT_VARIATION_PASSWORD : InputType.TYPE_TEXT_VARIATION_NORMAL));
        field.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        field.setSaveEnabled(false);
        field.setTextSize(17);
        field.setTextColor(LABEL);
        field.setHintTextColor(SECONDARY);
        field.setBackground(null);
        field.setPadding(0,dp(8),0,dp(8));
        field.setMinHeight(dp(44));
        return field;
    }
    /** A square site tile with the site's first letter, as on the iPhone's start page. */
    TextView tile(String host,float size) {
        String name=host.startsWith("www.") ? host.substring(4) : host;
        var t=new TextView(this);
        t.setText(name.isEmpty() ? "·" : name.substring(0,name.offsetByCodePoints(0,1)).toUpperCase(java.util.Locale.ROOT));
        t.setTextColor(Color.WHITE);
        t.setTypeface(BOLD);
        t.setTextSize(size*0.42f);
        t.setGravity(Gravity.CENTER);
        float[] hsv={(name.hashCode()&0x7fffffff)%360,0.52f,night() ? 0.72f : 0.80f};
        t.setBackground(rounded(Color.HSVToColor(hsv),dp(size*0.24f)));
        t.setLayoutParams(new LinearLayout.LayoutParams(dp(size),dp(size)));
        return t;
    }
    void note(String message) { Toast.makeText(this,message,Toast.LENGTH_LONG).show(); }
    void ask(String title,String message,String action,Runnable accept) {
        if (isFinishing() || isDestroyed()) return;
        new AlertDialog.Builder(this).setTitle(title).setMessage(message)
                .setPositiveButton(action,(d,w)->accept.run()).setNegativeButton("Отмена",null).show();
    }

    /** Rows on one rounded card, separated by hairlines. */
    final class Group {
        final LinearLayout view=stack();
        Group(int color) {
            view.setBackground(rounded(color,dp(14)));
            view.setClipToOutline(true);
        }
        <T extends View> T add(T row) {
            if (view.getChildCount()>0) {
                View line=new View(Panel.this);
                line.setBackgroundColor(SEPARATOR);
                var lp=new LinearLayout.LayoutParams(-1,Math.max(1,dp(0.5f)));
                lp.leftMargin=dp(16);
                view.addView(line,lp);
            }
            view.addView(row,new LinearLayout.LayoutParams(-1,-2));
            return row;
        }
    }
    /** One row: an icon, a title, an optional value on the right, a chevron or a check. */
    LinearLayout item(int iconRes,int iconTint,String title,int titleColor,String value,int trailing,Runnable action) {
        var r=row();
        r.setMinimumHeight(dp(52));
        r.setPadding(dp(16),dp(10),dp(14),dp(10));
        if (iconRes!=0) {
            var i=icon(iconRes,iconTint,22);
            ((LinearLayout.LayoutParams)i.getLayoutParams()).rightMargin=dp(14);
            r.addView(i);
        }
        var t=text(title,17,titleColor);
        t.setMaxLines(3);
        flex(r,t);
        if (value!=null) {
            var v=text(value,16,SECONDARY);
            v.setMaxLines(1);
            v.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            v.setMaxWidth(dp(wide() ? 360 : 210));
            v.setPadding(dp(10),0,trailing!=0 ? dp(4) : 0,0);
            v.setTag("value");
            r.addView(v);
        }
        if (trailing!=0) r.addView(icon(trailing,trailing==R.drawable.ic_check ? ACCENT : SECONDARY,trailing==R.drawable.ic_check ? 22 : 18));
        if (action!=null) {
            r.setForeground(ripple(false));
            r.setOnClickListener(v->action.run());
        }
        return r;
    }

    /** A sheet that rises from the bottom (iPhone's grouped sheets): a header with its title and «Готово»,
     *  then cards of rows. A row's action closes the sheet first. */
    final class Sheet {
        final LinearLayout body=stack();
        final Dialog dialog;
        private final LinearLayout header;
        private final Button done;
        private Group group;
        Sheet(String title) {
            dialog=new Dialog(Panel.this);
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
            var frame=stack();
            var shape=new GradientDrawable();
            shape.setColor(SHEET);
            float r=dp(22);
            shape.setCornerRadii(new float[]{r,r,r,r,0,0,0,0});
            frame.setBackground(shape);
            var grabber=new View(Panel.this);
            grabber.setBackground(rounded(alpha(SECONDARY,0.5f),dp(3)));
            var gl=new LinearLayout.LayoutParams(dp(38),dp(5));
            gl.gravity=Gravity.CENTER_HORIZONTAL;
            gl.topMargin=dp(8);
            frame.addView(grabber,gl);
            header=row();
            header.setPadding(dp(20),dp(8),dp(14),dp(4));
            var heading=text(title,20,LABEL);
            heading.setTypeface(BOLD);
            heading.setMaxLines(2);
            heading.setEllipsize(TextUtils.TruncateAt.END);
            flex(header,heading);
            done=capsule("Готово",LABEL,CAPSULE,dialog::dismiss);
            header.addView(done);
            frame.addView(header);
            ScrollView scroll=new ScrollView(Panel.this) {
                @Override protected void onMeasure(int w,int h) {
                    int most=(int)(getResources().getDisplayMetrics().heightPixels*0.78f);
                    super.onMeasure(w,MeasureSpec.makeMeasureSpec(most,MeasureSpec.AT_MOST));
                }
            };
            body.setPadding(dp(16),dp(4),dp(16),dp(22));
            scroll.addView(body);
            frame.addView(scroll);
            dialog.setContentView(frame);
            Window w=dialog.getWindow();
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setGravity(Gravity.BOTTOM);
            int width=getResources().getDisplayMetrics().widthPixels;
            w.setLayout(wide() ? Math.min(dp(640),width) : ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setWindowAnimations(android.R.style.Animation_InputMethod);
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            w.setDimAmount(0.4f);
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
        void show() { dialog.show(); }
        Group group() {
            if (group==null) {
                group=new Group(SHEET_CARD);
                var lp=new LinearLayout.LayoutParams(-1,-2);
                lp.topMargin=dp(10);
                body.addView(group.view,lp);
            }
            return group;
        }
        /** The next rows start a new card. */
        void end() { group=null; }
        void header(String s) {
            end();
            var t=strong(s,15,SECONDARY);
            t.setPadding(dp(16),dp(16),dp(16),0);
            body.addView(t);
        }
        TextView line(String s) {
            end();
            var t=text(s,14,SECONDARY);
            t.setPadding(dp(16),dp(8),dp(16),dp(6));
            t.setLineSpacing(dp(2),1);
            body.addView(t);
            return t;
        }
        /** A free-standing view (a QR code, a picture) on its own. */
        void add(View v) {
            end();
            var lp=new LinearLayout.LayoutParams(-1,-2);
            lp.topMargin=dp(10);
            body.addView(v,lp);
        }
        EditText field(String hint,boolean secret) {
            EditText f=input(hint,secret);
            var r=row();
            r.setPadding(dp(16),dp(4),dp(16),dp(4));
            r.setMinimumHeight(dp(52));
            flex(r,f);
            group().add(r);
            return f;
        }
        /** «Адрес сервера   203.0.113.10»: the label on the left, the field on the right. */
        EditText field(String label,String hint,boolean secret) {
            EditText f=input(hint,secret);
            f.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
            var r=row();
            r.setPadding(dp(16),dp(4),dp(16),dp(4));
            r.setMinimumHeight(dp(52));
            var l=text(label,17,LABEL);
            l.setPadding(0,0,dp(12),0);
            r.addView(l);
            flex(r,f);
            r.setOnClickListener(v->f.requestFocus());
            group().add(r);
            return f;
        }
        /** A row that shows a value and opens something; returns the value's view to change it later. */
        TextView value(int iconRes,String title,String value,Runnable action) {
            var r=group().add(Panel.this.item(iconRes,ACCENT,title,LABEL,value,action==null ? 0 : R.drawable.ic_chevron,action));
            return (TextView)r.findViewWithTag("value");
        }
        /** An action in the accent colour, as iPhone lists draw buttons. A leading «✓  » marks the chosen one. */
        void action(String s,Runnable run) {
            boolean on=s.startsWith("✓  ");
            group().add(Panel.this.item(0,0,on ? s.substring(3) : s,ACCENT,null,on ? R.drawable.ic_check : 0,()->{dialog.dismiss();run.run();}));
        }
        /** A row with an icon that leads somewhere. */
        void item(int iconRes,String title,Runnable run) {
            group().add(Panel.this.item(iconRes,ACCENT,title,LABEL,null,0,()->{dialog.dismiss();run.run();}));
        }
        void danger(String s,Runnable run) {
            group().add(Panel.this.item(R.drawable.ic_trash,RED,s,RED,null,0,()->{dialog.dismiss();run.run();}));
        }
        /** Title and a line under it, the chosen one checked (profiles, search engines). */
        void choice(String title,String detail,boolean chosen,Runnable run) {
            var r=row();
            r.setMinimumHeight(dp(58));
            r.setPadding(dp(16),dp(9),dp(14),dp(9));
            var texts=stack();
            var t=text(title,17,LABEL);
            t.setMaxLines(1);
            t.setEllipsize(TextUtils.TruncateAt.END);
            texts.addView(t);
            if (detail!=null) {
                var d=text(detail,14,SECONDARY);
                d.setMaxLines(2);
                texts.addView(d);
            }
            flex(r,texts);
            if (chosen) r.addView(icon(R.drawable.ic_check,ACCENT,22));
            r.setForeground(ripple(false));
            r.setOnClickListener(v->{dialog.dismiss();run.run();});
            group().add(r);
        }
        /** «Отмена» on the left and the sheet's own action on the right (Установить, Добавить). The action
         *  closes the sheet itself when its input is good. */
        Button confirm(String label,Runnable run) {
            header.removeView(done);
            var cancel=capsule("Отмена",LABEL,CAPSULE,dialog::dismiss);
            header.addView(cancel,0);
            ((TextView)header.getChildAt(1)).setGravity(Gravity.CENTER);
            var act=capsule(label,Color.WHITE,ACCENT,run);
            header.addView(act);
            header.setPadding(dp(14),dp(8),dp(14),dp(4));
            return act;
        }
    }

    void edit(String title,String initial,Consumer<String> complete) {
        Sheet sheet=new Sheet(title);
        var field=sheet.field(title,false);
        field.setText(initial);
        field.selectAll();
        sheet.confirm("Готово",()->{
            String value=field.getText().toString().trim();
            if (value.isEmpty() || value.length()>80) return;
            sheet.dialog.dismiss();
            complete.accept(value);
        });
        field.setImeOptions(EditorInfo.IME_ACTION_DONE|EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        field.setOnEditorActionListener((v,a,e)->{
            String value=field.getText().toString().trim();
            if (value.isEmpty() || value.length()>80) return true;
            sheet.dialog.dismiss();
            complete.accept(value);
            return true;
        });
        sheet.dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE|
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        field.requestFocus();
        sheet.show();
    }
}

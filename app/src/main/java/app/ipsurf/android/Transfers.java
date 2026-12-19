package app.ipsurf.android;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.webkit.URLUtil;
import org.mozilla.geckoview.*;
import org.mozilla.geckoview.GeckoSession.PromptDelegate.*;
import java.util.concurrent.*;
import java.io.*;
import java.util.*;

final class Transfers {
    static final int PICK=81, SAVE=82;
    private final Browser b;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private WebResponse download;
    private FilePrompt prompt;
    private GeckoResult<PromptResponse> response;
    private final File cache;

    Transfers(Browser b) { this.b=b; cache=new File(b.getCacheDir(),"uploads"); }
    void close() {
        cancel();
        io.shutdownNow();
    }
    void cancel() {
        if (response!=null) {
            if (!prompt.isComplete()) response.complete(prompt.dismiss());
            response=null;
        }
        if (download!=null) discard(download);
        download=null;
    }
    private void discard(WebResponse r) {
        if (r.body!=null) io.execute(()->{try {r.body.close();} catch (IOException ignored) {}});
    }
    void save(WebResponse r) {
        if (download!=null || r.body==null || !b.ready()) { discard(r); return; }
        String type=r.headers.getOrDefault("Content-Type","application/octet-stream").split(";")[0];
        String name=URLUtil.guessFileName(r.uri,r.headers.get("Content-Disposition"),type);
        download=r;
        try {
            // The picker receives only a suggested filename. The existing Gecko
            // stream supplies every byte, including authenticated downloads.
            b.startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType(type).putExtra(Intent.EXTRA_LOCAL_ONLY,true).putExtra(Intent.EXTRA_TITLE,safeName(name)),SAVE);
        } catch (Exception failed) { cancel(); b.note("Не удалось выбрать место для файла"); }
    }
    GeckoResult<PromptResponse> pick(FilePrompt p) {
        if (response!=null || p.type == FilePrompt.Type.FOLDER || !b.ready()) return GeckoResult.fromValue(p.dismiss());
        prompt=p;
        response=new GeckoResult<>();
        var intent=new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE)
                .putExtra(Intent.EXTRA_LOCAL_ONLY,true).putExtra(Intent.EXTRA_ALLOW_MULTIPLE,p.type==FilePrompt.Type.MULTIPLE);
        try { b.startActivityForResult(intent,PICK); }
        catch (Exception failed) { cancel(); return GeckoResult.fromValue(null); }
        return response;
    }
    void result(int code,int status,Intent data) {
        if (status != Activity.RESULT_OK || data==null || !b.ready()) { cancel(); return; }
        if (code==SAVE && download!=null) {
            WebResponse r=download;
            download=null;
            Uri target=data.getData();
            io.execute(()->{
                try (var in=r.body; var out=b.getContentResolver().openOutputStream(content(target),"w")) {
                    copy(in,out);
                    out.flush();
                } catch (Exception failed) {
                    b.runOnUiThread(()->b.note("Загрузка прервалась. Файл может быть неполным.")); return;
                }
                b.runOnUiThread(()->b.note("Файл сохранён"));
            });
        } else if (code==PICK && response!=null) {
            var pending=response;
            var files=new ArrayList<Uri>();
            ClipData items=data.getClipData();
            if (items!=null) {
                for (int i=0;i<items.getItemCount();i++) files.add(items.getItemAt(i).getUri());
            } else files.add(data.getData());
            io.execute(()->{
                try {
                    Uri[] result=new Uri[files.size()];
                    for (int i=0;i<result.length;i++) result[i]=prepare(content(files.get(i)));
                    b.runOnUiThread(()->{
                        if (pending!=response) return;
                        if (!prompt.isComplete()) {
                            if (b.ready() && (prompt.type==FilePrompt.Type.MULTIPLE || result.length==1))
                                pending.complete(prompt.confirm(b,result));
                            else pending.complete(prompt.dismiss());
                        }
                        response=null;
                    });
                } catch (Exception | OutOfMemoryError failed) {
                    b.runOnUiThread(()->{ if (pending==response) { cancel(); b.note("Не удалось подготовить файл. Отправка отменена."); } });
                }
            });
        }
    }
    private static Uri content(Uri u) throws IOException {
        if (u==null || !"content".equals(u.getScheme())) throw new IOException();
        return u;
    }
    static String safeName(String name) {
        String clean=name.replaceAll("[/\\\\\\p{Cntrl}\\p{Cf}]","_").trim();
        return clean.isEmpty() || clean.startsWith(".") || clean.length()>160 ? "file" : clean;
    }
    static void copy(InputStream input,OutputStream output) throws IOException {
        byte[] bytes=new byte[32768];
        for (int n; (n=input.read(bytes))!=-1;) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
            output.write(bytes,0,n);
        }
    }
    private Uri prepare(Uri uri) throws Exception {
        var resolver=b.getContentResolver();
        String type=resolver.getType(uri);
        String name="file";
        try (var cursor=resolver.query(uri,new String[]{OpenableColumns.DISPLAY_NAME},null,null,null)) {
            if (cursor!=null && cursor.moveToFirst() && !cursor.isNull(0)) name=safeName(cursor.getString(0));
        }
        File folder=new File(cache,UUID.randomUUID().toString());
        if (!folder.mkdirs()) throw new IOException();
        File raw=new File(folder,".source");
        try {
            try (var in=resolver.openInputStream(uri);var out=new FileOutputStream(raw)) { copy(in,out); }
            var info=new BitmapFactory.Options();
            info.inJustDecodeBounds=true;
            BitmapFactory.decodeFile(raw.getPath(),info);
            if (info.outMimeType!=null || type!=null && type.startsWith("image/") ||
                    name.toLowerCase(Locale.ROOT).matches(".*\\.(jpe?g|jfif|png|heic|heif|avif|gif|webp|tiff?|dng|bmp|svg)")) {
                File clean=cleanImage(raw,folder);
                return Uri.fromFile(clean);
            }
            File target=new File(folder,name);
            if (!raw.renameTo(target)) throw new IOException();
            return Uri.fromFile(target);
        } finally { java.nio.file.Files.deleteIfExists(raw.toPath()); }
    }
    static File cleanImage(File source, File folder) throws Exception {
        Bitmap pixels=ImageDecoder.decodeBitmap(ImageDecoder.createSource(source),(decoder,info,src)->{
            if (info.isAnimated()) throw new IllegalArgumentException();
            decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
            int w=info.getSize().getWidth(), h=info.getSize().getHeight();
            if ((long)w*h>16000000) decoder.setTargetSampleSize((int)Math.ceil(Math.sqrt((double)w*h/16000000)));
        });
        boolean png=pixels.hasAlpha();
        File out=new File(folder,png ? "image.png":"image.jpg");
        try (var stream=new FileOutputStream(out)) {
            if (!pixels.compress(png ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG,94,stream))
                throw new IOException();
        } finally { pixels.recycle(); }
        return out;
    }
}

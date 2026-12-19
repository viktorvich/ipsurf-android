package app.ipsurf.uploadtest;

import android.app.*;
import android.graphics.*;
import android.media.ExifInterface;
import android.os.Bundle;
import java.io.*;
import java.nio.file.Files;

// Runs against the installed release. Never ship this test package or sign it
// with the production key. It uses only an image created in its own test folder.
public final class UploadTest extends Instrumentation {
    @Override public void onCreate(Bundle args) { start(); }
    @Override public void onStart() {
        Bundle result = new Bundle();
        int code = Activity.RESULT_CANCELED;
        try {
            File dir = Files.createTempDirectory(getTargetContext().getCacheDir().toPath(),"upload-test").toFile();
            File source = new File(dir,"sample.jpg");
            Bitmap bmp = Bitmap.createBitmap(32,16,Bitmap.Config.ARGB_8888);
            bmp.eraseColor(Color.BLUE);
            try (var stream = new FileOutputStream(source)) {
                if (!bmp.compress(Bitmap.CompressFormat.JPEG,90,stream)) throw new IOException();
            }
            var before = new ExifInterface(source);
            String[] tags={ExifInterface.TAG_MAKE,ExifInterface.TAG_DATETIME,
                    ExifInterface.TAG_GPS_LATITUDE,ExifInterface.TAG_GPS_LATITUDE_REF};
            before.setAttribute(tags[0],"synthetic");
            before.setAttribute(tags[1],"2001:02:03 04:05:06");
            before.setAttribute(tags[2],"1/1,2/1,3/1");
            before.setAttribute(tags[3],"N");
            before.setAttribute(ExifInterface.TAG_ORIENTATION,"6");
            before.saveAttributes();
            var control = new ExifInterface(source);
            for (String tag:tags) if (control.getAttribute(tag)==null) throw new AssertionError("control "+tag);
            var target = getTargetContext().getClassLoader().loadClass("app.ipsurf.android.Transfers")
                    .getDeclaredMethod("cleanImage",File.class,File.class);
            target.setAccessible(true);
            File clean = (File)target.invoke(null,source,dir);
            var after = new ExifInterface(clean);
            for (String tag:tags) if (after.getAttribute(tag)!=null) throw new AssertionError("retained "+tag);
            Bitmap decoded = BitmapFactory.decodeFile(clean.getPath());
            if (decoded.getWidth()!=16 || decoded.getHeight()!=32) throw new AssertionError("orientation");
            Files.delete(clean.toPath());
            Files.delete(source.toPath());
            Files.delete(dir.toPath());
            result.putString("result","PASS synthetic JPEG 32x16 -> 16x32, EXIF camera, date and GPS present -> absent");
            code=Activity.RESULT_OK;
        } catch (Throwable t) { result.putString("failure",t.getClass().getName()); }
        finish(code,result);
    }
}

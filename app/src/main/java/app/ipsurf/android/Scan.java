package app.ipsurf.android;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.hardware.Camera;
import android.os.Bundle;
import android.view.*;
import android.widget.*;
import com.google.zxing.*;
import com.google.zxing.qrcode.QRCodeReader;
import com.google.zxing.common.HybridBinarizer;

// One-shot, local QR decoding. The camera never belongs to Gecko.
@SuppressWarnings("deprecation")
public final class Scan extends Activity implements SurfaceHolder.Callback {
    private Camera camera;
    private SurfaceHolder surface;
    private boolean resumed;

    @Override public void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        var view = new SurfaceView(this);
        view.getHolder().addCallback(this);
        setContentView(view);
        var hint = new TextView(this);
        hint.setGravity(Gravity.CENTER);
        hint.setTextColor(0xffffffff);
        hint.setBackgroundColor(0xa0000000);
        hint.setText("Наведите камеру на QR-код IPSurf   ·   Отмена");
        hint.setPadding(20,90,20,36);
        hint.setOnClickListener(v -> finish());
        addContentView(hint,new ViewGroup.LayoutParams(-1,-2));
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.CAMERA},1);
    }
    @Override public void onRequestPermissionsResult(int code,String[] names,int[] results) {
        super.onRequestPermissionsResult(code,names,results);
        if (results.length == 0 || results[0] != PackageManager.PERMISSION_GRANTED) finish();
        else start();
    }
    public void surfaceCreated(SurfaceHolder holder) { surface = holder; start(); }
    public void surfaceChanged(SurfaceHolder holder,int f,int w,int h) {}
    public void surfaceDestroyed(SurfaceHolder holder) { surface=null; stop(); }
    @Override public void onResume() { super.onResume(); resumed=true; start(); }
    @Override public void onPause() { resumed=false; stop(); super.onPause(); }
    private void stop() {
        if (camera != null) {
            camera.setPreviewCallback(null);
            camera.stopPreview();
            camera.release();
            camera=null;
        }
    }
    private void start() {
        if (!resumed || surface == null || camera != null ||
                checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
        try {
            camera=Camera.open();
            var info = new Camera.CameraInfo();
            Camera.getCameraInfo(0,info);
            camera.setDisplayOrientation((info.orientation+360-getWindowManager().getDefaultDisplay().getRotation()*90)%360);
            var p=camera.getParameters();
            p.setPreviewFormat(ImageFormat.NV21);
            if (p.getSupportedFocusModes().contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE))
                p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
            camera.setParameters(p);
            camera.setPreviewDisplay(surface);
            var size=p.getPreviewSize();
            camera.setPreviewCallback((data,c)->{
                try {
                    var y = new PlanarYUVLuminanceSource(data,size.width,size.height,0,0,size.width,size.height,false);
                    String text = new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(y))).getText();
                    c.setPreviewCallback(null);
                    setResult(RESULT_OK,new Intent().putExtra("value",text));
                    finish();
                } catch (ReaderException ignored) {}
            });
            camera.startPreview();
        } catch (Exception failed) {
            Toast.makeText(this,"Камера недоступна",Toast.LENGTH_SHORT).show();
            finish();
        }
    }
}

package app.ipsurf.android;

import android.app.Service;
import android.content.Intent;
import android.os.*;

// Private, bound service. No network state is recovered after a binder death.
public final class Engine extends Service {
    private static final String DESCRIPTOR = "app.ipsurf.android.Engine";
    /** Kit's reading of a pasted text or a subscription (libXray lives in this process only: never beside Gecko). */
    static final int SERVERS = IBinder.FIRST_CALL_TRANSACTION + 1;
    private final Binder binder = new Binder() {
        @Override protected synchronized boolean onTransact(int what, Parcel in, Parcel out, int flags)
                throws RemoteException {
            if (what == SERVERS) {
                in.enforceInterface(DESCRIPTOR);
                java.io.File file = new java.io.File(getCacheDir(), "kit");
                try {
                    String name = in.readString();
                    Profile.require(name != null && name.matches("[0-9a-f-]{36}"));
                    java.io.File text = new java.io.File(file, name);
                    String result;
                    try { result = Core.servers(new String(java.nio.file.Files.readAllBytes(text.toPath()),
                            java.nio.charset.StandardCharsets.UTF_8)); }
                    finally { java.nio.file.Files.deleteIfExists(text.toPath()); }
                    out.writeNoException();
                    out.writeString(result);
                } catch (Exception unusable) {
                    out.writeException(new IllegalArgumentException("Нет подходящих серверов"));
                }
                return true;
            }
            if (what != FIRST_CALL_TRANSACTION) return super.onTransact(what,in,out,flags);
            in.enforceInterface(DESCRIPTOR);
            String key = in.readString();
            try {
                Core.stop();
                Core.Door[] doors = key == null ? new Core.Door[0] :
                        Core.start(Profile.parse(key),in.readString());
                out.writeNoException();
                out.writeInt(doors.length);
                for (Core.Door door : doors) {
                    out.writeString(door.kind());
                    out.writeInt(door.port());
                    out.writeString(door.credentials().user());
                    out.writeString(door.credentials().password());
                }
            } catch (Exception failed) {
                Core.stop();
                // What failed, for adb logcat on this device only (libXray's message, never a key or a password).
                android.util.Log.w("IPSurf", "core: " + failed.getClass().getSimpleName() + " " + failed.getMessage());
                out.writeException(new IllegalStateException("Нет соединения с ядром"));
            }
            return true;
        }
    };
    @Override public IBinder onBind(Intent intent) { return binder; }
    @Override public void onDestroy() {
        synchronized (binder) { Core.stop(); }
        super.onDestroy();
    }
    /** The text goes as a file in the app's cache: a subscription may be larger than a binder call carries. */
    static String servers(IBinder binder, java.io.File cache, String text) throws Exception {
        java.io.File dir = new java.io.File(cache, "kit");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new java.io.IOException();
        String name = java.util.UUID.randomUUID().toString();
        java.io.File file = new java.io.File(dir, name);
        java.nio.file.Files.write(file.toPath(), text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Parcel in = Parcel.obtain(), out = Parcel.obtain();
        try {
            in.writeInterfaceToken(DESCRIPTOR);
            in.writeString(name);
            if (!binder.transact(SERVERS,in,out,0)) throw new RemoteException();
            out.readException();
            return out.readString();
        } finally { in.recycle(); out.recycle(); java.nio.file.Files.deleteIfExists(file.toPath()); }
    }
    static Core.Door[] run(IBinder binder, Profile profile, String dial) throws RemoteException {
        Parcel in = Parcel.obtain(), out = Parcel.obtain();
        try {
            in.writeInterfaceToken(DESCRIPTOR);
            in.writeString(profile == null ? null : profile.key(""));
            in.writeString(dial);
            if (!binder.transact(IBinder.FIRST_CALL_TRANSACTION,in,out,0)) throw new RemoteException();
            out.readException();
            Core.Door[] doors = new Core.Door[out.readInt()];
            for (int i=0; i<doors.length; i++) doors[i] = new Core.Door(out.readString(),out.readInt(),
                    new Core.Credentials(out.readString(),out.readString()));
            return doors;
        } finally { in.recycle(); out.recycle(); }
    }
}

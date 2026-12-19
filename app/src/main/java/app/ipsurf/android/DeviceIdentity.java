package app.ipsurf.android;

import android.security.keystore.*;
import com.jcraft.jsch.Identity;
import java.io.*;
import java.security.*;
import java.security.spec.ECGenParameterSpec;
import java.util.*;

final class DeviceIdentity implements Identity {
    private static final String ALG = "ssh-ed25519";
    private final String alias;
    private final PrivateKey key;
    private final byte[] blob;

    private static KeyStore store() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        return store;
    }
    DeviceIdentity(String device, boolean create) throws Exception {
        alias = "ipsurf." + device;
        KeyStore store = store();
        if (create && !store.containsAlias(alias)) {
            var gen = KeyPairGenerator.getInstance("EC","AndroidKeyStore");
            gen.initialize(new KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(new ECGenParameterSpec("ed25519"))
                    .setDigests(KeyProperties.DIGEST_NONE).build());
            gen.generateKeyPair();
        }
        key = (PrivateKey)store.getKey(alias,null);
        if (key == null || key.getEncoded() != null) throw new InvalidKeyException();
        byte[] der = store.getCertificate(alias).getPublicKey().getEncoded();
        // RFC 8410 SubjectPublicKeyInfo, id-Ed25519, 32 byte public key.
        byte[] prefix = {0x30,42,0x30,5,6,3,43,101,112,3,33,0};
        if (der.length != 44 || !Arrays.equals(prefix,Arrays.copyOf(der,12))) throw new InvalidKeyException();
        blob = wire(Arrays.copyOfRange(der,12,44));
        if (getSignature(new byte[]{1}) == null) throw new InvalidKeyException();
    }
    static void delete(String device) throws Exception { store().deleteEntry("ipsurf." + device); }
    private static byte[] wire(byte[] bytes) throws IOException {
        var out = new ByteArrayOutputStream();
        try (var data = new DataOutputStream(out)) {
            data.writeInt(ALG.length());
            data.writeBytes(ALG);
            data.writeInt(bytes.length);
            data.write(bytes);
        }
        return out.toByteArray();
    }
    String line() { return ALG + " " + Base64.getEncoder().encodeToString(blob); }
    @Override public byte[] getSignature(byte[] bytes) {
        try {
            Signature s = Signature.getInstance("Ed25519");
            s.initSign(key);
            s.update(bytes);
            return wire(s.sign());
        } catch (Exception failed) { return null; }
    }
    @Override public byte[] getSignature(byte[] bytes,String algorithm) {
        return algorithm == null || ALG.equals(algorithm) ? getSignature(bytes) : null;
    }
    @Override public byte[] getPublicKeyBlob() { return blob.clone(); }
    @Override public String getName() { return alias; }
    @Override public String getAlgName() { return ALG; }
    @Override public boolean isEncrypted() { return false; }
    @Override public boolean setPassphrase(byte[] pass) { return true; }
    @Override public void clear() {}
}

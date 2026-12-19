package app.ipsurf.android;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.jcraft.jsch.Signature;
import com.jcraft.jsch.SignatureEdDSA;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.junit.Test;

/** A server whose SSH host key is Ed25519 alone: the class Server gives JSch verifies its signatures. */
public class HostKeyEd25519Test {
    // RFC 8032 section 7.1, TEST 2: a public key, the one-byte message 0x72 and its signature.
    private static final String PUB = "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c";
    private static final String SIG = "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da"
            + "085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00";

    private static byte[] hex(String h) {
        byte[] b = new byte[h.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(h.substring(2 * i, 2 * i + 2), 16);
        return b;
    }
    /** The signature as an SSH server sends it: string "ssh-ed25519", string signature. */
    private static byte[] ssh(byte[] sig) {
        var out = new ByteArrayOutputStream();
        for (byte[] part : new byte[][] {"ssh-ed25519".getBytes(StandardCharsets.US_ASCII), sig}) {
            int n = part.length;
            out.write(n >>> 24); out.write(n >>> 16); out.write(n >>> 8); out.write(n);
            out.write(part, 0, n);
        }
        return out.toByteArray();
    }
    private static boolean verify(byte[] message, byte[] sig) throws Exception {
        var v = (SignatureEdDSA) Class.forName(Server.ED25519_VERIFIER).getDeclaredConstructor().newInstance();
        v.init();
        v.setPubKey(hex(PUB));
        v.update(message);
        return ((Signature) v).verify(ssh(sig));
    }

    @Test public void theServersEd25519SignatureVerifies() throws Exception {
        assertTrue(verify(new byte[] {0x72}, hex(SIG)));
    }

    @Test public void anotherMessageDoesNot() throws Exception {
        assertFalse(verify(new byte[] {0x73}, hex(SIG)));
    }
}

package app.ipsurf.android;

import static org.junit.Assert.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.Test;

/** The signed update feed of ipsurf.org: only the site's key opens it, and only an Android payload is an offer. */
public class UpdatesTest {
    /** A test key (seed 00…1f), never the site's. */
    static final String KEY = "A6EHv/POEL4dcN0Y50vAmWfk1jCbpQ1fHdyGZBJVMbg=";
    static final String PAYLOAD = "eyJmb3JtYXQiOiJpcHN1cmYtdXBkYXRlLzEiLCJhcHAiOiJhbmRyb2lkIiwicHVibGlzaGVkIjoiMjAyNi0xMi0xOFQxMDowMDowMFoiLCJ2ZXJzaW9uIjoiOS45LjkiLCJ2ZXJzaW9uQ29kZSI6OTk5LCJmaWxlIjoiSVBTdXJmLTkuOS45LmFwayIsInVybCI6Ii9kb3dubG9hZC9JUFN1cmYtOS45LjkuYXBrIiwic2l6ZSI6MTIzLCJzaGEyNTYiOiJhYmFiYWJhYmFiYWJhYmFiYWJhYmFiYWJhYmFiYWJhYmFiYWJhYmFiYWJhYmFiYWJhYmFiYWJhYmFiYWJhYmFiIiwiY2VydGlmaWNhdGUiOiI4OTNmMTdmZmMzMDIxMDYzYWQ5ZDJhY2Y1N2IzMmIxZDYxOTZlMjAzZGYxNDAyMzY1ZDc4MGJlNjgzNmNjYWIyIiwibWluaW11bV9zZGsiOjI5LCJub3RlcyI6eyJydSI6ItCd0L7QstC+0LUiLCJlbiI6Ik5ldyJ9fQ==";
    static final String SIGNATURE = "HLRcwWGB3dGBDoH+xkXSYN7qoNzlJ221mQoyKTL+GDVucJXIV8V7OsnNrM94sLbUVPC9b/jhRqUEwoblTqZkCg==";
    static final String MAC_PAYLOAD = "eyJmb3JtYXQiOiJpcHN1cmYtdXBkYXRlLzEiLCJhcHAiOiJtYWMiLCJwdWJsaXNoZWQiOiIyMDI2LTEyLTE4VDEwOjAwOjAwWiIsInZlcnNpb24iOiI5LjkuOSIsInZlcnNpb25Db2RlIjo5OTksImZpbGUiOiJJUFN1cmYtOS45LjkuYXBrIiwidXJsIjoiL2Rvd25sb2FkL0lQU3VyZi05LjkuOS5hcGsiLCJzaXplIjoxMjMsInNoYTI1NiI6ImFiYWJhYmFiYWJhYmFiYWJhYmFiYWJhYmFiYWJhYmFiYWJhYmFiYWJhYmFiYWJhYmFiYWJhYmFiYWJhYmFiYWIiLCJjZXJ0aWZpY2F0ZSI6Ijg5M2YxN2ZmYzMwMjEwNjNhZDlkMmFjZjU3YjMyYjFkNjE5NmUyMDNkZjE0MDIzNjVkNzgwYmU2ODM2Y2NhYjIiLCJtaW5pbXVtX3NkayI6MjksIm5vdGVzIjp7InJ1Ijoi0J3QvtCy0L7QtSIsImVuIjoiTmV3In19";
    static final String MAC_SIGNATURE = "HgE/Lqz/P5No+hZtwodsrG7BjIdpkC0i2voRP11lc4q9ackVG2s4HZu0I2IMEpWgCbuFa6lgYk4iDPh8oJ9YDg==";

    static byte[] feed(String payload, String signature) {
        return ("{\"format\":\"ipsurf-update/1\",\"key\":\"A6EHv/PO\",\"payload\":\"" + payload + "\",\"signature\":\""
                + signature + "\"}").getBytes(StandardCharsets.UTF_8);
    }

    @Test public void theSiteKeyOpensTheFeed() throws IOException {
        var offer = Updates.verify(feed(PAYLOAD, SIGNATURE), KEY);
        assertEquals("9.9.9", offer.version());
        assertEquals(999, offer.versionCode());
        assertEquals("/download/IPSurf-9.9.9.apk", offer.path());
        assertEquals(Updates.CERTIFICATE, offer.certificate());
        assertEquals("Новое", offer.notesRu());
    }

    @Test public void anotherKeyOrAChangedPayloadIsRefused() {
        assertThrows(IOException.class, () -> Updates.verify(feed(PAYLOAD, SIGNATURE), Updates.KEY));
        byte[] bytes = Base64.getDecoder().decode(PAYLOAD);
        bytes[bytes.length - 3] ^= 1;
        assertThrows(IOException.class, () -> Updates.verify(feed(Base64.getEncoder().encodeToString(bytes), SIGNATURE), KEY));
    }

    @Test public void aMacPayloadIsNoAndroidOffer() {
        assertThrows(IOException.class, () -> Updates.verify(feed(MAC_PAYLOAD, MAC_SIGNATURE), KEY));
    }

    @Test public void versionsCompareByNumber() {
        assertTrue(Updates.newer("0.5.10", "0.5.9"));
        assertFalse(Updates.newer("0.5.3", "0.5.3"));
        assertFalse(Updates.newer("0.4.9", "0.5.3"));
    }
}

package cm.third.opennms.proxmox;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;
import java.util.Map;

import org.junit.Test;

public class JsonTest {

    @Test
    public void parsesProxmoxShapes() {
        Object o = Json.parse("{\"data\":[{\"vmid\":101,\"name\":\"a\\\"b\\u00e9\",\"cpu\":0.25,\"x\":null,\"t\":true}],\"e\":{}}");
        Map<String, Object> root = Json.map(o);
        List<Map<String, Object>> l = Json.list(root.get("data"));
        assertEquals(1, l.size());
        assertEquals(101L, l.get(0).get("vmid"));
        assertEquals("a\"bé", Json.str(l.get(0), "name"));
        assertEquals(0.25, Json.num(l.get(0), "cpu", 0), 1e-9);
        assertNull(l.get(0).get("x"));
        assertTrue(Json.truthy(l.get(0), "t"));
        assertTrue(Json.map(root.get("e")).isEmpty());
    }

    @Test
    public void numbersAndStrings() {
        assertEquals(-12L, Json.parse("-12"));
        assertEquals(1.5e3, (Double) Json.parse("1.5e3"), 1e-9);
        assertEquals(" x ", Json.parse(" \" x \" "));
    }

    @Test
    public void rejectsGarbage() {
        for (String bad : new String[]{"{", "[1,", "{\"a\" 1}", "tru", "\"x", "{} x"}) {
            try {
                Json.parse(bad);
                fail("should reject " + bad);
            } catch (IllegalArgumentException expected) {
                // ok
            }
        }
    }
}

package com.sirdank.skgfx;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SkGfxJsonTest {
    @Test
    void readsObjectsArraysAndScalars() {
        Object v = SkGfxJson.parse(
                " {\"a\": [1, -2.5e1, \"x\\n\\u0041\"], \"b\": {\"c\": true, \"d\": null}, \"e\": false} ");
        Map<?, ?> m = (Map<?, ?>) v;
        assertEquals(List.of(1.0, -25.0, "x\nA"), m.get("a"));
        assertEquals(Boolean.TRUE, ((Map<?, ?>) m.get("b")).get("c"));
        assertNull(((Map<?, ?>) m.get("b")).get("d"));
        assertEquals(Boolean.FALSE, m.get("e"));
    }

    @Test
    void rejectsWhatIsNotJson() {
        for (String bad :
                new String[] {"", "{", "[1,]", "{\"a\" 1}", "{\"a\":1} x", "\"open", "[1 2]", "tru", "{1:2}", "\"\\q\""
                }) {
            assertThrows(IllegalArgumentException.class, () -> SkGfxJson.parse(bad), bad);
        }
    }
}

package de.robv.android.xposed;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class XposedHelpersTest {
    @Test
    public void findsMethodsAndReadsAndWritesPrivateFields() {
        HelperTarget target = new HelperTarget();

        assertEquals("string", XposedHelpers.callMethod(target, "choose", "value"));
        assertEquals(7, XposedHelpers.getIntField(target, "count"));
        XposedHelpers.setIntField(target, "count", 12);
        assertEquals(12, XposedHelpers.getIntField(target, "count"));
    }

    private static final class HelperTarget {
        private int count = 7;

        private String choose(String value) {
            return "string";
        }

        private String choose(Number value) {
            return "number";
        }
    }
}

package top.niunaijun.blackbox.core.xposed;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SuGrantPolicyTest {
    @Test
    public void deniesByDefaultAndHandlesGrantExpiry() {
        assertFalse(SuGrantPolicy.DENY.isAllowed(0, 100));
        assertTrue(SuGrantPolicy.ONCE.isAllowed(0, 100));
        assertTrue(SuGrantPolicy.ALWAYS.isAllowed(0, 100));
        assertTrue(SuGrantPolicy.MINUTES.isAllowed(101, 100));
        assertFalse(SuGrantPolicy.MINUTES.isAllowed(100, 100));
    }

    @Test
    public void calculatesExpiryFromTheSelectedMinuteDuration() {
        assertEquals(301_000L, SuGrantPolicy.expiryForMinutes(1_000L, 5));
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsNonPositiveDuration() {
        SuGrantPolicy.expiryForMinutes(0, 0);
    }
}

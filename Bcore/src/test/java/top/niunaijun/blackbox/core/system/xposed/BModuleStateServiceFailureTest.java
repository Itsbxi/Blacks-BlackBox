package top.niunaijun.blackbox.core.system.xposed;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class BModuleStateServiceFailureTest {
    @Test
    public void disablesModuleOnThirdFailure() {
        BModuleStateService.FailureUpdate first = BModuleStateService.nextFailure(
                0, "Entry", "com.example.target", "IllegalStateException", "broken");
        BModuleStateService.FailureUpdate second = BModuleStateService.nextFailure(
                first.count, "Entry", "com.example.target", "IllegalStateException", "broken");
        BModuleStateService.FailureUpdate third = BModuleStateService.nextFailure(
                second.count, "Entry", "com.example.target", "IllegalStateException", "broken");

        assertEquals(1, first.count);
        assertFalse(first.disable);
        assertFalse(second.disable);
        assertTrue(third.disable);
        assertEquals("Load failed (3 failures)", third.status);
        assertTrue(third.reason.contains("IllegalStateException - broken"));
    }

    @Test
    public void truncatesFailureReasonForUi() {
        String message = new String(new char[300]).replace('\0', 'x');
        BModuleStateService.FailureUpdate update = BModuleStateService.nextFailure(
                0, "Entry", "com.example.target", "IllegalStateException", message);

        assertEquals(240, update.reason.length());
    }

    @Test
    public void acceptsOnlyWellFormedPerApplicationScopeFields() {
        assertTrue(BModuleStateService.isValidStateField("scopeOverride|2|com.example.target"));
        assertFalse(BModuleStateService.isValidStateField("scopeOverride|-1|com.example.target"));
        assertFalse(BModuleStateService.isValidStateField("scopeOverride|2|invalid"));
        assertFalse(BModuleStateService.isValidStateField("enabled|2|com.example.target"));
    }
}

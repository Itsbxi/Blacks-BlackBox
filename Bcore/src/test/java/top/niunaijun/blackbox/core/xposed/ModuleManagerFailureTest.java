package top.niunaijun.blackbox.core.xposed;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ModuleManagerFailureTest {
    @Test
    public void disablesModuleOnThirdFailure() {
        ModuleManager.FailureUpdate first = ModuleManager.nextFailure(
                0, "Entry", "com.example.target", new IllegalStateException("broken"));
        ModuleManager.FailureUpdate second = ModuleManager.nextFailure(
                first.count, "Entry", "com.example.target", new IllegalStateException("broken"));
        ModuleManager.FailureUpdate third = ModuleManager.nextFailure(
                second.count, "Entry", "com.example.target", new IllegalStateException("broken"));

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
        ModuleManager.FailureUpdate update = ModuleManager.nextFailure(
                0, "Entry", "com.example.target", new IllegalStateException(message));

        assertEquals(240, update.reason.length());
    }
}

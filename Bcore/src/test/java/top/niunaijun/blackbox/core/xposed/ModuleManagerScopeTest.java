package top.niunaijun.blackbox.core.xposed;

import org.junit.Test;

import java.util.Collections;
import java.util.Set;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ModuleManagerScopeTest {
    @Test
    public void defaultsToDeclaredScopeAndHonorsPerAppOverride() {
        Set<String> scopes = Collections.singleton("com.example.target");

        assertTrue(ModuleManager.resolveScope(scopes, null, "com.example.target"));
        assertFalse(ModuleManager.resolveScope(scopes, null, "com.example.other"));
        assertFalse(ModuleManager.resolveScope(scopes, false, "com.example.target"));
        assertTrue(ModuleManager.resolveScope(scopes, true, "com.example.other"));
    }

    @Test
    public void rejectsEmptyTargetEvenWithGrantOverride() {
        assertFalse(ModuleManager.resolveScope(Collections.emptySet(), true, ""));
    }

    @Test
    public void validatesScopePackageNames() {
        assertTrue(ModuleManager.isValidPackageName("com.example.module"));
        assertFalse(ModuleManager.isValidPackageName("not a package"));
        assertFalse(ModuleManager.isValidPackageName("com..example"));
        assertTrue(ModuleManager.isValidEntryClass("com.example.module.Entry"));
        assertFalse(ModuleManager.isValidEntryClass("not a class"));
    }
}

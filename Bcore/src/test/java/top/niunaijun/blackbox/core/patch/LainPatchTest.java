package top.niunaijun.blackbox.core.patch;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class LainPatchTest {

    @Test
    public void translatesApkEditorMethodStub() {
        String text = "[MIN_ENGINE_VER]\n1\n"
                + "[AUTHOR]\nmodder\n"
                + "[PACKAGE]\ncom.example.app\n"
                + "[MATCH_REPLACE]\n"
                + "NAME:\n    unlock\n"
                + "TARGET:\n    smali/com/example/License.smali\n"
                + "MATCH:\n    .method public isPremium()Z\\n"
                + "    .locals 1\\n    const/4 v0, 0x0\\n"
                + "    return v0\\n.end method\n"
                + "REGEX:\n    false\n"
                + "REPLACE:\n    .method public isPremium()Z\\n"
                + "    .locals 1\\n    const/4 v0, 0x1\\n"
                + "    return v0\\n.end method\n"
                + "[/MATCH_REPLACE]\n";
        LainPatch patch = LainPatch.parse(text);
        assertEquals("modder", patch.author);
        assertTrue(patch.targetsPackage("com.example.app"));
        assertFalse(patch.targetsPackage("com.other.app"));
        assertEquals(1, patch.rules.size());
        LainPatch.Rule rule = patch.rules.get(0);
        assertEquals(LainPatch.Kind.RETURN, rule.kind);
        assertEquals("com.example.License", rule.className);
        assertEquals("isPremium", rule.memberName);
        assertEquals("()Z", rule.descriptor);
        assertEquals("true", rule.valueText);
        assertTrue(patch.unsupported.isEmpty());
    }

    @Test
    public void reportsUnsupportedBlocks() {
        String text = "[PACKAGE]\n*\n"
                + "[REMOVE_FILES]\nTARGET:\n    assets/ads/\n[/REMOVE_FILES]\n"
                + "[MERGE]\nSOURCE:\n    res.zip\n[/MERGE]\n";
        LainPatch patch = LainPatch.parse(text);
        assertTrue(patch.targetsPackage("anything.at.all"));
        assertEquals(0, patch.rules.size());
        // Phase 3: these execute as ordered script steps.
        assertEquals(2, patch.steps.size());
        assertEquals("REMOVE_FILES", patch.steps.get(0).type);
        assertEquals("MERGE", patch.steps.get(1).type);
        assertTrue(patch.unsupported.isEmpty());
    }

    @Test
    public void parsesOneLineRuntimeRules() {
        String text = "return com.example.License#isPremium()Z = true\n"
                + "freeze com.example.Game#coins:I = 9999\n"
                + "arg com.example.Player#setSpeed(F)V 0 = 2.0\n";
        LainPatch patch = LainPatch.parse(text);
        assertEquals(3, patch.rules.size());
        assertEquals(LainPatch.Kind.FREEZE, patch.rules.get(1).kind);
        assertEquals(0, patch.rules.get(2).argIndex);
    }

    @Test
    public void arbitrarySmaliReplaceBecomesOverlayRule() {
        String text = "[MATCH_REPLACE]\n"
                + "TARGET:\n    smali/com/example/Ads.smali\n"
                + "MATCH:\n    invoke-virtual {p0}, "
                + "Lcom/example/Ads;->load()V\n"
                + "REGEX:\n    false\n"
                + "REPLACE:\n    nop\n"
                + "[/MATCH_REPLACE]\n";
        LainPatch patch = LainPatch.parse(text);
        assertEquals(1, patch.rules.size());
        assertEquals(LainPatch.Kind.OVERLAY, patch.rules.get(0).kind);
        assertTrue(patch.unsupported.isEmpty());
    }

    @Test
    public void phase4SwapHookRules() {
        String text = "callswap com.example.Ads#show()V"
                + " -> com.example.Noop#nothing()V\n"
                + "keyswap \"is_premium\" -> \"premium_unlocked\"\n"
                + "fieldswap com.example.Flags#FREE:Z"
                + " <-> com.example.Flags#PRO:Z\n"
                + "starthook com.example.License#check()Z = return true\n"
                + "addfile extra.dat -> assets/extra.dat\n";
        LainPatch patch = LainPatch.parse(text);
        assertEquals(4, patch.rules.size());
        assertEquals(LainPatch.Kind.CALL_SWAP, patch.rules.get(0).kind);
        assertEquals(LainPatch.Kind.KEY_SWAP, patch.rules.get(1).kind);
        assertEquals("is_premium", patch.rules.get(1).keyFrom);
        assertEquals(LainPatch.Kind.FIELD_SWAP, patch.rules.get(2).kind);
        assertEquals(LainPatch.Kind.START_HOOK, patch.rules.get(3).kind);
        assertEquals(1, patch.steps.size());
        assertEquals("ADD_FILES", patch.steps.get(0).type);
    }

    @Test
    public void addDexAndExecuteDexBecomeRules() {
        String text = "[ADD_FILES]\nSOURCE:\n    mod.dex\n"
                + "TARGET:\n    classes2.dex\n[/ADD_FILES]\n"
                + "[EXECUTE_DEX]\nSCRIPT:\n    script.dex\n"
                + "MAIN_CLASS:\n    test.Main\n"
                + "ENTRANCE:\n    run\n[/EXECUTE_DEX]\n";
        LainPatch patch = LainPatch.parse(text);
        assertEquals(2, patch.rules.size());
        assertEquals(LainPatch.Kind.ADD_DEX, patch.rules.get(0).kind);
        assertEquals(LainPatch.Kind.EXECUTE_DEX, patch.rules.get(1).kind);
    }
}

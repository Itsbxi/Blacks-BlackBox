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

    private static LainPatch.Step manifestStep(String match,
                                               String replace,
                                               boolean regex) {
        LainPatch.Step step = new LainPatch.Step();
        step.type = "MATCH_REPLACE";
        step.target = "AndroidManifest.xml";
        step.match = match;
        step.replace = replace;
        step.regex = regex;
        return step;
    }

    @Test
    public void literalManifestMatchIgnoresIndentation()
            throws Exception {
        String manifest = "        <activity android:name=\".Main\">\n"
                + "            <intent-filter>\n"
                + "                <action android:name="
                + "\"android.intent.action.MAIN\" />\n"
                + "                <category android:name="
                + "\"android.intent.category.LAUNCHER\" />\n"
                + "            </intent-filter>\n"
                + "        </activity>\n";
        // Parser-trimmed literal, as a patch file produces it.
        String match = "<intent-filter>\n"
                + "<action android:name=\"android.intent.action.MAIN\" />\n"
                + "<category android:name="
                + "\"android.intent.category.LAUNCHER\" />\n"
                + "</intent-filter>";
        DexOverlayBuilder.ApplyResult result =
                DexOverlayBuilder.applyMatchReplace(manifest,
                        manifestStep(match,
                                "<meta-data android:name=\"role\""
                                        + " android:value=\"entry\" />",
                                false), false);
        assertEquals(1, result.count);
        assertTrue(result.text.contains("role"));
        assertFalse(result.text.contains("LAUNCHER"));
    }

    @Test
    public void manifestRegexDotDoesNotCrossLines() {
        String manifest = "<activity android:name=\".Main\">\n"
                + "</activity>\n"
                + "<activity android:name=\"com.google.ads.AdActivity\""
                + ">\n</activity>\n"
                + "<activity android:name=\".Settings\">\n"
                + "</activity>\n"
                + "<activity android:name="
                + "\"com.mopub.mobileads.MoPubActivity\" />\n";
        String multi = "<activity(.+)(\\.ads\\.|\\.mopub\\.mobileads\\.)"
                + ".*[^/]>[\\s\\S]*?/activity>";
        DexOverlayBuilder.ApplyResult result =
                DexOverlayBuilder.applyMatchReplace(manifest,
                        manifestStep(multi, "", true), false);
        assertEquals(1, result.count);
        assertTrue(result.text.contains(".Main"));
        assertTrue(result.text.contains(".Settings"));
        assertFalse(result.text.contains("AdActivity"));

        String single = "<activity(.+)(\\.ads\\.|\\.mopub\\.mobileads\\.)"
                + ".*\\/>";
        result = DexOverlayBuilder.applyMatchReplace(result.text,
                manifestStep(single, "", true), false);
        assertEquals(1, result.count);
        assertFalse(result.text.contains("MoPubActivity"));
        assertTrue(result.text.contains(".Main"));
    }

    @Test
    public void literalAnchorPrefilterIsConservative() {
        LainPatch.Step step = manifestStep(
                "\\.method (.+) onCreate\\(Landroid/os/Bundle;\\)V",
                "", true);
        org.junit.Assert.assertEquals(".method",
                DexOverlayBuilder.literalAnchor(step));
        // Alternation: no safe anchor, must scan everything.
        step = manifestStep("foo|barbazqux", "", true);
        org.junit.Assert.assertNull(
                DexOverlayBuilder.literalAnchor(step));
    }

    @Test
    public void requiredAnchorsPrefilterCandidates() {
        LainPatch.Step step = manifestStep(
                "const-string v0, \"premium_unlocked\"",
                "", true);
        assertTrue(DexOverlayBuilder.requiredAnchors(step)
                .contains("premium_unlocked"));
        step = manifestStep(
                "\\.method (.+) onCreate\\(Landroid/os/Bundle;\\)V",
                "", true);
        java.util.List<String> anchors =
                DexOverlayBuilder.requiredAnchors(step);
        assertTrue(anchors.contains("onCreate"));
        assertTrue(anchors.contains("Landroid/os/Bundle;"));
        // Alternation / generic: no prefilter, full scan fallback.
        step = manifestStep("foo|barbazqux", "", true);
        assertTrue(DexOverlayBuilder.requiredAnchors(step).isEmpty());
    }

    @Test
    public void anchorGroupsHandleAlternation() {
        // Each branch becomes its own AND-group (OR of groups),
        // instead of scanning every class.
        LainPatch.Step step = manifestStep(
                "const-string v0, \"premium_unlocked\""
                + "|invoke-virtual .*->showAds\\(",
                "", true);
        java.util.List<java.util.List<String>> groups =
                DexOverlayBuilder.anchorGroups(step);
        assertTrue(groups.size() == 2);
        assertTrue(groups.get(0).contains("premium_unlocked"));
        assertTrue(groups.get(1).contains("showAds"));
        // Inner alternation group crossed with outside anchors.
        step = manifestStep(
                "\\.method .* (onCreate|onResume)"
                + "\\(Landroid/os/Bundle;\)V",
                "", true);
        groups = DexOverlayBuilder.anchorGroups(step);
        assertTrue(groups.size() == 2);
        assertTrue(groups.get(0).contains(".method"));
        assertTrue(groups.get(0).contains("onCreate"));
        assertTrue(groups.get(1).contains("onResume"));
        // Generic opcode-only pattern still prefilters.
        step = manifestStep("invoke-virtual \\{.*\\}", "", true);
        groups = DexOverlayBuilder.anchorGroups(step);
        assertTrue(groups.size() == 1);
        assertTrue(groups.get(0).contains("invoke-"));
    }

    @Test
    public void escapedQuotedAnchorsUnescape() {
        // example\.com in the regex is example.com in smali and
        // in the index; anchoring on the raw escape dropped all.
        LainPatch.Step step = manifestStep(
                "const-string v0, \"https://example\\.com/path\"",
                "", true);
        java.util.List<String> anchors =
                DexOverlayBuilder.requiredAnchors(step);
        assertTrue(anchors.toString(),
                anchors.contains("https://example.com/path"));
        assertFalse(anchors.toString().contains("\\."));
        // Escaped slashes in a type descriptor.
        step = manifestStep(
                "check-cast v0, Landroid\\/os\\/Bundle;", "", true);
        assertTrue(DexOverlayBuilder.requiredAnchors(step)
                .contains("Landroid/os/Bundle;"));
        // Optional char and class escape break literal runs.
        assertEquals(java.util.Arrays.asList("exampl", ".com"),
                DexOverlayBuilder.literalRuns("example?\\.com"));
        assertEquals(java.util.Arrays.asList("code-", "-end"),
                DexOverlayBuilder.literalRuns("code-\\d+-end"));
    }

    @Test
    public void indexTextCoversAnnotationsAndCatchTypes() {
        com.android.tools.smali.dexlib2.immutable.ImmutableAnnotation
                ann = new com.android.tools.smali.dexlib2.immutable
                .ImmutableAnnotation(1, "Lcom/example/Marker;",
                java.util.Collections.singleton(
                new com.android.tools.smali.dexlib2.immutable
                .ImmutableAnnotationElement("value",
                new com.android.tools.smali.dexlib2.immutable.value
                .ImmutableTypeEncodedValue(
                        "Lcom/example/Target;"))));
        com.android.tools.smali.dexlib2.immutable
                .ImmutableMethodImplementation impl =
                new com.android.tools.smali.dexlib2.immutable
                .ImmutableMethodImplementation(1,
                java.util.Collections.emptyList(),
                java.util.Collections.singletonList(
                new com.android.tools.smali.dexlib2.immutable
                .ImmutableTryBlock(0, 1,
                java.util.Arrays.asList(
                new com.android.tools.smali.dexlib2.immutable
                .ImmutableExceptionHandler(
                        "Ljava/io/IOException;", 1),
                new com.android.tools.smali.dexlib2.immutable
                .ImmutableExceptionHandler(null, 2)))),
                java.util.Collections.emptyList());
        com.android.tools.smali.dexlib2.immutable.ImmutableMethod
                method = new com.android.tools.smali.dexlib2
                .immutable.ImmutableMethod("Lcom/example/A;", "run",
                java.util.Collections.emptyList(), "V", 1,
                java.util.Collections.singleton(ann), impl);
        com.android.tools.smali.dexlib2.immutable.ImmutableClassDef
                def = new com.android.tools.smali.dexlib2.immutable
                .ImmutableClassDef("Lcom/example/A;", 1,
                "Ljava/lang/Object;",
                java.util.Collections.emptyList(), null,
                java.util.Collections.singleton(ann),
                java.util.Collections.emptyList(),
                java.util.Collections.emptyList(),
                java.util.Collections.singletonList(method),
                java.util.Collections.emptyList());
        String text = DexOverlayBuilder.classIndexText(def);
        assertTrue(text, text.contains("Lcom/example/Marker;"));
        assertTrue(text, text.contains("Lcom/example/Target;"));
        assertTrue(text, text.contains("Ljava/io/IOException;"));
        assertTrue(text, text.contains(".catchall"));
    }

    @Test
    public void storeDiffRecordsMetaLauncherRemovalAndRemoved()
            throws Exception {
        String original = "<manifest>\n    <application>\n"
                + "        <activity android:name=\".Main\">\n"
                + "            <intent-filter>\n"
                + "                <action android:name="
                + "\"android.intent.action.MAIN\" />\n"
                + "                <category android:name="
                + "\"android.intent.category.LAUNCHER\" />\n"
                + "            </intent-filter>\n"
                + "        </activity>\n"
                + "        <activity android:name="
                + "\"com.google.ads.AdActivity\" />\n"
                + "    </application>\n</manifest>\n";
        String patched = "<manifest>\n    <application>\n"
                + "        <activity android:name=\".Main\">\n"
                + "            <meta-data\n"
                + "                android:name=\"role\"\n"
                + "                android:value=\"entry\" >\n"
                + "            </meta-data>\n"
                + "        </activity>\n"
                + "        <activity android:name="
                + "\"com.patch.login.MainActivity\" >\n"
                + "            <intent-filter>\n"
                + "                <action android:name="
                + "\"android.intent.action.MAIN\" />\n"
                + "                <category android:name="
                + "\"android.intent.category.LAUNCHER\" />\n"
                + "            </intent-filter>\n"
                + "        </activity>\n"
                + "    </application>\n</manifest>\n";
        java.io.File dir = java.nio.file.Files
                .createTempDirectory("lainpatch-test").toFile();
        String summary = ManifestPatch.storeDiff(dir, "com.example",
                original, patched);
        assertTrue(summary, summary.contains(
                "launcher activity registered: "
                        + "com.patch.login.MainActivity"));
        assertTrue(summary, summary.contains("meta-data role=entry on "
                + "com.example.Main"));
        assertTrue(summary, summary.contains(
                "activity removed: com.google.ads.AdActivity"));
        java.util.Properties props = ManifestPatch.load(dir);
        assertEquals("com.patch.login.MainActivity",
                props.getProperty("launcher"));
        assertEquals("1", props.getProperty("removed.count"));
        assertEquals("com.google.ads.AdActivity",
                props.getProperty("removed.0.name"));
        boolean sawMeta = false;
        boolean sawLauncherRemoved = false;
        int count = Integer.parseInt(props.getProperty("count", "0"));
        for (int i = 0; i < count; i++) {
            String prefix = "activity." + i + ".";
            if ("true".equals(props.getProperty(
                    prefix + "launcherRemoved"))) {
                sawLauncherRemoved = true;
            }
            int metaCount = Integer.parseInt(
                    props.getProperty(prefix + "meta.count", "0"));
            for (int m = 0; m < metaCount; m++) {
                if ("role".equals(props.getProperty(
                        prefix + "meta." + m + ".name"))
                        && "entry".equals(props.getProperty(
                                prefix + "meta." + m + ".value"))) {
                    sawMeta = true;
                }
            }
        }
        assertTrue(sawMeta);
        assertTrue(sawLauncherRemoved);
    }

    @Test
    public void universalNeedsBecomeOverlaySteps() {
        UniversalPatch.Definition def = UniversalPatch.REMOVE_ADS;
        assertTrue(def.hasOverlayNeeds());
        assertTrue(def.needsSummary().contains("manifest"));
        java.util.List<LainPatch.Step> steps = def.overlaySteps();
        // Hooks are runtime-only; manifest + added smali + asset
        // become overlay steps with their need attached for gating.
        assertEquals(3, steps.size());
        assertEquals("MATCH_REPLACE", steps.get(0).type);
        assertEquals(UniversalPatch.Need.Kind.MANIFEST,
                steps.get(0).universalNeed.kind);
        assertEquals("ADD_FILES", steps.get(1).type);
        assertTrue(steps.get(1).source.endsWith(".smali"));
        assertTrue(steps.get(1).universalNeed.content.length > 0);
        assertTrue(def.cacheMaterial().contains("remove_ads:v2"));
        // Hook-only patches declare no overlay work.
        assertFalse(UniversalPatch.KEEP_SCREEN_ON.hasOverlayNeeds());
        assertTrue(UniversalPatch.KEEP_SCREEN_ON.overlaySteps().isEmpty());
    }

    @Test
    public void importedPatchNeedsDetection() {
        String text = "[MATCH_REPLACE]\n"
                + "TARGET:\n    smali/com/example/Main.smali\n"
                + "MATCH:\n    invoke-virtual {p0}, "
                + "Lcom/example/Main;->load()V\n"
                + "REGEX:\n    false\n"
                + "REPLACE:\n    nop\n"
                + "[/MATCH_REPLACE]\n"
                + "[ADD_FILES]\n"
                + "SOURCE:\n    smali/com/patch/Helper.smali\n"
                + "TARGET:\n    smali/com/patch/Helper.smali\n"
                + "[/ADD_FILES]\n"
                + "[ADD_FILES]\n"
                + "SOURCE:\n    missing.dex\n"
                + "TARGET:\n    missing.dex\n"
                + "[/ADD_FILES]\n"
                + "[MATCH_REPLACE]\n"
                + "TARGET:\n    AndroidManifest.xml\n"
                + "MATCH:\n    </application>\n"
                + "REGEX:\n    false\n"
                + "REPLACE:\n    <activity android:name="
                + "\"com.patch.Helper\" />\\n</application>\n"
                + "[/MATCH_REPLACE]\n"
                + "[MATCH_REPLACE]\n"
                + "TARGET:\n    resources.arsc\n"
                + "MATCH:\n    x\n"
                + "REGEX:\n    false\n"
                + "REPLACE:\n    y\n"
                + "[/MATCH_REPLACE]\n";
        LainPatch patch = LainPatch.parse(text);
        java.util.List<PatchNeeds.Need> needs = PatchNeeds.analyze(
                patch, java.util.Collections.singletonList(
                        "smali/com/patch/Helper.smali"));
        // Smali overlay (guest-check), added smali (supplied),
        // missing dex, manifest (guest-check), activity class
        // (supplied by added smali), arsc (unsupported).
        assertEquals(6, needs.size());
        assertEquals(PatchNeeds.Kind.SMALI_OVERLAY, needs.get(0).kind);
        assertEquals("com.example.Main", needs.get(0).guestClass);
        assertEquals(PatchNeeds.Status.SUPPLIED, needs.get(1).status);
        assertEquals(PatchNeeds.Kind.DEX, needs.get(2).kind);
        assertEquals(PatchNeeds.Status.MISSING, needs.get(2).status);
        assertEquals(PatchNeeds.Kind.MANIFEST, needs.get(3).kind);
        assertEquals(PatchNeeds.Status.SUPPLIED, needs.get(4).status);
        assertEquals(PatchNeeds.Kind.RESOURCES, needs.get(5).kind);
        assertEquals(PatchNeeds.Status.UNSUPPORTED, needs.get(5).status);
        assertTrue(PatchNeeds.summary(needs).contains("1 missing"));
        // Guest check resolves the smali target; missing/unsupported
        // steps are skipped, supplied/guest steps kept.
        java.util.Set<String> classes = new java.util.HashSet<>(
                java.util.Collections.singletonList("com.example.Main"));
        java.util.Set<String> entries = new java.util.HashSet<>(
                java.util.Collections.singletonList("AndroidManifest.xml"));
        PatchNeeds.checkGuest(needs, classes, entries);
        assertEquals(PatchNeeds.Status.SUPPLIED, needs.get(0).status);
        assertEquals(PatchNeeds.Status.SUPPLIED, needs.get(3).status);
        java.util.Set<LainPatch.Step> skip =
                PatchNeeds.stepsToSkip(needs);
        assertEquals(2, skip.size());
        assertTrue(skip.contains(patch.steps.get(2)));
        assertTrue(skip.contains(patch.steps.get(4)));
    }

    @Test
    public void regexMatchPreservedAndAnchorExtractionSafe() {
        // Nested groups, alternation, escaped paren, \s, character
        // class line: the full pattern must survive parsing and
        // anchor extraction must not throw (build-69 regression:
        // the anchor extractor's own pattern had an unclosed
        // group and failed every regex step).
        String text = "[MATCH_REPLACE]\n"
                + "TARGET:\n    smali*/*.smali\n"
                + "MATCH:\n"
                + "    \\.method (?:public|private) "
                + "([A-Za-z_$][A-Za-z0-9_$]{2,})\\s*"
                + "\\((?:[^)]*)\\)Z\n"
                + "[\\s\\S]*?\n"
                + "    return [vp]\\d+\n"
                + "REGEX:\n    true\n"
                + "REPLACE:\n    .method public ${GROUP1}()Z\\n"
                + "    const/4 v0, 0x1\\n    return v0\\n.end method\n"
                + "[/MATCH_REPLACE]\n"
                + "[MATCH_REPLACE]\n"
                + "MATCH:\n    orphan\n"
                + "REGEX:\n    true\n"
                + "REPLACE:\n    x\n"
                + "[/MATCH_REPLACE]\n"
                + "[ADD_FILES]\n"
                + "SOURCE:\n    .smali\n"
                + "TARGET:\n    smali/.smali\n"
                + "[/ADD_FILES]\n";
        LainPatch patch = LainPatch.parse(text);
        // Empty-TARGET block defaults to all smali, no error.
        assertEquals(3, patch.steps.size());
        assertTrue(patch.errors.toString(),
                patch.errors.isEmpty());
        assertEquals(LainPatch.DEFAULT_SMALI_TARGET,
                patch.steps.get(1).target);
        assertTrue(patch.steps.get(1).targetDefaulted);
        LainPatch.Step step = patch.steps.get(0);
        assertTrue(step.regex);
        assertTrue(step.match, step.match.contains(
                "([A-Za-z_$][A-Za-z0-9_$]{2,})\\s*\\("));
        assertTrue(step.match.contains("[\\s\\S]*?"));
        // Compiles and applies.
        java.util.regex.Pattern.compile(step.match);
        String smali = ".method public isPremium()Z\n"
                + "    .locals 1\n    const/4 v0, 0x0\n"
                + "    return v0\n.end method\n";
        DexOverlayBuilder.ApplyResult result =
                DexOverlayBuilder.applyMatchReplace(smali, step);
        assertEquals(1, result.count);
        assertTrue(result.text.contains("isPremium"));
        assertTrue(result.text.contains("0x1"));
        // Anchor extraction over this pattern must not throw.
        java.util.List<java.util.List<String>> groups =
                DexOverlayBuilder.anchorGroups(step);
        assertFalse(groups.isEmpty());
        assertTrue(groups.toString().contains(".method"));
        // Bare ".smali" source resolves to the unique pack file.
        java.util.List<PatchNeeds.Need> needs = PatchNeeds.analyze(
                patch, java.util.Collections.singletonList(
                        "smali/com/patch/Helper.smali"));
        boolean resolved = false;
        for (PatchNeeds.Need need : needs) {
            if (need.kind == PatchNeeds.Kind.ADDED_SMALI
                    && need.status == PatchNeeds.Status.SUPPLIED
                    && need.description.contains("Helper.smali")) {
                resolved = true;
            }
        }
        assertTrue(needs.toString(), resolved);
    }

    @Test
    public void emptyTargetDefaultsAndAliasKeys() {
        // Build-74 screenshot case: one MATCH_REPLACE block had
        // no TARGET and showed as missing/unsupported while the
        // other wildcard steps were fine. It must default to
        // smali*/*.smali; FILE:/PATH: alias targets must parse.
        String text = "[MATCH_REPLACE]\n"
                + "MATCH:\n    const/4 v0, 0x0\n"
                + "REGEX:\n    false\n"
                + "REPLACE:\n    const/4 v0, 0x1\n"
                + "[/MATCH_REPLACE]\n"
                + "[MATCH_REPLACE]\n"
                + "FILE: smali/com/example/A.smali\n"
                + "MATCH:\n    nop\n"
                + "REGEX:\n    false\n"
                + "REPLACE:\n    return-void\n"
                + "[/MATCH_REPLACE]\n"
                + "[MATCH_REPLACE]\n"
                + "PATH=smali/com/example/B.smali\n"
                + "MATCH:\n    nop\n"
                + "REGEX:\n    false\n"
                + "REPLACE:\n    return-void\n"
                + "[/MATCH_REPLACE]\n"
                + "[MATCH_ASSIGN]\n"
                + "MATCH:\n    \"premium\"(\\w+)\n"
                + "REGEX:\n    true\n"
                + "ASSIGN:\n    VAR=${GROUP1}\n"
                + "[/MATCH_ASSIGN]\n";
        LainPatch patch = LainPatch.parse(text);
        assertTrue(patch.errors.toString(), patch.errors.isEmpty());
        assertEquals(4, patch.steps.size());
        assertEquals(LainPatch.DEFAULT_SMALI_TARGET,
                patch.steps.get(0).target);
        assertTrue(patch.steps.get(0).targetDefaulted);
        assertEquals("smali/com/example/A.smali",
                patch.steps.get(1).target);
        assertFalse(patch.steps.get(1).targetDefaulted);
        assertEquals("smali/com/example/B.smali",
                patch.steps.get(2).target);
        assertEquals(LainPatch.DEFAULT_SMALI_TARGET,
                patch.steps.get(3).target);
        assertTrue(patch.steps.get(3).targetDefaulted);
        // Overlay rule carries the defaulted wildcard target.
        boolean overlayDefaulted = false;
        for (LainPatch.Rule rule : patch.rules) {
            if (rule.kind == LainPatch.Kind.OVERLAY
                    && LainPatch.DEFAULT_SMALI_TARGET.equals(
                            rule.overlayTarget)) {
                overlayDefaulted = true;
            }
        }
        assertTrue(overlayDefaulted);
        // Needs: guest-checked smali overlay noting the default,
        // never missing/unsupported for the empty TARGET.
        java.util.List<PatchNeeds.Need> needs = PatchNeeds.analyze(
                patch, java.util.Collections.<String>emptyList());
        assertEquals(PatchNeeds.Kind.SMALI_OVERLAY,
                needs.get(0).kind);
        assertEquals(PatchNeeds.Status.GUEST_CHECK,
                needs.get(0).status);
        assertTrue(needs.get(0).detail,
                needs.get(0).detail.contains("defaulted to "
                        + LainPatch.DEFAULT_SMALI_TARGET));
        assertTrue(PatchNeeds.summary(needs),
                PatchNeeds.summary(needs).contains("0 missing"));
        assertTrue(PatchNeeds.summary(needs),
                PatchNeeds.summary(needs)
                        .contains("0 unsupported"));
    }

    @Test
    public void emptyMatchVariantsParse() {
        // Build-79 screenshot: one MATCH_REPLACE showed
        // "skipped: empty MATCH" unsupported. Variants that must
        // parse instead: pattern in REGEX:, FIND:/WITH: keys,
        // FROM:/TO:, bare shorthand, [FIND_REPLACE] section,
        // value after blank lines, empty MATCH = whole file.
        String text = "[MATCH_REPLACE]\n"
                + "TARGET: smali*/*.smali\n"
                + "REGEX: \\.method public isPremium\\(\\)Z\n"
                + "REPLACE: .method public isPremium()Z\\n"
                + "    const/4 v0, 0x1\\n    return v0\\n"
                + ".end method\n"
                + "[/MATCH_REPLACE]\n"
                + "[MATCH_REPLACE]\n"
                + "TARGET: smali/com/example/A.smali\n"
                + "FIND: const/4 v0, 0x0\n"
                + "WITH: const/4 v0, 0x1\n"
                + "[/MATCH_REPLACE]\n"
                + "[FIND_REPLACE]\n"
                + "TARGET: smali/com/example/B.smali\n"
                + "FROM: nop\n"
                + "TO: return-void\n"
                + "[/FIND_REPLACE]\n"
                + "[MATCH_REPLACE]\n"
                + "TARGET: smali*/*.smali\n"
                + "const/4 v1, 0x0 -> const/4 v1, 0x1\n"
                + "[/MATCH_REPLACE]\n"
                + "[MATCH_REPLACE]\n"
                + "TARGET: smali/com/example/C.smali\n"
                + "MATCH:\n\n\n    invoke-virtual {p0}, "
                + "Lcom/example/C;->load()V\n"
                + "REPLACE:\n    nop\n"
                + "[/MATCH_REPLACE]\n"
                + "[MATCH_REPLACE]\n"
                + "TARGET: res/layout/main.xml\n"
                + "REPLACE: <LinearLayout />\n"
                + "[/MATCH_REPLACE]\n"
                + "[MATCH_REPLACE]\n"
                + "NAME: labelOnly\n"
                + "[/MATCH_REPLACE]\n";
        LainPatch patch = LainPatch.parse(text);
        assertTrue(patch.errors.toString(), patch.errors.isEmpty());
        assertEquals(7, patch.steps.size());
        // REGEX: holds the pattern.
        assertTrue(patch.steps.get(0).regex);
        assertTrue(patch.steps.get(0).match,
                patch.steps.get(0).match.contains("isPremium"));
        // FIND:/WITH: aliases.
        assertEquals("const/4 v0, 0x0", patch.steps.get(1).match);
        assertEquals("const/4 v0, 0x1",
                patch.steps.get(1).replace);
        // [FIND_REPLACE] + FROM:/TO:.
        assertEquals("MATCH_REPLACE", patch.steps.get(2).type);
        assertEquals("nop", patch.steps.get(2).match);
        assertEquals("return-void", patch.steps.get(2).replace);
        // Bare shorthand.
        assertEquals("const/4 v1, 0x0", patch.steps.get(3).match);
        assertEquals("const/4 v1, 0x1",
                patch.steps.get(3).replace);
        // Value after blank lines.
        assertTrue(patch.steps.get(4).match,
                patch.steps.get(4).match.contains("invoke-virtual"));
        // Empty MATCH + concrete target = whole-file replace.
        assertTrue(patch.steps.get(5).matchWholeFile);
        assertTrue(patch.steps.get(5).regex);
        DexOverlayBuilder.ApplyResult whole =
                DexOverlayBuilder.applyMatchReplace(
                        "<OldLayout>text</OldLayout>",
                        patch.steps.get(5));
        assertEquals(1, whole.count);
        assertEquals("<LinearLayout />", whole.text);
        // Name-only block is a label, not an error.
        assertEquals("DUMMY", patch.steps.get(6).type);
        // Needs: nothing missing/unsupported for these.
        java.util.List<PatchNeeds.Need> needs = PatchNeeds.analyze(
                patch, java.util.Collections.<String>emptyList());
        assertTrue(PatchNeeds.summary(needs),
                PatchNeeds.summary(needs).contains("0 unsupported"));
    }

    @Test
    public void launcherTargetInsideMatchReplaceParses() {
        // Alert Dialog patch (build-79/80 screenshots): the
        // MATCH_REPLACE target is the pseudo-target
        // [LAUNCHER_ACTIVITIES] on the line after TARGET:.
        // It must be taken as the target value, not a new
        // section that orphans MATCH/REPLACE and leaves an
        // empty MATCH_REPLACE ("skipped: empty MATCH").
        // Closing [/SECTION] tags end blocks, never create
        // steps. Exact shape: 1 launcher edit + 4 ADD_FILES.
        String text = "[MATCH_REPLACE]\n"
                + "NAME:\n    Alert Dialog With Image View\n"
                + "TARGET:\n    [LAUNCHER_ACTIVITIES]\n"
                + "MATCH:\n"
                + "    (\\.method .* onCreate\\(Landroid/os/"
                + "Bundle;\\)V\\s+\\.locals \\d+)\n"
                + "REGEX:\n    true\n"
                + "REPLACE:\n"
                + "    ${GROUP1}\\n"
                + "    invoke-static {p0}, "
                + "LFirstRunModDialog;->show(Landroid/app/"
                + "Activity;)V\n"
                + "[/MATCH_REPLACE]\n"
                + "[ADD_FILES]\nSOURCE:\n"
                + "    FirstRunModDialog.smali\nTARGET:\n"
                + "    smali/FirstRunModDialog.smali\n"
                + "[/ADD_FILES]\n"
                + "[ADD_FILES]\nSOURCE:\n"
                + "    FirstRunModDialog$100000000.smali\n"
                + "TARGET:\n"
                + "    smali/FirstRunModDialog$100000000.smali\n"
                + "[/ADD_FILES]\n"
                + "[ADD_FILES]\nSOURCE:\n"
                + "    FirstRunModDialog$100000001.smali\n"
                + "TARGET:\n"
                + "    smali/FirstRunModDialog$100000001.smali\n"
                + "[/ADD_FILES]\n"
                + "[ADD_FILES]\nSOURCE:\n    frSplash.png\n"
                + "TARGET:\n    assets/frSplash.png\n"
                + "[/ADD_FILES]\n";
        LainPatch patch = LainPatch.parse(text);
        assertTrue(patch.errors.toString(), patch.errors.isEmpty());
        assertEquals(5, patch.steps.size());
        assertEquals("LAUNCHER_ACTIVITIES",
                patch.steps.get(0).type);
        assertTrue(patch.steps.get(0).regex);
        assertTrue(patch.steps.get(0).match,
                patch.steps.get(0).match.contains("onCreate"));
        assertTrue(patch.steps.get(0).replace,
                patch.steps.get(0).replace
                        .contains("${GROUP1}"));
        for (int i = 1; i < 5; i++) {
            assertEquals("ADD_FILES", patch.steps.get(i).type);
        }
        // Needs: no empty/unsupported step from closing tags.
        java.util.List<PatchNeeds.Need> needs = PatchNeeds.analyze(
                patch, java.util.Arrays.asList(
                        "FirstRunModDialog.smali",
                        "FirstRunModDialog$100000000.smali",
                        "FirstRunModDialog$100000001.smali",
                        "frSplash.png"));
        assertTrue(PatchNeeds.summary(needs),
                PatchNeeds.summary(needs)
                        .contains("0 unsupported"));
        // Closing-tag variants and stray closers create
        // no steps and no errors.
        LainPatch variants = LainPatch.parse(
                "[/MATCH_REPLACE]\n"
                + "[MATCH_REPLACE]\n"
                + "TARGET: smali/com/example/A.smali\n"
                + "MATCH: nop\nREPLACE: return-void\n"
                + "[/ MATCH_REPLACE]\n"
                + "[ADD_FILES]\nSOURCE: a.smali\n"
                + "TARGET: smali/a.smali\n"
                + "[END_ADD_FILES]\n"
                + "[//ADD_FILES]\n");
        assertTrue(variants.errors.toString(),
                variants.errors.isEmpty());
        assertEquals(2, variants.steps.size());
    }

    @Test
    public void overlayProgressPercentMonotonic() {
        assertEquals(0, DexOverlayBuilder.percentFor(0, 1000, 0));
        assertEquals(25, DexOverlayBuilder.percentFor(250, 1000, 0));
        // Never backwards, never 100 before done.
        assertEquals(25, DexOverlayBuilder.percentFor(100, 1000, 25));
        assertEquals(99, DexOverlayBuilder.percentFor(5000, 1000, 25));
        assertEquals(10, DexOverlayBuilder.percentFor(5, 0, 10));
    }

    @Test
    public void engineScriptParsesAndApplies() {
        String text = "set regexTimeoutMs 30000;\n"
                + "when package contains \"vpn\" {\n"
                + "  matchReplace(\"smali*/*.smali\", "
                + "\"const/4 v0, 0x0\", \"const/4 v0, 0x1\");\n"
                + "  returnConst(\"com.example.License#isPremium()Z\","
                + " true);\n"
                + "  enableUniversal(\"remove_ads\");\n"
                + "}\n"
                + "when package == \"com.other.app\" {\n"
                + "  disableUniversal(\"remove_tracking\");\n"
                + "}\n";
        EngineScript.Script script = EngineScript.parse(text);
        assertTrue(script.errors.toString(), script.errors.isEmpty());
        assertEquals(30000, script.regexTimeoutMs);
        // Matching guest: overlay step + runtime rule + universal on.
        assertEquals(1, EngineScript.overlaySteps(
                script, "free.vpn.app", 0).size());
        assertEquals(1, EngineScript.runtimeRules(
                script, "free.vpn.app", 0).size());
        assertTrue(EngineScript.universalIds(script,
                java.util.Collections.<String>emptyList(),
                "free.vpn.app", 0).contains("remove_ads"));
        // Non-matching guest: nothing applies.
        assertEquals(0, EngineScript.overlaySteps(
                script, "com.other.app", 0).size());
        assertFalse(EngineScript.universalIds(script,
                java.util.Arrays.asList("remove_tracking"),
                "com.other.app", 0).contains("remove_tracking"));
        // Validation reports bad syntax / unknown universal.
        assertFalse(EngineScript.validate(
                "when package contains vpn { }").get(0)
                .startsWith("\u2713"));
        assertTrue(EngineScript.validate(
                "enableUniversal(\"nope\");").get(0)
                .contains("unknown universal"));
        assertTrue(EngineScript.validate(
                EngineScript.DEFAULT_SCRIPT).get(0)
                .startsWith("\u2713"));
    }

    @Test
    public void binaryLayoutXmlRoundtripAndEdit() {
        // Build-79 screenshot case: MATCH_REPLACE on
        // res/layout*/*.xml showed unsupported/skipped. It must
        // decode binary AXML, edit, and re-encode with typed
        // values intact.
        String layout = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                + "<LinearLayout"
                + " xmlns:android=\"http://schemas.android.com/apk/res/android\""
                + " android:layout_width=\"match_parent\""
                + " android:layout_height=\"match_parent\""
                + " android:orientation=\"vertical\">\n"
                + "    <TextView android:id=\"@+id/title\""
                + " android:layout_width=\"wrap_content\""
                + " android:layout_height=\"wrap_content\""
                + " android:visibility=\"gone\""
                + " android:textSize=\"16sp\""
                + " android:text=\"Hello\" />\n"
                + "</LinearLayout>\n";
        ResourcePatch.Resolver resolver =
                new ResourcePatch.Resolver() {
                    @Override
                    public int resourceId(String type, String name) {
                        if ("id".equals(type)
                                && "title".equals(name)) {
                            return 0x7f0a0001;
                        }
                        if ("layout".equals(type)
                                && "main".equals(name)) {
                            return 0x7f0b0002;
                        }
                        return 0;
                    }

                    @Override
                    public String resourceName(int id) {
                        if (id == 0x7f0a0001) return "@id/title";
                        if (id == 0x7f0b0002) return "@layout/main";
                        return null;
                    }
                };
        java.util.List<String> log = new java.util.ArrayList<>();
        byte[] binary = ResourcePatch.encode(
                ResourcePatch.parseText(layout), null, resolver, log);
        assertTrue(ResourcePatch.isBinaryXml(binary));
        ResourcePatch.Doc decoded =
                ResourcePatch.parse(binary, resolver);
        String text = ResourcePatch.decodeToText(decoded);
        assertTrue(text, text.contains("android:visibility=\"gone\""));
        assertTrue(text, text.contains(
                "android:layout_width=\"match_parent\""));
        assertTrue(text, text.contains("android:textSize=\"16sp\""));
        assertTrue(text, text.contains("android:text=\"Hello\""));
        // Edit like a patch would, re-encode preserving typed
        // values of unchanged attributes.
        String edited = text.replace("android:visibility=\"gone\"",
                "android:visibility=\"visible\"")
                .replace("android:textSize=\"16sp\"",
                        "android:textSize=\"24sp\"");
        byte[] reencoded = ResourcePatch.encode(
                ResourcePatch.parseText(edited), decoded, resolver,
                log);
        ResourcePatch.Doc reparsed =
                ResourcePatch.parse(reencoded, resolver);
        ResourcePatch.Element textView =
                (ResourcePatch.Element) reparsed.root.children.get(0);
        assertEquals(0, textView.attr("visibility").data);
        assertEquals("visible", textView.attr("visibility").text);
        assertEquals("24sp", textView.attr("textSize").text);
        assertEquals(0x7f0a0001, textView.attr("id").data);
        assertEquals(-1, reparsed.root.attr("layout_width").data);
        assertEquals("Hello", textView.attr("text").text);
        // Glob from the screenshot.
        assertTrue(ResourcePatch.globMatches("res/layout*/*.xml",
                "res/layout/activity_main.xml"));
        assertTrue(ResourcePatch.globMatches("res/layout*/*.xml",
                "res/layout-land/activity_main.xml"));
        assertFalse(ResourcePatch.globMatches("res/layout*/*.xml",
                "res/drawable/icon.xml"));
    }

    @Test
    public void overlayArscRedefinesGuestEntry() {
        // Guest arsc built with the same writer, then parsed back:
        // the overlay must redefine the same ID/config/path.
        ResourcePatch.Entry guest = new ResourcePatch.Entry();
        guest.packageId = 0x7f;
        guest.packageName = "com.example.app";
        guest.typeId = 11;
        guest.typeName = "layout";
        guest.entryId = 3;
        guest.keyName = "activity_main";
        guest.config = new byte[64];
        java.nio.ByteBuffer.wrap(guest.config)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(64);
        guest.dataType = ResourcePatch.TYPE_STRING;
        guest.stringValue = "res/layout/activity_main.xml";
        ResourcePatch.Arsc emptyGuest = new ResourcePatch.Arsc();
        emptyGuest.typeNames.put(0x7f,
                new java.util.LinkedHashMap<Integer, String>());
        emptyGuest.typeNames.get(0x7f).put(11, "layout");
        byte[] arscBytes = ResourcePatch.buildOverlayArsc(
                java.util.Collections.singletonList(
                        new ResourcePatch.OverlayEntry(guest)),
                emptyGuest);
        ResourcePatch.Arsc parsed =
                ResourcePatch.parseArsc(arscBytes);
        assertEquals(1, parsed.entries.size());
        ResourcePatch.Entry entry = parsed.entries.get(0);
        assertEquals(0x7f0b0003, entry.resourceId());
        assertEquals("layout", entry.typeName);
        assertEquals("activity_main", entry.keyName);
        assertEquals("res/layout/activity_main.xml",
                entry.stringValue);
        assertEquals(entry, parsed.byPath.get(
                "res/layout/activity_main.xml"));
        assertEquals(0x7f0b0003,
                parsed.resourceId("layout", "activity_main"));
        assertEquals("@layout/activity_main",
                parsed.resourceName(0x7f0b0003));
    }

    @Test
    public void valuesDecodeEditEncode() {
        ResourcePatch.Entry string = new ResourcePatch.Entry();
        string.packageId = 0x7f;
        string.packageName = "com.example.app";
        string.typeId = 14;
        string.typeName = "string";
        string.entryId = 0;
        string.keyName = "app_name";
        string.config = new byte[64];
        java.nio.ByteBuffer.wrap(string.config)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(64);
        string.dataType = ResourcePatch.TYPE_STRING;
        string.stringValue = "Old Name";
        ResourcePatch.Entry color = new ResourcePatch.Entry();
        color.packageId = 0x7f;
        color.packageName = "com.example.app";
        color.typeId = 6;
        color.typeName = "color";
        color.entryId = 1;
        color.keyName = "primary";
        color.config = string.config;
        color.dataType = 0x1c;
        color.data = 0xff112233;
        ResourcePatch.Arsc arsc = new ResourcePatch.Arsc();
        arsc.entries.add(string);
        arsc.entries.add(color);
        String text = ResourcePatch.decodeValues(arsc,
                "res/values/strings.xml");
        assertTrue(text, text.contains(
                "<string name=\"app_name\">Old Name</string>"));
        assertFalse(text, text.contains("primary"));
        java.util.List<String> log = new java.util.ArrayList<>();
        java.util.List<ResourcePatch.OverlayEntry> changed =
                ResourcePatch.encodeValues(arsc,
                        "res/values/strings.xml",
                        text.replace("Old Name", "New Name"), log);
        assertEquals(1, changed.size());
        assertEquals("New Name", changed.get(0).stringValue);
        assertEquals(string, changed.get(0).guest);
        // Unchanged values produce no overlay entries.
        assertTrue(ResourcePatch.encodeValues(arsc,
                "res/values/strings.xml", text, log).isEmpty());
    }

    @Test
    public void layoutNeedsAreNotUnsupported() {
        String text = "[MATCH_REPLACE]\n"
                + "TARGET:\n    res/layout*/*.xml\n"
                + "MATCH:\n    android:visibility=\"gone\"\n"
                + "REGEX:\n    false\n"
                + "REPLACE:\n    android:visibility=\"visible\"\n"
                + "[/MATCH_REPLACE]\n"
                + "[MATCH_REPLACE]\n"
                + "TARGET:\n    res/values/strings.xml\n"
                + "MATCH:\n    Old\n"
                + "REGEX:\n    false\n"
                + "REPLACE:\n    New\n"
                + "[/MATCH_REPLACE]\n";
        LainPatch patch = LainPatch.parse(text);
        java.util.List<PatchNeeds.Need> needs = PatchNeeds.analyze(
                patch, java.util.Collections.<String>emptyList());
        assertEquals(2, needs.size());
        assertEquals(PatchNeeds.Kind.RESOURCES, needs.get(0).kind);
        assertEquals(PatchNeeds.Status.GUEST_CHECK,
                needs.get(0).status);
        assertEquals("res/layout*/*.xml",
                needs.get(0).guestEntryPattern);
        assertEquals(PatchNeeds.Status.GUEST_CHECK,
                needs.get(1).status);
        assertTrue(PatchNeeds.summary(needs),
                PatchNeeds.summary(needs)
                        .contains("0 unsupported"));
        java.util.Set<String> entries = new java.util.HashSet<>(
                java.util.Collections.singletonList(
                        "res/layout/activity_main.xml"));
        PatchNeeds.checkGuest(needs, null, entries);
        assertEquals(PatchNeeds.Status.SUPPLIED,
                needs.get(0).status);
        assertTrue(PatchNeeds.stepsToSkip(needs).isEmpty());
    }

    @Test
    public void editorImportExtractsZipAndRejectsBinary()
            throws Exception {
        java.io.ByteArrayOutputStream zipBytes =
                new java.io.ByteArrayOutputStream();
        java.util.zip.ZipOutputStream zip =
                new java.util.zip.ZipOutputStream(zipBytes);
        zip.putNextEntry(new java.util.zip.ZipEntry(
                "FirstRunModDialog.smali"));
        zip.write(".class public LFirstRunModDialog;\n"
                .getBytes("UTF-8"));
        zip.closeEntry();
        zip.putNextEntry(new java.util.zip.ZipEntry("patch.txt"));
        zip.write(("[PACKAGE]\ncom.example.app\n"
                + "[LAUNCHER_ACTIVITIES]\nMATCH:\n    x\n"
                + "REPLACE:\n    y\n").getBytes("UTF-8"));
        zip.closeEntry();
        zip.putNextEntry(new java.util.zip.ZipEntry("frSplash.png"));
        zip.write(new byte[]{(byte) 0x89, 'P', 'N', 'G', 0, 1, 2});
        zip.closeEntry();
        zip.close();

        assertTrue(PatchStore.isZipPack(zipBytes.toByteArray()));
        PatchStore.EditorImport imported =
                PatchStore.extractEditorText(zipBytes.toByteArray());
        assertTrue(imported.fromZipPack);
        assertTrue(imported.text, imported.text.contains("[PACKAGE]"));
        assertEquals(2, imported.packFiles.size());
        assertTrue(imported.packFiles.toString(),
                imported.packFiles.contains("FirstRunModDialog.smali"));
        assertTrue(imported.packFiles.contains("frSplash.png"));

        // The screenshot bug: zip bytes must never decode as text.
        boolean rejected = false;
        try {
            PatchStore.decodeTextImport(
                    zipBytes.toByteArray(), "Engine script");
        } catch (java.io.IOException e) {
            rejected = e.getMessage().contains("zip pack");
        }
        assertTrue(rejected);

        // Other binary (invalid UTF-8 / NULs) is rejected too.
        rejected = false;
        try {
            PatchStore.extractEditorText(
                    new byte[]{0x7F, 'E', 'L', 'F', 0, 1, (byte) 0xFF});
        } catch (java.io.IOException e) {
            rejected = e.getMessage().contains("binary");
        }
        assertTrue(rejected);

        // Plain text still imports as-is; empty script is valid.
        PatchStore.EditorImport plain = PatchStore.extractEditorText(
                "log(\"hi\");\n".getBytes("UTF-8"));
        assertFalse(plain.fromZipPack);
        assertEquals("log(\"hi\");\n", plain.text);
        PatchStore.requireText("", "Engine script");
        assertTrue(EngineScript.validate(
                new String(zipBytes.toByteArray(), "ISO-8859-1"))
                .get(0).startsWith("✗"));
    }

    @Test
    public void missingFileAddOptionsAndSupply() throws Exception {
        // The frSplash.png case: ADD_FILES source missing from the
        // pack, plus a MATCH_REPLACE target the guest does not have.
        String text = "[PACKAGE]\n*\n"
                + "[ADD_FILES]\nSOURCE:\n    frSplash.png\n"
                + "TARGET:\n    assets/frSplash.png\n[/ADD_FILES]\n"
                + "[MATCH_REPLACE]\n"
                + "TARGET:\n    smali/com/example/Gone.smali\n"
                + "MATCH:\n    nop\nREGEX:\n    false\n"
                + "REPLACE:\n    return-void\n[/MATCH_REPLACE]\n";
        LainPatch patch = LainPatch.parse(text);
        java.util.List<PatchNeeds.Need> needs = PatchNeeds.analyze(
                patch, java.util.Collections.<String>emptyList());
        // Missing source is an add-file option immediately.
        java.util.List<String> options =
                PatchNeeds.addFileOptions(needs);
        assertEquals(1, options.size());
        assertTrue(options.get(0), options.get(0).contains(
                "frSplash.png\tsource\tfrSplash.png"
                        + "\tassets/frSplash.png"));
        // Missing guest target becomes one after the guest check.
        PatchNeeds.checkGuest(needs,
                new java.util.HashSet<String>(),
                new java.util.HashSet<String>());
        options = PatchNeeds.addFileOptions(needs);
        assertEquals(2, options.size());
        assertTrue(options.toString(), options.get(1).contains(
                "smali/com/example/Gone.smali\ttarget"
                        + "\tGone.smali"
                        + "\tsmali/com/example/Gone.smali"));

        // Supplying the source stores it under the exact name the
        // step references; supplying the target also appends an
        // ADD_FILES step for it.
        java.io.File dir = java.nio.file.Files.createTempDirectory(
                "lainpatch-addfile").toFile();
        java.nio.file.Files.write(
                new java.io.File(dir, "patch.txt").toPath(),
                text.getBytes("UTF-8"));
        String status = PatchStore.addSuppliedFile(dir, "source",
                "frSplash.png", "assets/frSplash.png",
                new java.io.ByteArrayInputStream(
                        new byte[]{(byte) 0x89, 'P', 'N', 'G'}),
                "my-splash.png");
        assertTrue(status, status.contains("frSplash.png"));
        assertTrue(new java.io.File(dir, "files/frSplash.png")
                .isFile());
        status = PatchStore.addSuppliedFile(dir, "target",
                "Gone.smali", "smali/com/example/Gone.smali",
                new java.io.ByteArrayInputStream(
                        ".class public Lcom/example/Gone;\n"
                                .getBytes("UTF-8")),
                "Gone.smali");
        assertTrue(status, status.contains("ADD_FILES"));
        assertTrue(new java.io.File(dir, "files/Gone.smali")
                .isFile());
        String updated = new String(java.nio.file.Files.readAllBytes(
                new java.io.File(dir, "patch.txt").toPath()), "UTF-8");
        LainPatch reparsed = LainPatch.parse(updated);
        int addSteps = 0;
        for (LainPatch.Step step : reparsed.steps) {
            if ("ADD_FILES".equals(step.type)) addSteps++;
        }
        assertEquals(2, addSteps);
        // Now both needs are supplied: source in pack, target
        // class supplied by the added smali.
        java.util.List<PatchNeeds.Need> after = PatchNeeds.analyze(
                reparsed, java.util.Arrays.asList(
                        "frSplash.png", "Gone.smali"));
        PatchNeeds.checkGuest(after,
                new java.util.HashSet<String>(),
                new java.util.HashSet<String>());
        assertTrue(PatchNeeds.addFileOptions(after).isEmpty());
        assertTrue(PatchNeeds.summary(after).contains("0 missing"));
        // Path escape is refused.
        boolean rejected = false;
        try {
            PatchStore.addSuppliedFile(dir, "source", "../evil.png",
                    "", new java.io.ByteArrayInputStream(
                            new byte[]{1}), "evil.png");
        } catch (java.io.IOException e) {
            rejected = true;
        }
        assertTrue(rejected);
    }

    @Test
    public void customUniversalAndNeedsControlParse() {
        String text = "set needsDetection off;\n"
                + "set skipMissingSteps off;\n"
                + "set strictNeeds on;\n"
                + "universal \"my_patch\" \"My Patch\" {\n"
                + "  description \"mine\";\n"
                + "  needsClass \"com.example.Sdk\";\n"
                + "  hookNop \"com.example.Ads#show\";\n"
                + "  hookReturn \"com.example.License#isValid\" true;\n"
                + "  matchReplace(\"smali*/*.smali\", \"a\", \"b\");\n"
                + "  manifestReplace(\"x\", \"y\");\n"
                + "  addFile(\"assets/my.txt\", \"hi\\n\");\n"
                + "  returnConst(\"com.example.App#pro()Z\", true);\n"
                + "}\n"
                + "enableUniversal(\"my_patch\");\n"
                + "enableUniversal(\"remove_license_check\");\n";
        EngineScript.Script script = EngineScript.parse(text);
        assertTrue(script.errors.toString(), script.errors.isEmpty());
        assertEquals(0, script.needsDetection);
        assertEquals(0, script.skipMissingSteps);
        assertEquals(1, script.strictNeeds);
        assertEquals(1, script.customUniversals.size());
        UniversalPatch.Definition def =
                script.customUniversals.get(0).definition();
        assertEquals("My Patch", def.title);
        assertTrue(def.hasOverlayNeeds());
        assertEquals(2, def.customHooks.size());
        assertEquals("returnTrue", def.customHooks.get(1)[2]);
        // Universal-scoped overlay actions do not leak top-level.
        assertEquals(0, EngineScript.overlaySteps(
                script, "com.example.app", 0).size());
        // Runtime rule applies only when universal enabled.
        assertEquals(1, EngineScript.runtimeRules(script,
                "com.example.app", 0,
                java.util.Arrays.asList("my_patch")).size());
        assertEquals(0, EngineScript.runtimeRules(script,
                "com.example.app", 0,
                java.util.Collections.<String>emptyList()).size());
        // New built-in catalog ids exist.
        for (String id : new String[]{"remove_license_check",
                "remove_signature_check", "hide_root",
                "emulate_purchases", "disable_cert_pinning",
                "allow_backup", "debuggable",
                "remove_integrity_check"}) {
            assertTrue(id, UniversalPatch.byId(id) != null);
        }
        assertTrue(UniversalPatch.ALLOW_BACKUP.hasOverlayNeeds());
    }

    @Test
    public void revancedBundleTranslatesDeclarativeParts()
            throws Exception {
        java.io.ByteArrayOutputStream bos =
                new java.io.ByteArrayOutputStream();
        java.util.zip.ZipOutputStream zip =
                new java.util.zip.ZipOutputStream(bos);
        zip.putNextEntry(new java.util.zip.ZipEntry("patches.json"));
        zip.write(("[{\"name\":\"Hide ads\",\"description\":\"x\","
                + "\"compatiblePackages\":[{\"name\":"
                + "\"com.example.app\",\"versions\":[\"1.0\"]}]},"
                + "{\"name\":\"SponsorBlock\"}]")
                .getBytes("UTF-8"));
        zip.closeEntry();
        zip.putNextEntry(new java.util.zip.ZipEntry("classes.dex"));
        zip.write(new byte[]{0x64, 0x65, 0x78, 0x0a});
        zip.closeEntry();
        zip.putNextEntry(new java.util.zip.ZipEntry(
                "extensions/shared.rve"));
        zip.write(new byte[]{0x64, 0x65, 0x78, 0x0a, 1});
        zip.closeEntry();
        zip.putNextEntry(new java.util.zip.ZipEntry(
                "assets/hello.txt"));
        zip.write("hi".getBytes("UTF-8"));
        zip.closeEntry();
        zip.close();
        byte[] bundle = bos.toByteArray();
        assertTrue(RevancedBundle.isBundle(bundle, "patches.mpp"));
        RevancedBundle.Converted converted = RevancedBundle.convert(
                bundle, "patches.mpp", "com.example.app");
        assertTrue(converted.patches.toString(),
                converted.patches.contains("Hide ads"));
        assertTrue(converted.compatiblePackages
                .contains("com.example.app"));
        assertEquals(0, converted.unsupportedPatches);
        assertEquals(2, converted.translatedSteps);
        assertTrue(converted.patchText.contains("embedded Morphe Patcher"));
        assertTrue(converted.files.containsKey("extensions/shared.rve.dex")
                || converted.files.containsKey("extensions/shared.dex"));
        LainPatch parsed = LainPatch.parse(converted.patchText);
        assertEquals(2, parsed.steps.size());
    }

    @Test
    public void patchRegistryParsesBundles() {
        String json = "{\"data\":["
                + "{\"version\":\"v1.7.0\",\"ecosystem\":\"morphe\","
                + "\"bundle_type\":\"Morphe:V1\","
                + "\"download_url\":\"https://github.com/KyVexo/"
                + "farotv-patches/releases/download/v1.7.0/"
                + "patches-1.7.0.mpp\","
                + "\"file_hash\":\"abc123\",\"patch_count\":9,"
                + "\"metadata_status\":\"verified\","
                + "\"is_prerelease\":false,"
                + "\"packages\":[\"com.google.android.youtube.tv\"],"
                + "\"source\":{\"url\":\"https://github.com/KyVexo/"
                + "farotv-patches\",\"namespace\":\"KyVexo\","
                + "\"repo\":\"farotv-patches\","
                + "\"source_metadatum\":{\"repo_description\":"
                + "\"FaroTV patches\"}}},"
                // Older release of same source: deduped away.
                + "{\"version\":\"v1.6.0\",\"ecosystem\":\"morphe\","
                + "\"download_url\":\"https://github.com/KyVexo/"
                + "farotv-patches/releases/download/v1.6.0/"
                + "patches-1.6.0.mpp\","
                + "\"source\":{\"url\":\"https://github.com/KyVexo/"
                + "farotv-patches\"}},"
                // Reseam / non-bundle download: filtered out.
                + "{\"version\":\"v2\",\"ecosystem\":\"reseam\","
                + "\"download_url\":\"https://example.com/p.json\","
                + "\"source\":{\"url\":\"https://example.com/x\"}}"
                + "],\"total\":3}";
        java.util.List<PatchRegistry.Bundle> bundles =
                PatchRegistry.parseBundles(json);
        assertEquals(1, bundles.size());
        PatchRegistry.Bundle bundle = bundles.get(0);
        assertEquals("KyVexo/farotv-patches", bundle.sourceName);
        assertEquals("v1.7.0", bundle.version);
        assertEquals(9, bundle.patchCount);
        assertEquals("patches-1.7.0.mpp", bundle.fileName());
        assertTrue(bundle.subtitle().contains("Morphe"));
        assertTrue(bundle.subtitle().contains(
                "https://github.com/KyVexo/farotv-patches"));
    }

    @Test
    public void corruptedPatchAutoRepairAndQuarantine()
            throws Exception {
        // Bundle saved as patch.txt (zip-as-text): regenerates.
        java.io.ByteArrayOutputStream bos =
                new java.io.ByteArrayOutputStream();
        java.util.zip.ZipOutputStream zip =
                new java.util.zip.ZipOutputStream(bos);
        zip.putNextEntry(new java.util.zip.ZipEntry(
                "patches-list.json"));
        zip.write(("{\"version\":\"0.8.0\",\"patches\":[{"
                + "\"name\":\"Hide ads\",\"description\":\"x\","
                + "\"default\":true,\"compatiblePackages\":[{"
                + "\"packageName\":\"com.zhiliaoapp.musically\","
                + "\"name\":\"TikTok\",\"targets\":[]}]}]}")
                .getBytes("UTF-8"));
        zip.closeEntry();
        zip.putNextEntry(new java.util.zip.ZipEntry("classes.dex"));
        zip.write(new byte[]{0x64, 0x65, 0x78, 0x0a});
        zip.closeEntry();
        zip.close();
        java.io.File dir = java.nio.file.Files.createTempDirectory(
                "lainpatch-repair").toFile();
        java.io.File patchDir = new java.io.File(dir,
                "0/com.zhiliaoapp.musically/patches-0-8-0-dev-1");
        patchDir.mkdirs();
        java.nio.file.Files.write(
                new java.io.File(patchDir, "patch.txt").toPath(),
                bos.toByteArray());
        java.util.Properties props = new java.util.Properties();
        props.setProperty("name", "patches-0.8.0-dev.1");
        props.setProperty("author", "Morphe bundle");
        props.setProperty("sourceName", "patches-0.8.0-dev.1.mpp");
        try (java.io.FileOutputStream out =
                     new java.io.FileOutputStream(
                             new java.io.File(patchDir,
                                     "meta.properties"))) {
            props.store(out, "test");
        }
        PatchStore.PatchInfo info = new PatchStore.PatchInfo();
        info.dir = patchDir;
        info.name = "patches-0.8.0-dev.1";
        LainPatch repaired = PatchStore.loadPatch(info);
        assertFalse(info.needsReimport);
        assertTrue(info.repairStatus, info.repairStatus
                .contains("auto-repaired"));
        assertTrue(info.declaredPatches.toString(),
                info.declaredPatches.contains("Hide ads"));
        assertEquals("bundle.mpp", info.bundleFile);
        assertTrue(new java.io.File(patchDir,
                "files/bundle.mpp").isFile());
        String text = new String(java.nio.file.Files.readAllBytes(
                new java.io.File(patchDir, "patch.txt").toPath()),
                "UTF-8");
        assertTrue(text, text.contains("Hide ads"));
        assertTrue(repaired.steps.size() >= 1);
        boolean quarantined = false;
        for (java.io.File f : patchDir.listFiles()) {
            if (f.getName().startsWith("patch.txt.corrupt-")) {
                quarantined = true;
            }
        }
        assertTrue(quarantined);

        // Binary with no bundle/pack to regenerate from:
        // quarantined placeholder, needsReimport, no throw.
        java.io.File dir2 = new java.io.File(dir,
                "0/com.example.app/broken");
        dir2.mkdirs();
        java.nio.file.Files.write(
                new java.io.File(dir2, "patch.txt").toPath(),
                new byte[]{0x7F, 'E', 'L', 'F', 0, 1, (byte) 0xFF});
        PatchStore.PatchInfo info2 = new PatchStore.PatchInfo();
        info2.dir = dir2;
        info2.name = "broken";
        LainPatch placeholder = PatchStore.loadPatch(info2);
        assertTrue(info2.needsReimport);
        assertTrue(info2.repairStatus, info2.repairStatus
                .contains("Re-import"));
        assertTrue(placeholder.steps.isEmpty());
        // Second load (placeholder text) stays flagged.
        PatchStore.PatchInfo info3 = new PatchStore.PatchInfo();
        info3.dir = dir2;
        PatchStore.loadPatch(info3);
        assertTrue(info3.needsReimport);
    }

    @Test
    public void morpheNamesFromDexClasses() throws Exception {
        // Minimal dex string table with patch class descriptors.
        String[] strings = {
                "Lapp/morphe/patches/HideAdsPatch;",
                "Lapp/morphe/patches/SponsorBlockPatch;",
                "Lapp/morphe/patches/shared/BasePatch;",
                "Ljava/lang/String;"};
        java.io.ByteArrayOutputStream dex =
                new java.io.ByteArrayOutputStream();
        byte[] header = new byte[0x70];
        header[0] = 'd'; header[1] = 'e'; header[2] = 'x';
        header[3] = '\n';
        int stringIdsOff = 0x70;
        int dataOff = stringIdsOff + strings.length * 4;
        putLe32(header, 0x38, strings.length);
        putLe32(header, 0x3c, stringIdsOff);
        dex.write(header);
        java.io.ByteArrayOutputStream data =
                new java.io.ByteArrayOutputStream();
        for (String value : strings) {
            byte[] id = new byte[4];
            putLe32(id, 0, dataOff + data.size());
            dex.write(id);
            data.write(value.length());
            data.write(value.getBytes("UTF-8"));
            data.write(0);
        }
        dex.write(data.toByteArray());
        java.util.List<String> names = RevancedBundle
                .patchNamesFromDex(java.util.Collections
                        .singletonList(dex.toByteArray()));
        assertTrue(names.toString(), names.contains("Hide ads"));
        assertTrue(names.toString(),
                names.contains("Sponsor block"));
        assertEquals(2, names.size());
    }

    @Test
    public void morpheManifestGuestApkSplitDir() throws Exception {
        // Split guests stage base+splits in a directory; the
        // original manifest must come from base.apk inside it,
        // not from opening the directory as a zip.
        java.io.File dir = java.nio.file.Files
                .createTempDirectory("morphe-modules").toFile();
        java.io.File base = new java.io.File(dir, "base.apk");
        java.io.File split = new java.io.File(dir, "split_config.apk");
        assertTrue(base.createNewFile());
        assertTrue(split.createNewFile());
        assertEquals(base, MorpheOverlay.manifestGuestApk(dir));
        assertEquals(base, MorpheOverlay.manifestGuestApk(base));
        assertEquals(null, MorpheOverlay.manifestGuestApk(
                new java.io.File(dir, "missing")));
        base.delete();
        split.delete();
        dir.delete();
    }

    private static void putLe32(byte[] out, int offset, int value) {
        out[offset] = (byte) value;
        out[offset + 1] = (byte) (value >> 8);
        out[offset + 2] = (byte) (value >> 16);
        out[offset + 3] = (byte) (value >> 24);
    }

    @Test
    public void logCollectorRedactsSecrets() {
        String out = LogCollector.redact(
                "token=abc123 password: hunter2 "
                        + "ghp_1234567890abcdefghij1234567890 "
                        + "Bearer abcdefghijklmnop "
                        + "https://user:pass@example.com/x "
                        + "package=com.example.app");
        assertFalse(out, out.contains("abc123"));
        assertFalse(out, out.contains("hunter2"));
        assertFalse(out, out.contains("ghp_"));
        assertFalse(out, out.contains("abcdefghijklmnop"));
        assertFalse(out, out.contains("user:pass"));
        assertTrue(out, out.contains("com.example.app"));
        assertTrue(LogCollector.githubIssueUrl("s", "body")
                .startsWith("https://github.com/Itsbxi/"
                        + "Blacks-BlackBox/issues/new?title="));
    }
}

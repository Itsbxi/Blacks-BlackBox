package top.niunaijun.blackbox.core.xposed;

import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;

public class VirtualSuCommandTest {
    @Test
    public void preservesCommandAndOptionalArguments() {
        assertArrayEquals(
                new String[]{"sh", "-c", "id; echo ok", "arg0"},
                VirtualSuCommand.toShellArguments(
                        new String[]{"su", "-c", "id; echo ok", "arg0"}));
    }

    @Test
    public void acceptsUserAndMountMasterCompatibilityFlags() {
        assertArrayEquals(
                new String[]{"sh", "-c", "id"},
                VirtualSuCommand.toShellArguments(
                        new String[]{"su", "--mount-master", "root", "-c", "id"}));
    }

    @Test
    public void reportsUnsupportedOptionsWithExitCodeTwo() {
        String[] result = VirtualSuCommand.toShellArguments(new String[]{"su", "--unknown"});
        assertArrayEquals(new String[]{"sh", "-c",
                "echo 'su: unsupported option: --unknown' >&2; exit 2"}, result);
    }

    @Test
    public void supportsVersionAndInteractiveShell() {
        assertArrayEquals(new String[]{"sh", "-c",
                "echo 'VirtualRoot su compatibility shim'"},
                VirtualSuCommand.toShellArguments(new String[]{"su", "-V"}));
        assertArrayEquals(new String[]{"sh"},
                VirtualSuCommand.toShellArguments(new String[]{"su"}));
    }
}

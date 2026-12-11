package io.github.libxposed.api;

import static org.junit.Assert.assertEquals;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import java.lang.reflect.Method;

import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public class HookBackendInstrumentedTest {
    @Test
    public void interceptsAndUnhooksAnArtMethod() throws Throwable {
        XposedInterface framework = new ModuleXposedInterface("test.module", null, 0, "test.target");
        Sample target = new Sample();
        Method invocation = Sample.class.getDeclaredMethod("value", int.class);
        XposedInterface.HookHandle handle = framework.hook(invocation)
                .intercept(chain -> (Integer) chain.getArg(0) + 41);
        try {
            assertEquals(42, invocation.invoke(target, 1));
        } finally {
            handle.unhook();
        }
        assertEquals(2, invocation.invoke(target, 1));
    }

    public static final class Sample {
        public int value(int input) {
            return input + 1;
        }
    }
}

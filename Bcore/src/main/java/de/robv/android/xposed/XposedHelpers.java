package de.robv.android.xposed;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.Map;

public final class XposedHelpers {
    private static final Map<Class<?>, Class<?>> PRIMITIVE_WRAPPERS = new HashMap<>();

    static {
        PRIMITIVE_WRAPPERS.put(boolean.class, Boolean.class);
        PRIMITIVE_WRAPPERS.put(byte.class, Byte.class);
        PRIMITIVE_WRAPPERS.put(char.class, Character.class);
        PRIMITIVE_WRAPPERS.put(short.class, Short.class);
        PRIMITIVE_WRAPPERS.put(int.class, Integer.class);
        PRIMITIVE_WRAPPERS.put(long.class, Long.class);
        PRIMITIVE_WRAPPERS.put(float.class, Float.class);
        PRIMITIVE_WRAPPERS.put(double.class, Double.class);
    }

    private XposedHelpers() {}

    public static Class<?> findClass(String className, ClassLoader classLoader) {
        if (className == null) throw new IllegalArgumentException("Class name is required");
        try {
            return Class.forName(className, false, classLoader);
        } catch (ClassNotFoundException e) {
            throw new ClassNotFoundError(className, e);
        }
    }

    public static Class<?> findClassIfExists(String className, ClassLoader classLoader) {
        try {
            return findClass(className, classLoader);
        } catch (ClassNotFoundError ignored) {
            return null;
        }
    }

    public static Method findMethodExact(Class<?> clazz, String methodName, Object... parameterTypes) {
        if (clazz == null || methodName == null) {
            throw new IllegalArgumentException("Class and method name are required");
        }
        try {
            Method method = clazz.getDeclaredMethod(methodName, resolveParameterTypes(parameterTypes, clazz.getClassLoader()));
            method.setAccessible(true);
            return method;
        } catch (NoSuchMethodException e) {
            throw new NoSuchMethodError(clazz.getName() + "#" + methodName);
        }
    }

    public static Method findMethodExact(
            String className, ClassLoader classLoader, String methodName, Object... parameterTypes) {
        return findMethodExact(findClass(className, classLoader), methodName, parameterTypes);
    }

    public static Method findMethodExactIfExists(
            Class<?> clazz, String methodName, Object... parameterTypes) {
        try {
            return findMethodExact(clazz, methodName, parameterTypes);
        } catch (NoSuchMethodError ignored) {
            return null;
        }
    }

    public static Method findMethodBestMatch(
            Class<?> clazz, String methodName, Class<?>... parameterTypes) {
        if (clazz == null || methodName == null) {
            throw new IllegalArgumentException("Class and method name are required");
        }
        try {
            return findMethodExact(clazz, methodName, (Object[]) parameterTypes);
        } catch (NoSuchMethodError ignored) {
            for (Class<?> current = clazz; current != null; current = current.getSuperclass()) {
                for (Method method : current.getDeclaredMethods()) {
                    if (method.getName().equals(methodName)
                            && isCompatible(method.getParameterTypes(), parameterTypes)) {
                        method.setAccessible(true);
                        return method;
                    }
                }
            }
            throw new NoSuchMethodError(clazz.getName() + "#" + methodName);
        }
    }

    public static XC_MethodHook.Unhook findAndHookMethod(
            Class<?> clazz, String methodName, Object... parameterTypesAndCallback) {
        Object[] types = splitTypesAndCallback(parameterTypesAndCallback);
        XC_MethodHook callback = (XC_MethodHook) parameterTypesAndCallback[parameterTypesAndCallback.length - 1];
        return XposedBridge.hookMethod(
                findMethodExact(clazz, methodName, types), callback);
    }

    public static XC_MethodHook.Unhook findAndHookMethod(
            String className, ClassLoader classLoader, String methodName, Object... parameterTypesAndCallback) {
        return findAndHookMethod(
                findClass(className, classLoader), methodName, parameterTypesAndCallback);
    }

    public static Constructor<?> findConstructorExact(Class<?> clazz, Object... parameterTypes) {
        if (clazz == null) throw new IllegalArgumentException("Class is required");
        try {
            Constructor<?> constructor = clazz.getDeclaredConstructor(
                    resolveParameterTypes(parameterTypes, clazz.getClassLoader()));
            constructor.setAccessible(true);
            return constructor;
        } catch (NoSuchMethodException e) {
            throw new NoSuchMethodError(clazz.getName() + "#<init>");
        }
    }

    public static Constructor<?> findConstructorExact(
            String className, ClassLoader classLoader, Object... parameterTypes) {
        return findConstructorExact(findClass(className, classLoader), parameterTypes);
    }

    public static XC_MethodHook.Unhook findAndHookConstructor(
            Class<?> clazz, Object... parameterTypesAndCallback) {
        Object[] types = splitTypesAndCallback(parameterTypesAndCallback);
        XC_MethodHook callback = (XC_MethodHook) parameterTypesAndCallback[parameterTypesAndCallback.length - 1];
        return XposedBridge.hookMethod(findConstructorExact(clazz, types), callback);
    }

    public static XC_MethodHook.Unhook findAndHookConstructor(
            String className, ClassLoader classLoader, Object... parameterTypesAndCallback) {
        return findAndHookConstructor(
                findClass(className, classLoader), parameterTypesAndCallback);
    }

    public static Object callMethod(Object receiver, String methodName, Object... args) {
        if (receiver == null) throw new IllegalArgumentException("Receiver is required");
        Method method = findMethodBestMatch(receiver.getClass(), methodName, argumentTypes(args));
        return invoke(method, receiver, args);
    }

    public static Object callStaticMethod(Class<?> clazz, String methodName, Object... args) {
        if (clazz == null) throw new IllegalArgumentException("Class is required");
        Method method = findMethodBestMatch(clazz, methodName, argumentTypes(args));
        if (!Modifier.isStatic(method.getModifiers())) {
            throw new IllegalArgumentException(method + " is not static");
        }
        return invoke(method, null, args);
    }

    public static Object callStaticMethod(
            String className, ClassLoader classLoader, String methodName, Object... args) {
        return callStaticMethod(findClass(className, classLoader), methodName, args);
    }

    public static <T> T newInstance(Class<T> clazz, Object... args) {
        if (clazz == null) throw new IllegalArgumentException("Class is required");
        Constructor<?> constructor = findConstructorBestMatch(clazz, argumentTypes(args));
        try {
            @SuppressWarnings("unchecked")
            T instance = (T) constructor.newInstance(args);
            return instance;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Unable to create " + clazz.getName(), unwrap(e));
        }
    }

    public static Field findField(Class<?> clazz, String fieldName) {
        if (clazz == null || fieldName == null) {
            throw new IllegalArgumentException("Class and field name are required");
        }
        for (Class<?> current = clazz; current != null; current = current.getSuperclass()) {
            try {
                Field field = current.getDeclaredField(fieldName);
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException ignored) {
            }
        }
        throw new NoSuchFieldError(clazz.getName() + "#" + fieldName);
    }

    public static Field findFieldIfExists(Class<?> clazz, String fieldName) {
        try {
            return findField(clazz, fieldName);
        } catch (NoSuchFieldError ignored) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    public static <T> T getObjectField(Object object, String fieldName) {
        Object receiver = requireObject(object);
        return (T) getFieldValue(findField(receiver.getClass(), fieldName), receiver);
    }

    public static void setObjectField(Object object, String fieldName, Object value) {
        Object receiver = requireObject(object);
        setFieldValue(findField(receiver.getClass(), fieldName), receiver, value);
    }

    @SuppressWarnings("unchecked")
    public static <T> T getStaticObjectField(Class<?> clazz, String fieldName) {
        return (T) getFieldValue(findField(clazz, fieldName), null);
    }

    public static void setStaticObjectField(Class<?> clazz, String fieldName, Object value) {
        setFieldValue(findField(clazz, fieldName), null, value);
    }

    public static int getIntField(Object object, String fieldName) {
        return ((Number) getObjectField(object, fieldName)).intValue();
    }

    public static void setIntField(Object object, String fieldName, int value) {
        setObjectField(object, fieldName, value);
    }

    public static long getLongField(Object object, String fieldName) {
        return ((Number) getObjectField(object, fieldName)).longValue();
    }

    public static void setLongField(Object object, String fieldName, long value) {
        setObjectField(object, fieldName, value);
    }

    public static boolean getBooleanField(Object object, String fieldName) {
        return (Boolean) getObjectField(object, fieldName);
    }

    public static void setBooleanField(Object object, String fieldName, boolean value) {
        setObjectField(object, fieldName, value);
    }

    private static Constructor<?> findConstructorBestMatch(Class<?> clazz, Class<?>[] parameterTypes) {
        try {
            return findConstructorExact(clazz, (Object[]) parameterTypes);
        } catch (NoSuchMethodError ignored) {
            for (Constructor<?> constructor : clazz.getDeclaredConstructors()) {
                if (isCompatible(constructor.getParameterTypes(), parameterTypes)) {
                    constructor.setAccessible(true);
                    return constructor;
                }
            }
            throw new NoSuchMethodError(clazz.getName() + "#<init>");
        }
    }

    private static Object[] splitTypesAndCallback(Object[] values) {
        if (values == null || values.length == 0
                || !(values[values.length - 1] instanceof XC_MethodHook)) {
            throw new IllegalArgumentException("The final argument must be an XC_MethodHook");
        }
        Object[] types = new Object[values.length - 1];
        System.arraycopy(values, 0, types, 0, types.length);
        return types;
    }

    private static Class<?>[] resolveParameterTypes(Object[] types, ClassLoader loader) {
        if (types == null) return new Class<?>[0];
        Class<?>[] resolved = new Class<?>[types.length];
        for (int i = 0; i < types.length; i++) {
            Object type = types[i];
            if (type instanceof Class<?>) resolved[i] = (Class<?>) type;
            else if (type instanceof String) resolved[i] = findClass((String) type, loader);
            else throw new IllegalArgumentException("Parameter types must be Class or class names");
        }
        return resolved;
    }

    private static Class<?>[] argumentTypes(Object[] args) {
        if (args == null) return new Class<?>[0];
        Class<?>[] types = new Class<?>[args.length];
        for (int i = 0; i < args.length; i++) {
            types[i] = args[i] == null ? Object.class : args[i].getClass();
        }
        return types;
    }

    private static boolean isCompatible(Class<?>[] parameters, Class<?>[] args) {
        if (parameters.length != args.length) return false;
        for (int i = 0; i < parameters.length; i++) {
            Class<?> parameter = wrap(parameters[i]);
            Class<?> argument = args[i] == null ? Object.class : wrap(args[i]);
            if (!parameter.isAssignableFrom(argument) && argument != Object.class) return false;
        }
        return true;
    }

    private static Class<?> wrap(Class<?> clazz) {
        return clazz.isPrimitive() ? PRIMITIVE_WRAPPERS.get(clazz) : clazz;
    }

    private static Object invoke(Method method, Object receiver, Object[] args) {
        try {
            return method.invoke(receiver, args);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Unable to invoke " + method, unwrap(e));
        }
    }

    private static Object getFieldValue(Field field, Object receiver) {
        try {
            return field.get(receiver);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("Unable to read " + field, e);
        }
    }

    private static void setFieldValue(Field field, Object receiver, Object value) {
        try {
            field.set(receiver, value);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("Unable to write " + field, e);
        }
    }

    private static Object requireObject(Object object) {
        if (object == null) throw new IllegalArgumentException("Object is required");
        return object;
    }

    private static Throwable unwrap(ReflectiveOperationException failure) {
        return failure.getCause() == null ? failure : failure.getCause();
    }

    public static final class ClassNotFoundError extends Error {
        public ClassNotFoundError(String className, Throwable cause) {
            super(className, cause);
        }
    }
}

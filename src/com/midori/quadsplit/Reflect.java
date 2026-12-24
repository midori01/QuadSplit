package com.midori.quadsplit;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

final class Reflect {
    private Reflect() {}

    static Field field(Class<?> type, String name) throws NoSuchFieldException {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
            }
        }
        throw new NoSuchFieldException(type.getName() + "." + name);
    }

    static Method method(Class<?> type, String name, Class<?>... args) throws NoSuchMethodException {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name, args);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
            }
        }
        // Interface methods, including inherited ones
        return type.getMethod(name, args);
    }

    @SuppressWarnings("unchecked")
    static <T> T get(Object target, String name) throws ReflectiveOperationException {
        return (T) field(target.getClass(), name).get(target);
    }

    @SuppressWarnings("unchecked")
    static <T> T call(Object target, String name) throws ReflectiveOperationException {
        return (T) method(target.getClass(), name).invoke(target);
    }
}

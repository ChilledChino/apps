package com.aserith.metrics;

import java.lang.reflect.Array;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

public final class Reflect {
    private Reflect() { }

    public static Object call(Object target, String... names) {
        if (target == null) return null;
        for (String name : names) {
            try {
                Method method = target.getClass().getMethod(name);
                return method.invoke(target);
            } catch (ReflectiveOperationException | LinkageError | RuntimeException unavailable) {
                // Method names can vary across server implementations and versions.
            }
        }
        return null;
    }

    public static Number number(Object target, String... names) {
        Object value = call(target, names);
        return value instanceof Number ? (Number) value : null;
    }

    public static String text(Object target, String... names) {
        Object value = call(target, names);
        return value instanceof String ? (String) value : null;
    }

    public static Iterable<?> iterable(Object value) {
        if (value instanceof Iterable<?>) return (Iterable<?>) value;
        if (value != null && value.getClass().isArray()) {
            int length = Array.getLength(value);
            List<Object> result = new ArrayList<>(length);
            for (int i = 0; i < length; i++) result.add(Array.get(value, i));
            return result;
        }
        return null;
    }
}

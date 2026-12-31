package com.myhd2.hd2core.bridge;

import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;

/**
 * Pure-JDK cross-classloader JVM service registry bridge.
 *
 * <p>Mods (NeoForge ModuleClassLoader), Paper/Youer plugins (per-plugin classloaders) and Velocity plugins
 * load separate copies of this class. To share ONE registry across all of them without class identity or
 * JPMS split-package problems, the underlying map is held in the single JVM-wide {@link System#getProperties()}
 * table and its handlers use ONLY bootstrap {@code java.base} types ({@link BiFunction}, {@link Map}, {@link String},
 * numbers, {@link java.util.UUID}). No custom interface or implementation object is ever cast across classloaders.
 */
public final class HD2ServiceBridge {

    private static final String JVM_KEY = "com.myhd2.hd2core.bridge.handlers.v1";

    private HD2ServiceBridge() {
    }

    @SuppressWarnings("unchecked")
    private static ConcurrentHashMap<String, BiFunction<String, Map<String, Object>, Object>> handlers() {
        Properties props = System.getProperties();
        synchronized (props) {
            Object existing = props.get(JVM_KEY);
            if (existing instanceof ConcurrentHashMap<?, ?> map) {
                return (ConcurrentHashMap<String, BiFunction<String, Map<String, Object>, Object>>) map;
            }
            ConcurrentHashMap<String, BiFunction<String, Map<String, Object>, Object>> created = new ConcurrentHashMap<>();
            props.put(JVM_KEY, created);
            return created;
        }
    }

    /** Registers (or replaces) a service domain handler. Call {@link #unregister} on plugin disable. */
    public static void register(String domain, BiFunction<String, Map<String, Object>, Object> handler) {
        if (domain == null || domain.isBlank()) throw new IllegalArgumentException("blank domain");
        handlers().put(domain, Objects.requireNonNull(handler, "handler"));
    }

    /** Removes the domain only if it is still registered to {@code expectedHandler}. */
    public static void unregister(String domain, Object expectedHandler) {
        if (domain == null || expectedHandler == null) return;
        handlers().remove(domain, expectedHandler);
    }

    public static boolean isRegistered(String domain) {
        return domain != null && handlers().containsKey(domain);
    }

    /** Invokes handler once with a single map lookup; returns null when domain is unregistered. */
    public static Object call(String domain, String op, Map<String, Object> args) {
        BiFunction<String, Map<String, Object>, Object> handler = handlers().get(domain);
        if (handler == null) return null;
        return handler.apply(op, args == null ? Map.of() : args);
    }

    public static String callString(String domain, String op, Map<String, Object> args) {
        Object result = call(domain, op, args);
        return result instanceof String s ? s : null;
    }

    public static boolean callBoolean(String domain, String op, Map<String, Object> args, boolean fallback) {
        Object result = call(domain, op, args);
        return result instanceof Boolean b ? b.booleanValue() : fallback;
    }

    public static long callLong(String domain, String op, Map<String, Object> args, long fallback) {
        Object result = call(domain, op, args);
        return result instanceof Number n ? n.longValue() : fallback;
    }

    /** Shutdown hook for a plugin/server lifecycle owner. */
    public static void clearDomain(String domain) {
        if (domain != null) handlers().remove(domain);
    }

    /** Builds a small argument map that permits null values (unlike Map.of). */
    public static Map<String, Object> args(Object... keyValues) {
        Map<String, Object> map = new java.util.LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            map.put(String.valueOf(keyValues[i]), keyValues[i + 1]);
        }
        return map;
    }
}

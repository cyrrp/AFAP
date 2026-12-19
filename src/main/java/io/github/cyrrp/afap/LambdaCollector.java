package io.github.cyrrp.afap;

import java.util.WeakHashMap;

/** Loaded by the bootstrap loader. This class must depend only on java.base. */
public final class LambdaCollector {
    private static WeakHashMap<Class<?>, Object[]> proxies = new WeakHashMap<>();

    private LambdaCollector() {}

    public static synchronized void remember(Class<?> proxy, Class<?> host, byte[] code, boolean usesHandle) {
        if (proxies != null && !usesHandle && host.getClassLoader() != null) proxies.put(proxy, new Object[]{host, code});
    }

    public static synchronized Object[] lookup(Class<?> proxy) {
        return proxies == null ? null : proxies.get(proxy);
    }

    public static synchronized void stop() { proxies = null; }
}

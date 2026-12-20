package com.norbertfila.diagnostics;

public final class RuntimeContext {
    // Each world creates its own generation, meshing and far-terrain workers.
    private static final ThreadLocal<String> CURRENT = new InheritableThreadLocal<>();

    private RuntimeContext() {}

    static void set(String value) {
        if (value == null) CURRENT.remove();
        else CURRENT.set(value);
    }

    public static void inSession(long id, Runnable action) {
        String previous = CURRENT.get();
        set("session=" + id);
        try {
            action.run();
        } finally {
            set(previous);
        }
    }

    public static String value() {
        String value = CURRENT.get();
        return value == null ? "unavailable" : value;
    }
}

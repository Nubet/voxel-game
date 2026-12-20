package com.norbertfila.diagnostics;

import java.util.HexFormat;

/** A single diagnostics record. String fields cannot introduce line breaks or extra fields. */
public final class JsonLine {
    private final StringBuilder data = new StringBuilder("{");

    public JsonLine put(String key, String value) {
        key(key);
        if (value == null) data.append("null");
        else quote(value);
        return this;
    }

    public JsonLine put(String key, boolean value) {
        key(key);
        data.append(value);
        return this;
    }

    JsonLine putObject(String key, JsonLine value) {
        key(key);
        data.append(value.data).append('}');
        return this;
    }

    public JsonLine put(String key, long value) {
        key(key);
        data.append(value);
        return this;
    }

    public JsonLine put(String key, double value) {
        if (!Double.isFinite(value)) throw new IllegalArgumentException("Invalid metric " + key);
        key(key);
        data.append(value);
        return this;
    }

    private void key(String name) {
        if (data.length() > 1) data.append(',');
        quote(name);
        data.append(':');
    }

    private void quote(String value) {
        data.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"', '\\' -> data.append('\\').append(c);
                case '\n' -> data.append("\\n");
                case '\r' -> data.append("\\r");
                case '\t' -> data.append("\\t");
                default -> {
                    if (c < 32 || Character.isSurrogate(c))
                        data.append("\\u").append(HexFormat.of().toHexDigits(c));
                    else data.append(c);
                }
            }
        }
        data.append('"');
    }

    @Override
    public String toString() {
        return data.toString() + '}';
    }
}

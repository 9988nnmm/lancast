package org.json;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Minimal JVM stub covering the JSONObject surface used by StreamServer: parse-from-string,
 * optString, put and toString. Not a general purpose JSON implementation.
 */
public class JSONObject {
    private final String raw;
    private final Map<String, Object> map;

    public JSONObject() {
        this.raw = null;
        this.map = new LinkedHashMap<>();
    }

    public JSONObject(String text) throws JSONException {
        String t = text == null ? "" : text.trim();
        if (!t.startsWith("{") || !t.endsWith("}")) {
            throw new JSONException("not a JSON object");
        }
        this.raw = text;
        this.map = null;
    }

    public JSONObject put(String key, Object value) throws JSONException {
        if (map == null) {
            throw new JSONException("immutable stub object");
        }
        map.put(key, value);
        return this;
    }

    public String optString(String key, String fallback) {
        if (map != null) {
            Object v = map.get(key);
            return v == null ? fallback : String.valueOf(v);
        }
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"([^\"]*)\"")
                .matcher(raw);
        return m.find() ? m.group(1) : fallback;
    }

    @Override
    public String toString() {
        if (map != null) {
            StringBuilder sb = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<String, Object> e : map.entrySet()) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                sb.append('"').append(e.getKey()).append("\":\"").append(e.getValue()).append('"');
            }
            return sb.append('}').toString();
        }
        return raw;
    }
}

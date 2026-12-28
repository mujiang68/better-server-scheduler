package cn.mcfuyao.reporter.core;

import java.util.LinkedHashMap;
import java.util.Map;

/** 上报配置；所有平台最终都转换成这个不可变对象。 */
public final class ReporterConfig {
    public static final String DEFAULT_ENDPOINT = "http://127.0.0.1:18990/api/mc/report";
    public static final int DEFAULT_INTERVAL = 2;

    public final String instanceId;
    public final String endpoint;
    public final String token;
    public final int intervalSeconds;

    public ReporterConfig(String instanceId, String endpoint, String token, int intervalSeconds) {
        this.instanceId = safe(instanceId).trim();
        this.endpoint = safe(endpoint).trim().isEmpty() ? DEFAULT_ENDPOINT : safe(endpoint).trim();
        this.token = safe(token).trim();
        int iv = intervalSeconds <= 0 ? DEFAULT_INTERVAL : intervalSeconds;
        this.intervalSeconds = Math.max(1, Math.min(60, iv));
    }

    public static ReporterConfig fromProperties(Map<String, String> raw,
                                                String overrideId, String overrideEndpoint,
                                                String overrideToken, String overrideInterval) {
        Map<String, String> map = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : raw.entrySet()) {
            map.put(normalizeKey(e.getKey()), e.getValue());
        }
        String id = firstNonEmpty(overrideId, map.get("instanceid"), map.get("id"));
        String ep = firstNonEmpty(overrideEndpoint, map.get("endpoint"), map.get("url"));
        String tk = firstNonEmpty(overrideToken, map.get("token"), map.get("reporttoken"));
        String iv = firstNonEmpty(overrideInterval, map.get("intervalseconds"), map.get("interval"));
        int interval = DEFAULT_INTERVAL;
        if (iv != null && !iv.trim().isEmpty()) {
            try {
                interval = Integer.parseInt(iv.trim());
            } catch (NumberFormatException ignored) {
                interval = DEFAULT_INTERVAL;
            }
        }
        return new ReporterConfig(id, ep, tk, interval);
    }

    public static String normalizeKey(String key) {
        if (key == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c == '-' || c == '_' || c == ' ' || c == '.') continue;
            sb.append(Character.toLowerCase(c));
        }
        return sb.toString();
    }

    private static String firstNonEmpty(String... vals) {
        if (vals == null) return "";
        for (String v : vals) {
            if (v != null && !v.trim().isEmpty()) return v.trim();
        }
        return "";
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }
}

package com.aserith.metrics;

import java.util.Locale;

public final class MetricNames {
    private MetricNames() { }

    public static String identifier(String value) {
        String id = value == null ? "" : value.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]+", "_");
        id = id.replaceAll("_+", "_").replaceAll("^_+|_+$", "");
        if (id.isEmpty()) return "unknown";
        if (id.length() > 48) id = id.substring(0, 48);
        return Character.isLetter(id.charAt(0)) ? id : "world_" + id;
    }
}

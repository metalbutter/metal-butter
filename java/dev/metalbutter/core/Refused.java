package dev.metalbutter.core;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pipelines that could not be built with Metal. The game then gets none, and if it needs it, it ends with an exception of its own that knows only the name.
 * Here is the reason, so that such a crash is recognised as ours and the next start uses Vulkan. Any thread.
 */
public final class Refused {
    private static final Map<String, String> WHY = new ConcurrentHashMap<>();

    private Refused() {}

    public static void add(String pipeline, String why) { WHY.put(pipeline, String.valueOf(why)); }

    /**
     * The first of them that the message of an exception names, with the reason, or null. The game has two such messages, and in both the name is the last word of a line:
     * "Failed to find or load pipeline NAME", and "Failed to load required shader programs:" with one line " - NAME" for each.
     */
    public static String namedIn(String message) {
        if (message == null || WHY.isEmpty()) return null;
        for (String line : message.split("\n")) {
            String name = line.substring(line.lastIndexOf(' ') + 1), why = WHY.get(name);
            if (why != null) return "pipeline " + name + " cannot be built: " + why;
        }
        return null;
    }
}

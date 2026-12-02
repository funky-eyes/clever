package icu.funkye.clever.llm;

import java.util.regex.Pattern;

/** An anchored single-star registration and its provider model template. */
public final class LlmWildcardAlias {
    private static final Pattern REGISTERED = Pattern.compile("[a-z0-9*][a-z0-9._/*-]{0,127}");
    private static final Pattern CONCRETE = Pattern.compile("[A-Za-z0-9._:/-]{1,128}");
    private static final Pattern RENDERED = Pattern.compile("[A-Za-z0-9._:/-]{1,255}");

    private LlmWildcardAlias() {}

    public static boolean registered(String alias) {
        if (!REGISTERED.matcher(alias).matches()) return false;
        int star = alias.indexOf('*');
        return (star < 0 || star == alias.lastIndexOf('*')) && safeSegments(alias);
    }

    public static boolean concrete(String alias) {
        return alias != null && CONCRETE.matcher(alias).matches() && safeSegments(alias);
    }

    private static boolean safeSegments(String alias) {
        return !alias.contains("//")
                && !alias.startsWith("/")
                && !alias.equals(".")
                && !alias.equals("..")
                && !alias.startsWith("./")
                && !alias.startsWith("../")
                && !alias.endsWith("/.")
                && !alias.endsWith("/..")
                && !alias.contains("/./")
                && !alias.contains("/../");
    }

    public static boolean wildcard(String alias) {
        return alias.indexOf('*') >= 0;
    }

    public static String capture(String pattern, String alias) {
        int star = pattern.indexOf('*');
        if (star < 0 || star != pattern.lastIndexOf('*') || alias.length() < pattern.length() - 1) return null;
        String prefix = pattern.substring(0, star);
        String suffix = pattern.substring(star + 1);
        return alias.startsWith(prefix) && alias.endsWith(suffix)
                ? alias.substring(star, alias.length() - suffix.length())
                : null;
    }

    public static String upstream(String template, String capture) {
        int star = template.indexOf('*');
        if (star < 0) return template;
        String model = template.substring(0, star) + capture + template.substring(star + 1);
        return RENDERED.matcher(model).matches() && safeSegments(model) ? model : null;
    }
}

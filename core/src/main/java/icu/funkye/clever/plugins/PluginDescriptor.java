package icu.funkye.clever.plugins;

import java.util.List;

public record PluginDescriptor(
        String name,
        String kind,
        String description,
        String author,
        String version,
        List<String> hooks,
        List<String> tags,
        String mode,
        int priority,
        String status) {
}

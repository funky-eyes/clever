package icu.funkye.clever.plugins;

/**
 * Marker for in-process resource security plugins that must observe the final transformed URI/content.
 *
 * <p>External plugins must not gain terminal policy ordering merely by declaring a {@code security} tag;
 * terminal ordering is reserved for trusted code loaded in-process and explicitly implementing this marker.</p>
 */
public interface ResourcePolicyBoundary extends CleverPlugin {
}

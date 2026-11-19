package icu.funkye.clever.subscriptions;

public enum NotificationEventType {
    TOOLS_LIST_CHANGED("notifications/tools/list_changed", "tools.read"),
    PROMPTS_LIST_CHANGED("notifications/prompts/list_changed", "prompts.read"),
    RESOURCES_LIST_CHANGED("notifications/resources/list_changed", "resources.read"),
    RESOURCE_UPDATED("notifications/resources/updated", "resources.read"),
    TASK_UPDATED("notifications/tasks", "tools.execute");

    private final String method;
    private final String defaultPermission;

    NotificationEventType(String method, String defaultPermission) {
        this.method = method;
        this.defaultPermission = defaultPermission;
    }

    public String method() {
        return method;
    }

    public String defaultPermission() {
        return defaultPermission;
    }

    public static NotificationEventType parse(String value) {
        return NotificationEventType.valueOf(value);
    }
}

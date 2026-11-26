package icu.funkye.clever.subscriptions;

import java.util.List;
import java.util.Set;

/** The subset of a subscriptions/listen filter Clever has agreed to honor. */
public record SubscriptionFilter(
        boolean toolsListChanged,
        boolean promptsListChanged,
        boolean resourcesListChanged,
        List<String> resourceSubscriptions,
        Set<String> taskIds) {
    /** Prevent O(N) authorization/database work for attacker-supplied Task ID lists. */
    public static final int MAX_TASK_IDS = 128;
    /** Bound the size of each local opaque Task handle before DB lookup. */
    public static final int MAX_TASK_ID_CHARS = 128;

    public SubscriptionFilter {
        resourceSubscriptions = List.copyOf(resourceSubscriptions == null ? List.of() : resourceSubscriptions);
        taskIds = Set.copyOf(taskIds == null ? Set.of() : taskIds);
    }

    public boolean empty() {
        return !toolsListChanged
                && !promptsListChanged
                && !resourcesListChanged
                && resourceSubscriptions.isEmpty()
                && taskIds.isEmpty();
    }
}

package icu.funkye.clever.servers;

import icu.funkye.clever.registry.Visibility;

/** Shared audience-containment rule for Virtual Server child associations. */
public final class ServerAssociationPolicy {
    private ServerAssociationPolicy() {}

    /**
     * Returns true when every subject that can see the Server can also see the child.
     *
     * @param teamMembership predicate receiving (teamId, userId)
     */
    public static boolean audienceContained(
            Visibility serverVisibility,
            String serverTeamId,
            String serverOwnerId,
            Visibility childVisibility,
            String childTeamId,
            String childOwnerId,
            TeamMembership teamMembership)
            throws Exception {
        return switch (serverVisibility) {
            case PUBLIC -> childVisibility == Visibility.PUBLIC;
            case TEAM ->
                childVisibility == Visibility.PUBLIC
                        || (childVisibility == Visibility.TEAM
                                && serverTeamId != null
                                && serverTeamId.equals(childTeamId));
            case PRIVATE ->
                switch (childVisibility) {
                    case PUBLIC -> true;
                    case PRIVATE -> serverOwnerId != null && serverOwnerId.equals(childOwnerId);
                    case TEAM ->
                        serverOwnerId != null
                                && childTeamId != null
                                && teamMembership != null
                                && teamMembership.contains(childTeamId, serverOwnerId);
                };
        };
    }

    @FunctionalInterface
    public interface TeamMembership {
        boolean contains(String teamId, String userId) throws Exception;
    }
}

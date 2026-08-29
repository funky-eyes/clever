from pathlib import Path

root = Path('.')


def replace_once(path: str, old: str, new: str) -> None:
    p = root / path
    text = p.read_text()
    count = text.count(old)
    if count != 1:
        raise SystemExit(f'{path}: expected one anchor, found {count}: {old[:120]!r}')
    p.write_text(text.replace(old, new, 1))


replace_once(
    'core/src/main/java/icu/funkye/clever/auth/Principal.java',
    '''    /** Resource-aware gate: global permission or the exact team-scoped assignment. */\n''',
    '''    /**
     * Global-only control-plane permission. Team-role assignments never satisfy this gate. API-token
     * permissions are flattened into {@code permissions}, so any token with an explicit scope
     * ({@code teams != null}, including public-only and team-scoped tokens) is intentionally rejected.
     */
    public boolean hasGlobalPermission(String permission) {
        if (credentialType == CredentialType.API_TOKEN && teams != null) return false;
        return permissions.contains("*") || permissions.contains(permission);
    }

    /** Resource-aware gate: global permission or the exact team-scoped assignment. */\n''')

replace_once(
    'core/src/main/java/icu/funkye/clever/management/ApiSecurity.java',
    '''    public static GatewayResponse error(int status, String message) {\n''',
    '''    /** Global-only gate for control-plane resources that have no team-addressable scope. */
    public static GatewayHandler globalPermission(AuthService auth, String permission, GatewayHandler delegate) {
        return authenticated(auth, request -> {
            if (!request.principal().hasGlobalPermission(permission)) {
                return error(403, "Missing global permission: " + permission);
            }
            return delegate.handle(request);
        });
    }

    public static GatewayResponse error(int status, String message) {\n''')

p = root / 'core/src/main/java/icu/funkye/clever/audit/AuditApi.java'
text = p.read_text()
replacements = {
    'ApiSecurity.permission(auth, "audit.read", this::search)': 'ApiSecurity.globalPermission(auth, "audit.read", this::search)',
    'ApiSecurity.permission(auth, "audit.export", this::export)': 'ApiSecurity.globalPermission(auth, "audit.export", this::export)',
    'ApiSecurity.permission(auth, "audit.archive.ack", this::acknowledgeArchiveReceipts)': 'ApiSecurity.globalPermission(auth, "audit.archive.ack", this::acknowledgeArchiveReceipts)',
    'ApiSecurity.permission(auth, "audit.read", this::get)': 'ApiSecurity.globalPermission(auth, "audit.read", this::get)',
}
for old, new in replacements.items():
    count = text.count(old)
    if count != 1:
        raise SystemExit(f'AuditApi.java: expected one route anchor, found {count}: {old}')
    text = text.replace(old, new, 1)
p.write_text(text)

replace_once(
    'core/src/test/java/icu/funkye/clever/auth/AuthorizationPolicyTest.java',
    '''    @Test\n    void publicOnlyApiTokenCannotRecoverPrivateOwnerAccess() {\n''',
    '''    @Test
    void globalPermissionsRejectTeamAssignmentsAndScopedApiTokens() {
        Principal teamSession = new Principal("user-1", CredentialType.SESSION, Set.of(),
                Map.of("team-a", Set.of("audit.export")), Set.of("team-a", "team-b"), false);
        assertThat(teamSession.hasPermission("audit.export")).isTrue();
        assertThat(teamSession.hasGlobalPermission("audit.export")).isFalse();

        Principal teamToken = new Principal("user-1", CredentialType.API_TOKEN,
                Set.of("audit.export"), Set.of("team-a"), false);
        assertThat(teamToken.hasPermission("audit.export")).isTrue();
        assertThat(teamToken.hasGlobalPermission("audit.export")).isFalse();

        Principal publicOnlyToken = new Principal("user-1", CredentialType.API_TOKEN,
                Set.of("audit.export"), Set.of(), false);
        assertThat(publicOnlyToken.hasGlobalPermission("audit.export")).isFalse();

        Principal globalSession = new Principal("user-1", CredentialType.SESSION,
                Set.of("audit.export"), Map.of("team-a", Set.of("tools.read")), Set.of("team-a"), false);
        assertThat(globalSession.hasGlobalPermission("audit.export")).isTrue();

        Principal unrestrictedToken = new Principal("archiver", CredentialType.API_TOKEN,
                Set.of("audit.archive.ack"), (Set<String>) null, true);
        assertThat(unrestrictedToken.hasGlobalPermission("audit.archive.ack")).isTrue();
        assertThat(Principal.bootstrap().hasGlobalPermission("audit.archive.ack")).isTrue();
    }

    @Test\n    void publicOnlyApiTokenCannotRecoverPrivateOwnerAccess() {\n''')

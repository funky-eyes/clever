from pathlib import Path
import json
import re

# Production compile contract: ObjectMapper.readTree(byte[]) declares IOException.
p = Path('core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeApi.java')
s = p.read_text()
s = s.replace('import com.fasterxml.jackson.core.JsonProcessingException;\n', 'import java.io.IOException;\n')
s = s.replace('} catch (JsonProcessingException e) {', '} catch (IOException e) {')
p.write_text(s)

# Test fixture uses real AuthService with no-op interface implementations rather than reflection/null dependencies.
Path('core/src/test/java/icu/funkye/clever/mcpapps/TestAuthFactory.java').write_text(r'''package icu.funkye.clever.mcpapps;

import icu.funkye.clever.auth.*;
import icu.funkye.clever.config.CleverConfig;
import java.util.List;
import java.util.Optional;
import java.util.Set;

final class TestAuthFactory {
    private TestAuthFactory() {}

    static AuthService unauthenticatedOnly() {
        return new AuthService(CleverConfig.fromSystem(), new LocalJwtService(Optional.empty()),
                new EmptyApiTokenStore(), new EmptyIdentityStore());
    }

    private static final class EmptyApiTokenStore implements ApiTokenStore {
        @Override public ApiTokenRecord create(ApiTokenRecord record) { throw new UnsupportedOperationException(); }
        @Override public Optional<ApiTokenRecord> find(String jti) { return Optional.empty(); }
        @Override public List<ApiTokenRecord> list(String subject, boolean allSubjects) { return List.of(); }
        @Override public boolean revoke(String jti, String subject, boolean allSubjects, long revokedAt) { return false; }
    }

    private static final class EmptyIdentityStore implements IdentityStore {
        @Override public void ensureBuiltInRoles() {}
        @Override public UserRecord ensureBootstrapAdmin(String username, String email, String passwordHash) { throw new UnsupportedOperationException(); }
        @Override public Optional<UserRecord> findUserByLogin(String login) { return Optional.empty(); }
        @Override public Optional<UserRecord> findUserById(String id) { return Optional.empty(); }
        @Override public List<UserRecord> listUsers() { return List.of(); }
        @Override public UserRecord createUser(String username, String email, String displayName, String passwordHash, boolean admin, List<RoleAssignmentSeed> assignments) { throw new UnsupportedOperationException(); }
        @Override public UserRecord findOrCreateOidcUser(String issuer, String subject, String preferredUsername, String email, boolean emailVerified, String displayName, boolean jitProvisioning) { throw new UnsupportedOperationException(); }
        @Override public List<TeamRecord> listTeams() { return List.of(); }
        @Override public Optional<TeamRecord> findTeam(String id) { return Optional.empty(); }
        @Override public TeamRecord createTeam(String name, String description, String creatorUserId, List<MemberSeed> members) { throw new UnsupportedOperationException(); }
        @Override public List<TeamMemberRecord> listTeamMembers(String teamId) { return List.of(); }
        @Override public List<TeamMemberRecord> addTeamMembers(String teamId, List<MemberSeed> members) { return List.of(); }
        @Override public boolean removeTeamMember(String teamId, String userId) { return false; }
        @Override public void assignRole(String userId, String role, RoleCatalog.Scope scope, String scopeId) { throw new UnsupportedOperationException(); }
        @Override public Principal resolveSessionPrincipal(String userId, Set<String> narrowedTeams, boolean narrowingRequested) { throw new UnsupportedOperationException(); }
        @Override public Principal resolveOidcPrincipal(String userId) { throw new UnsupportedOperationException(); }
    }
}
''')

p = Path('core/src/test/java/icu/funkye/clever/mcpapps/AppBridgeApiE2ETest.java')
s = p.read_text()
s = s.replace('api = new AppBridgeApi(nullAuth(), servers, policy, sessions, ignored -> scoped, () -> now);',
              'api = new AppBridgeApi(TestAuthFactory.unauthenticatedOnly(), servers, policy, sessions, server -> { scoped.boundServerId = server.id(); return scoped; }, () -> now);')
s = s.replace('assertThat(router.lookup("POST", "/appbridge/sessions")).isPresent();',
              'assertThat(router.lookup("POST", "/appbridge/sessions")).isNotNull();')
s = s.replace('assertThat(router.lookup("POST", "/appbridge/sessions/session-1/rpc")).isPresent();',
              'assertThat(router.lookup("POST", "/appbridge/sessions/session-1/rpc")).isNotNull();')
start = s.index('    private static icu.funkye.clever.auth.AuthService nullAuth() {')
end = s.index('    private final class RecordingScopedService', start)
s = s[:start] + s[end:]
s = s.replace('@Override public ServerRecord update(ServerRecord value,long expectedVersion){ current=value; return value; }',
              '@Override public ServerRecord update(ServerRecord value){ current=value; return value; }')
# Every test method gets a fresh in-memory database. DB_CLOSE_DELAY remains useful inside one test because the
# pool may transiently release all physical connections, but the random name prevents state leakage across tests.
s = s.replace('config.setJdbcUrl("jdbc:h2:mem:appbridge-e2e;MODE=MySQL;DB_CLOSE_DELAY=-1");',
              'config.setJdbcUrl("jdbc:h2:mem:appbridge-e2e-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");')
# Java text blocks require a line terminator after the opening delimiter. The generator intentionally keeps
# compact JSON fixtures on one line, so normalize those one-line text blocks into ordinary escaped literals.
s = re.sub(r'"""(\{[^\n]*\})"""', lambda match: json.dumps(match.group(1)), s)
p.write_text(s)

print('finalized AppBridge production and E2E contracts')

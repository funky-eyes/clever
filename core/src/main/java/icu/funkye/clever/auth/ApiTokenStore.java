package icu.funkye.clever.auth;

import java.util.List;
import java.util.Optional;

public interface ApiTokenStore {
    ApiTokenRecord create(ApiTokenRecord record) throws Exception;

    Optional<ApiTokenRecord> find(String jti) throws Exception;

    List<ApiTokenRecord> list(String subject, boolean allSubjects) throws Exception;

    boolean revoke(String jti, String subject, boolean allSubjects, long revokedAt) throws Exception;
}

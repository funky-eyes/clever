package icu.funkye.clever.llm;

import icu.funkye.clever.upstream.ApacheRemoteMediaClientTest;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class LlmMemberAccountRefreshTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void admittedPrimaryConsumesMemberAllowanceAcrossAccountsAndTokens(boolean database) throws Exception {
        ApacheRemoteMediaClientTest.verifyAccountRefresh(
                LlmMediaAccountRefreshScenario.h2(), database, LlmMediaAccountRefreshScenario.Quota.MEMBER);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void backupGetsSeparateAllowancePerMemberAcrossTokens(boolean database) throws Exception {
        ApacheRemoteMediaClientTest.verifyAccountRefresh(
                LlmMediaAccountRefreshScenario.h2(), database, LlmMediaAccountRefreshScenario.Quota.MEMBER_AND_KEY);
    }
}

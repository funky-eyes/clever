package icu.funkye.clever.llm;

import icu.funkye.clever.routing.JsonContentType;

import java.net.http.HttpHeaders;

/** Records only the documented structured OpenAI quota code. All other 429s are general throttling. */
final class LlmProviderThrottle {
    static final int MAX_BODY_BYTES = 4096;
    private static final ScopedValue<Boolean> OPENAI_ACCOUNT = ScopedValue.newInstance();

    private LlmProviderThrottle() {}

    static <T> T inspectOpenAi(String adapter, ScopedValue.CallableOp<T, Exception> dispatch) throws Exception {
        return "openai".equals(adapter)
                ? ScopedValue.where(OPENAI_ACCOUNT, true).call(dispatch)
                : dispatch.call();
    }

    static boolean readsBody(int status, HttpHeaders headers) {
        if (status != 429 || !OPENAI_ACCOUNT.isBound()) return false;
        var types = headers.allValues("content-type");
        return types.size() == 1 && JsonContentType.matches(types.getFirst());
    }

    static boolean quotaExhausted(int status, HttpHeaders headers, byte[] body) {
        if (body == null || body.length > MAX_BODY_BYTES || !readsBody(status, headers)) return false;
        var json = OpenAiChatJson.object(body);
        return json != null && OpenAiChatJson.textEquals(json.path("error").path("code"), "insufficient_quota");
    }
}

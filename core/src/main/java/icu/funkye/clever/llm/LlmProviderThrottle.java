package icu.funkye.clever.llm;

import icu.funkye.clever.routing.JsonContentType;
import icu.funkye.clever.routing.RequestBinding;

import java.net.http.HttpHeaders;

/** Records only the documented structured OpenAI quota code. All other 429s are general throttling. */
final class LlmProviderThrottle {
    static final int MAX_BODY_BYTES = 4096;
    private static final RequestBinding<Boolean> OPENAI_ACCOUNT = new RequestBinding<>();

    private LlmProviderThrottle() {}

    static <T> T inspectOpenAi(String adapter, java.util.concurrent.Callable<T> dispatch) throws Exception {
        return "openai".equals(adapter) ? OPENAI_ACCOUNT.call(true, dispatch) : dispatch.call();
    }

    static boolean readsBody(int status, HttpHeaders headers) {
        if (status != 429 || OPENAI_ACCOUNT.current() == null) return false;
        var types = headers.allValues("content-type");
        return types.size() == 1 && JsonContentType.matches(types.getFirst());
    }

    static boolean quotaExhausted(int status, HttpHeaders headers, byte[] body) {
        if (body == null || body.length > MAX_BODY_BYTES || !readsBody(status, headers)) return false;
        var json = OpenAiChatJson.object(body);
        return json != null && OpenAiChatJson.textEquals(json.path("error").path("code"), "insufficient_quota");
    }
}

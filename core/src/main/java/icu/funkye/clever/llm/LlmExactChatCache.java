package icu.funkye.clever.llm;

import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.JsonContentType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.llm.OpenAiChatJson.nonempty;
import static icu.funkye.clever.llm.OpenAiChatJson.textEquals;
import static icu.funkye.clever.llm.OpenAiChatJson.whole;

/** Reuse of complete, normalized text completions. Authorization and inspection belong to the caller. */
final class LlmExactChatCache {
    private final ReentrantLock lock = new ReentrantLock();

    static final int MAX_TTL_SECONDS = LlmRegistry.ChatPolicy.MAX_CACHE_TTL_SECONDS;
    static final String TEXT_BLOCKS_SETTING = "CLEVER_LLM_CACHE_EXACT_TEXT_BLOCKS";
    static final String EXTENDED_TEXT_SETTING = "CLEVER_LLM_CACHE_EXACT_EXTENDED_TEXT";
    static final String JSON_OBJECT_SETTING = "CLEVER_LLM_CACHE_EXACT_JSON_OBJECT";
    private static final int MAX_ENTRIES = 512;
    private static final int MAX_BYTES = 16 * 1024 * 1024;
    private static final int MAX_ENTRY_BYTES = 256 * 1024;
    private static final Set<String> REQUEST_FIELDS = Set.of(
            "model",
            "messages",
            "temperature",
            "top_p",
            "max_tokens",
            "max_completion_tokens",
            "stop",
            "presence_penalty",
            "frequency_penalty",
            "stream",
            "response_format",
            "n");
    private static final Set<String> MESSAGE_FIELDS = Set.of("role", "content");
    private static final Set<String> REPLY_FIELDS = Set.of("role", "content", "refusal");
    private static final Set<String> ROLES = Set.of("system", "developer", "user", "assistant");
    private static final Set<String> RESPONSE_FIELDS = Set.of("id", "object", "created", "model", "choices", "usage");
    private static final Set<String> CHOICE_FIELDS = Set.of("index", "finish_reason", "message");

    record Key(String digest, boolean jsonObject, boolean extendedText) {
        Key(String digest, boolean jsonObject) {
            this(digest, jsonObject, false);
        }

        Key(String digest) {
            this(digest, false);
        }
    }

    record Hit(GatewayResponse response, Entry entry) {}

    record SemanticHit(Key key, double similarity, Hit hit) {}

    record SharedHit(GatewayResponse response, LlmJdbcChatCache.Snapshot entry) {}

    private record Entry(byte[] replay, long expiresAt) {
        boolean expired(long now) {
            return now - expiresAt >= 0;
        }
    }

    private final LinkedHashMap<Key, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
    private final int maxEntries;
    private final int maxBytes;
    private final LongSupplier ticker;
    private final LlmJdbcChatCache shared;
    private final LlmSemanticChatCache index;
    private final boolean extendedText;
    private long bytes;

    LlmExactChatCache() {
        this(null);
    }

    LlmExactChatCache(LlmJdbcChatCache shared) {
        this(shared, false);
    }

    LlmExactChatCache(LlmJdbcChatCache shared, boolean extendedText) {
        this(MAX_ENTRIES, MAX_BYTES, System::nanoTime, shared, extendedText);
    }

    LlmExactChatCache(int maxEntries, int maxBytes, LongSupplier ticker) {
        this(maxEntries, maxBytes, ticker, null, false);
    }

    private LlmExactChatCache(
            int maxEntries, int maxBytes, LongSupplier ticker, LlmJdbcChatCache shared, boolean extendedText) {
        this.extendedText = extendedText;
        this.maxEntries = maxEntries;
        this.maxBytes = maxBytes;
        this.ticker = ticker;
        this.shared = shared;
        this.index = new LlmSemanticChatCache(ticker);
    }

    LlmJdbcChatCache shared() {
        return shared;
    }

    LlmRegistry.CacheBackend resolve(LlmRegistry.CacheBackend backend) {
        if (backend != LlmRegistry.CacheBackend.AUTO) return backend;
        return shared == null ? LlmRegistry.CacheBackend.MEMORY : LlmRegistry.CacheBackend.SHARED;
    }

    static Key key(ObjectNode request, String credentialId, List<LlmRegistry.Route> routes, long policyRevision) {
        return key(request, credentialId, routes, policyRevision, false, LlmRegistry.CacheScope.CALLER);
    }

    static Key key(
            ObjectNode request, String credentialId, List<LlmRegistry.Route> routes, LlmRegistry.ChatPolicy policy) {
        return key(request, credentialId, routes, policy, false);
    }

    static Key key(
            ObjectNode request,
            String credentialId,
            List<LlmRegistry.Route> routes,
            LlmRegistry.ChatPolicy policy,
            boolean exactTextBlocks) {
        return key(request, credentialId, routes, policy, exactTextBlocks, false);
    }

    static Key key(
            ObjectNode request,
            String credentialId,
            List<LlmRegistry.Route> routes,
            LlmRegistry.ChatPolicy policy,
            boolean exactTextBlocks,
            boolean exactJsonObject) {
        return key(request, credentialId, routes, policy, exactTextBlocks, exactJsonObject, false);
    }

    Key requestKey(
            ObjectNode request,
            String credentialId,
            List<LlmRegistry.Route> routes,
            LlmRegistry.ChatPolicy policy,
            boolean exactTextBlocks,
            boolean exactJsonObject) {
        return key(request, credentialId, routes, policy, exactTextBlocks, exactJsonObject, extendedText);
    }

    private static Key key(
            ObjectNode request,
            String credentialId,
            List<LlmRegistry.Route> routes,
            LlmRegistry.ChatPolicy policy,
            boolean exactTextBlocks,
            boolean exactJsonObject,
            boolean extendedText) {
        var semantic = policy.semanticCache();
        boolean json = exactJsonObject && jsonObjectFormat(request);
        // JSON-object requests reuse text blocks only on the explicit opt-in; include_history never grants it.
        boolean textBlocks = (exactTextBlocks || !json && semantic != null && semantic.includeHistory())
                && eligible(request, true, json)
                && LlmSemanticChatCache.boundedText(request.path("messages"), true, false) != null;
        // Match the JSON-object route filter on lookup and on revalidation.
        var targets = json
                ? routes.stream()
                        .filter(route -> LlmRegistry.openAiChatWire(route.adapter())
                                || LlmStructuredOutput.translated(route.adapter(), route.providerModel(), request))
                        .toList()
                : routes;
        return key(
                request,
                credentialId,
                targets,
                policy.version(),
                textBlocks,
                policy.cacheScope(),
                json,
                extendedText && !json && policy.cacheScope() == LlmRegistry.CacheScope.CALLER);
    }

    static boolean exactExtendedText(String raw) {
        return setting(raw, EXTENDED_TEXT_SETTING);
    }

    static boolean exactTextBlocks(String raw) {
        return setting(raw, TEXT_BLOCKS_SETTING);
    }

    static boolean exactJsonObject(String raw) {
        return setting(raw, JSON_OBJECT_SETTING);
    }

    /** Null or blank input is false; anything other than true or false is rejected. */
    private static boolean setting(String raw, String name) {
        if (raw == null) return false;
        String value = raw.strip();
        if (value.isEmpty()) return false;
        if (value.equalsIgnoreCase("true")) return true;
        if (value.equalsIgnoreCase("false")) return false;
        throw new IllegalArgumentException(name + " must be true or false");
    }

    static Key key(
            ObjectNode request,
            String credentialId,
            List<LlmRegistry.Route> routes,
            long policyRevision,
            boolean textBlocks,
            LlmRegistry.CacheScope scope) {
        return key(request, credentialId, routes, policyRevision, textBlocks, scope, false, false);
    }

    private static Key key(
            ObjectNode request,
            String credentialId,
            List<LlmRegistry.Route> routes,
            long policyRevision,
            boolean textBlocks,
            LlmRegistry.CacheScope scope,
            boolean json,
            boolean extendedText) {
        if (credentialId == null || !eligible(request, textBlocks, json) || routes.isEmpty()) return null;
        var first = routes.getFirst();
        var fingerprint = JSON.createArrayNode().add(first.teamId()).add(first.modelId());
        // Team-scoped reuse deliberately omits the caller credential from the namespace; an object marker occupying
        // the credential slot keeps team keys disjoint from every caller-scoped fingerprint, whose slot is textual.
        if (scope == LlmRegistry.CacheScope.TEAM) {
            fingerprint.add(JSON.createObjectNode().put("cache_scope", "team"));
        } else {
            fingerprint.add(credentialId);
        }
        fingerprint.add(policyRevision).add(canonical(request));
        // Mixed-version replicas must not read replies admitted only by another replica's opt-in.
        if (extendedText) fingerprint.add("extended_text_v1");
        var configuredTargets = fingerprint.addArray();
        for (var route : routes) {
            if (route.strategy() != LlmRegistry.RoutingStrategy.FAILOVER) return null;
            var target = configuredTargets
                    .addArray()
                    .add(route.modelVersion())
                    .add(route.providerId())
                    .add(route.providerVersion())
                    .add(route.baseUrl())
                    .add(route.priority())
                    .add(route.adapter())
                    .add(route.weight())
                    .add(route.providerModel())
                    .add(route.capability() == null ? null : route.capability().wireName())
                    .add(route.retryPolicy().toJson());
            if (route.health() != null) {
                target.add(route.health().target().modelId())
                        .add(route.health().target().policy().toJson());
            }
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsBytes(fingerprint));
            return new Key(HexFormat.of().formatHex(digest), json, extendedText);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    static boolean eligible(ObjectNode request) {
        return eligible(request, false);
    }

    static boolean eligible(ObjectNode request, boolean textBlocks) {
        return eligible(request, textBlocks, false);
    }

    private static boolean eligible(ObjectNode request, boolean textBlocks, boolean jsonObject) {
        if (!REQUEST_FIELDS.containsAll(request.propertyNames())
                || request.path("stream").asBoolean(false)) return false;
        var format = request.get("response_format");
        if (!jsonObject && format != null && !textEquals(format.path("type"), "text")) return false;
        for (var message : request.path("messages")) {
            var role = message.path("role");
            if (!role.isTextual()
                    || !ROLES.contains(role.textValue())
                    || !MESSAGE_FIELDS.containsAll(message.propertyNames())) return false;
            var content = message.path("content");
            if (content.isTextual()) {
                if (!OpenAiChatJson.wellFormedUnicode(content.textValue())) return false;
            } else {
                if (!textBlocks || !OpenAiChatContent.valid(content, false)) return false;
                // Joining blocks first could turn two lone surrogates into a valid pair.
                for (var part : content) {
                    if (!OpenAiChatJson.wellFormedUnicode(part.path("text").textValue())) return false;
                }
            }
        }
        var stop = request.get("stop");
        return stop == null || wellFormedStop(stop);
    }

    private static boolean wellFormedStop(JsonNode stop) {
        if (!stop.isArray()) return stop.isTextual() && OpenAiChatJson.wellFormedUnicode(stop.textValue());
        for (var element : stop) {
            if (!element.isTextual() || !OpenAiChatJson.wellFormedUnicode(element.textValue())) return false;
        }
        return true;
    }

    private static boolean jsonObjectFormat(ObjectNode request) {
        var format = request.get("response_format");
        return format != null && format.size() == 1 && textEquals(format.path("type"), "json_object");
    }

    private static JsonNode canonical(JsonNode node) {
        if (node.isObject()) {
            var sorted = JSON.createObjectNode();
            node.propertyNames().stream().sorted().forEach(field -> sorted.set(field, canonical(node.get(field))));
            return sorted;
        }
        if (node.isArray()) {
            var array = JSON.createArrayNode();
            for (var item : node) array.add(canonical(item));
            return array;
        }
        return node;
    }

    GatewayResponse get(Key key) {
        var hit = read(key);
        return hit == null ? null : hit.response();
    }

    GatewayResponse get(Key key, LlmRegistry.CacheBackend backend) {
        if (backend == LlmRegistry.CacheBackend.MEMORY) return get(key);
        if (key == null || shared == null) return null;
        var snapshot = shared.read(key, MAX_ENTRY_BYTES);
        return snapshot == null ? null : sharedReplay(snapshot.value(), key.jsonObject(), key.extendedText());
    }

    SharedHit readShared(LlmJdbcChatCache.Match match) {
        var snapshot = shared.read(match, MAX_ENTRY_BYTES);
        if (snapshot == null) return null;
        // Semantic matches never carry a JSON-object key; exact shared keys are replayed through get(Key, backend).
        var response = sharedReplay(snapshot.value(), false, false);
        return response == null ? null : new SharedHit(response, snapshot);
    }

    void promoteShared(LlmJdbcChatCache.Match matched, Key requested, SharedHit served) {
        shared.promote(matched, requested, served.entry());
    }

    private static GatewayResponse sharedReplay(byte[] value, boolean jsonObject, boolean extendedText) {
        if (value == null) return null;
        var body = replay(value);
        return body != null && reuse(body, jsonObject, extendedText) != Reuse.INVALID
                ? OpenAiApi.json(200, body)
                : null;
    }

    SemanticHit readSimilar(LlmSemanticProbe.Result embedding, double threshold) {
        LlmSemanticChatCache.Match match;
        Entry entry;
        lock.lock();
        try {
            // Select a vector and capture its immutable reply in one operation. A concurrent
            // refresh must never substitute a different reply under the same digest.
            match = index.find(embedding.query(), embedding.vector(), threshold);
            if (match == null) return null;
            entry = entries.get(match.key());
        } finally {
            lock.unlock();
        }
        var hit = decode(match.key(), entry);
        return hit == null ? null : new SemanticHit(match.key(), match.similarity(), hit);
    }

    Hit read(Key key) {
        return key == null ? null : decode(key, lookup(key));
    }

    private static Hit decode(Key key, Entry entry) {
        if (entry == null) return null;
        // Memory entries are immutable, but the stored payload is rechecked on every replay.
        var body = replay(entry.replay());
        return body == null
                        || (key.jsonObject() || key.extendedText())
                                && reuse(body, key.jsonObject(), key.extendedText()) == Reuse.INVALID
                ? null
                : new Hit(OpenAiApi.json(200, body), entry);
    }

    private static ObjectNode replay(byte[] entry) {
        // Each replay gets a fresh public response identity and no provider headers.
        ObjectNode body = OpenAiChatJson.object(entry);
        if (body == null) return null;
        return body.put("id", "chatcmpl-" + UUID.randomUUID())
                .put("created", Instant.now().getEpochSecond());
    }

    void promote(Key matched, Key requested, Hit served) {
        lock.lock();
        try {
            if (matched.equals(requested) || lookup(matched) != served.entry() || lookup(requested) != null) return;
            save(requested, served.entry());
        } finally {
            lock.unlock();
        }
    }

    private Entry lookup(Key key) {
        lock.lock();
        try {
            var entry = entries.get(key);
            if (entry == null || !entry.expired(ticker.getAsLong())) return entry;
            bytes -= entries.remove(key).replay().length;
            index.remove(key);
            return null;
        } finally {
            lock.unlock();
        }
    }

    boolean put(Key key, GatewayResponse response, int ttlSeconds) {
        return put(key, response, ttlSeconds, LlmRegistry.CacheBackend.MEMORY, null);
    }

    boolean put(
            Key key,
            GatewayResponse response,
            int ttlSeconds,
            LlmRegistry.CacheBackend backend,
            LlmSemanticProbe.Result semantic) {
        if (key == null
                || (backend == LlmRegistry.CacheBackend.SHARED && shared == null)
                || ttlSeconds < 1
                || ttlSeconds > MAX_TTL_SECONDS
                || response.streaming()
                || response.status() != 200
                || !JsonContentType.matches(response.headers().get("content-type"))) return false;
        byte[] body = response.body();
        if (body.length > MAX_ENTRY_BYTES || body.length > maxBytes) return false;
        var replay = OpenAiChatJson.object(body);
        if (replay == null) return false;
        var reuse = reuse(replay, key.jsonObject(), key.extendedText());
        if (reuse == Reuse.INVALID) return false;
        // A refusal, truncated text or an empty completion is meaningful only for this exact request.
        if (reuse == Reuse.EXACT_ONLY) semantic = null;
        replay.remove(List.of("id", "created"));
        byte[] encoded = JSON.writeValueAsBytes(replay);
        if (maxEntries < 1 || encoded.length > maxBytes) return false;
        if (backend == LlmRegistry.CacheBackend.SHARED) return shared.put(key, encoded, ttlSeconds, semantic);
        lock.lock();
        try {
            long now = ticker.getAsLong();
            save(key, new Entry(encoded, now + TimeUnit.SECONDS.toNanos(ttlSeconds)));
            if (semantic != null) index.put(semantic.query(), semantic.vector(), key, ttlSeconds, now);
        } finally {
            lock.unlock();
        }
        return true;
    }

    // Both callers hold the cache lock. Promotion is exact-only and keeps the original deadline.
    private void save(Key key, Entry entry) {
        var previous = entries.put(key, entry);
        bytes += entry.replay().length;
        if (previous != null) {
            bytes -= previous.replay().length;
            index.remove(key);
        }
        while (entries.size() > maxEntries || bytes > maxBytes) {
            var evicted = entries.pollFirstEntry();
            bytes -= evicted.getValue().replay().length;
            index.remove(evicted.getKey());
        }
    }

    private enum Reuse {
        INVALID,
        EXACT_ONLY,
        SEMANTIC
    }

    private static Reuse reuse(ObjectNode parsed, boolean jsonObject, boolean extendedText) {
        if (!validCompletion(parsed)) return Reuse.INVALID;
        var choice = parsed.path("choices").path(0);
        var message = choice.path("message");
        var content = message.path("content");
        var finish = choice.path("finish_reason");
        boolean stop = textEquals(finish, "stop");
        boolean extended = extendedText && !jsonObject;
        if (message.has("refusal")) {
            var refusal = message.path("refusal");
            return extended
                            && stop
                            && content.isNull()
                            && nonempty(refusal)
                            && OpenAiChatJson.wellFormedUnicode(refusal.textValue())
                    ? Reuse.EXACT_ONLY
                    : Reuse.INVALID;
        }
        if (extended && stop && textEquals(content, "")) return Reuse.EXACT_ONLY;
        if (!nonempty(content) || !OpenAiChatJson.wellFormedUnicode(content.textValue())) return Reuse.INVALID;
        if (!stop) return extended && textEquals(finish, "length") ? Reuse.EXACT_ONLY : Reuse.INVALID;
        if (!jsonObject) return Reuse.SEMANTIC;
        return OpenAiChatJson.losslessJsonContent(content.textValue()) ? Reuse.EXACT_ONLY : Reuse.INVALID;
    }

    private static boolean validCompletion(ObjectNode parsed) {
        if (!RESPONSE_FIELDS.containsAll(parsed.propertyNames())
                || !textEquals(parsed.path("object"), "chat.completion")
                || !nonempty(parsed.path("id"))
                || !nonempty(parsed.path("model"))
                || !OpenAiChatJson.wellFormedUnicode(parsed.path("model").textValue())
                || !whole(parsed.path("created"))) return false;
        var choices = parsed.path("choices");
        if (!choices.isArray() || choices.size() != 1) return false;
        var choice = choices.get(0);
        var index = choice.path("index");
        var message = choice.path("message");
        if (!CHOICE_FIELDS.containsAll(choice.propertyNames())
                || !whole(index)
                || index.longValue() != 0
                || !REPLY_FIELDS.containsAll(message.propertyNames())
                || !textEquals(message.path("role"), "assistant")) return false;
        if (parsed.has("usage")) {
            // The adapter already normalized reported usage. Decline payloads outside that contract.
            var copy = JSON.createObjectNode();
            try {
                OpenAiChatJson.copyUsage(parsed.get("usage"), copy);
                OpenAiChatJson.checkChoiceTotal(OpenAiChatJson.reported(copy.get("usage")));
            } catch (OpenAiApi.Failure invalid) {
                return false;
            }
            if (!copy.get("usage")
                    .equals((left, right) -> left.toString().compareTo(right.toString()), parsed.get("usage")))
                return false;
        }
        return true;
    }
}

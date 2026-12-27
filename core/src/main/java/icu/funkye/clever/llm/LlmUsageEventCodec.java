package icu.funkye.clever.llm;

import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot;

import java.io.*;
import java.math.BigDecimal;
import java.util.*;

/**
 * Versioned, explicit accounting projection inside authenticated journal entries.
 * No provider parameters, request/response content, authentication material or admission snapshots.
 * Callers must authenticate ciphertext before decoding. Never log the plaintext projection.
 */
final class LlmUsageEventCodec {
    // V1/V2 charge estimates. V3/V4 preserve the same payload but explicitly exclude this estimate.
    // An old reader must reject an excluded estimate before delivery, never silently charge it.
    private static final int V1 = 0x434c5501;
    private static final int V2 = 0x434c5502;
    private static final int V3 = 0x434c5503;
    private static final int V4 = 0x434c5504;
    private static final int MAX_BYTES =
            256 * 1024 - 12 - 16; // Encrypted record includes the nonce and authentication tag.

    private LlmUsageEventCodec() {}

    record Receipt(LlmUsageEvent.AttemptCompleted event, LlmEstimatedQuota estimates) {
        Receipt {
            Objects.requireNonNull(event);
            Objects.requireNonNull(estimates);
            if (estimates == LlmEstimatedQuota.EXCLUDE
                    && (event.counts() == null || !event.counts().estimated()))
                throw new IllegalArgumentException("Expected estimated usage");
        }

        static Receipt capture(LlmUsageEvent.AttemptCompleted event, LlmEstimatedQuota policy) {
            return new Receipt(
                    event, event.counts() != null && event.counts().estimated() ? policy : LlmEstimatedQuota.CHARGE);
        }

        boolean sameAttempt(Receipt other) {
            return estimates == other.estimates
                    && event.key().equals(other.event().key());
        }
    }

    static byte[] encode(Receipt receipt) throws IOException {
        var e = receipt.event();
        var bytes = new ByteArrayOutputStream(512);
        try (var out = new DataOutputStream(bytes)) {
            var tags = e.model().budgetTags();
            boolean tagged = !tags.equals(LlmBudgetTags.EMPTY);
            if (receipt.estimates() == LlmEstimatedQuota.EXCLUDE) out.writeInt(tagged ? V4 : V3);
            else out.writeInt(tagged ? V2 : V1);
            out.writeUTF(e.key().requestId());
            out.writeInt(e.key().attempt());
            out.writeUTF(e.credentialId());
            var m = e.model();
            out.writeUTF(m.id());
            out.writeUTF(m.teamId());
            out.writeUTF(m.name());
            out.writeUTF(m.providerId());
            out.writeUTF(m.providerModel());
            out.writeBoolean(m.enabled());
            out.writeLong(m.version());
            out.writeUTF(m.capability().name());
            text(out, m.catalogModelId());
            tags(out, m.selectedProviderTags());
            text(out, m.selectedAccountId());
            tags(out, m.selectedAccountTags());
            text(out, m.selectedMemberId());
            if (tagged) {
                tags(out, tags.caller());
                tags(out, tags.model());
                tags(out, tags.target());
            }
            out.writeBoolean(e.streaming());
            out.writeLong(e.startedMillis());
            out.writeLong(e.leaseMillis());
            out.writeBoolean(e.countOnly());
            var a = e.route();
            out.writeBoolean(a != null);
            if (a != null) {
                out.writeUTF(a.kind().name());
                out.writeLong(a.providerVersion());
                out.writeLong(a.leaseMillis());
                number(out, a.priceVersion());
                out.writeByte(a.fallback() == null ? 0 : a.fallback() ? 1 : 2);
                pricing(out, a.selectedPrice());
                out.writeBoolean(a.priceCaptured());
                var attr = a.attribution();
                out.writeBoolean(attr != null);
                if (attr != null) {
                    out.writeUTF(attr.userKey());
                    text(out, attr.issuerKey());
                    text(out, attr.mappingKey());
                }
            }
            text(out, e.accountId());
            pricing(out, e.pricing());
            out.writeInt(e.quotaScopes().size());
            for (var scope : e.quotaScopes()) out.writeUTF(scope.name());
            out.writeInt(e.rates().size());
            for (var r : e.rates()) {
                out.writeUTF(r.policy());
                out.writeLong(r.version());
                out.writeUTF(r.bucket());
                out.writeUTF(r.window().name());
                out.writeLong(r.slot());
            }
            out.writeUTF(e.outcome().name());
            var c = e.counts();
            out.writeBoolean(c != null);
            if (c != null) {
                out.writeLong(c.input());
                out.writeLong(c.output());
                number(out, c.cached());
                out.writeLong(c.total());
                number(out, c.cacheCreation());
                out.writeBoolean(c.estimated());
            }
            number(out, e.audioMillis());
            out.writeLong(e.duration());
            number(out, e.first());
            out.writeBoolean(e.refundable());
            out.writeBoolean(e.audio());
        }
        if (bytes.size() > MAX_BYTES) throw invalid();
        return bytes.toByteArray();
    }

    static Receipt decode(byte[] bytes) throws IOException {
        if (bytes.length > MAX_BYTES) throw invalid();
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            int format = in.readInt();
            if (format < V1 || format > V4) throw invalid();
            var key = new LlmUsageStore.Key(in.readUTF(), in.readInt());
            String caller = in.readUTF();
            var model = new LlmRegistry.Model(
                    in.readUTF(),
                    in.readUTF(),
                    in.readUTF(),
                    in.readUTF(),
                    in.readUTF(),
                    in.readBoolean(),
                    in.readLong(),
                    LlmRegistry.Capability.valueOf(in.readUTF()),
                    text(in),
                    null,
                    tags(in),
                    text(in),
                    tags(in),
                    text(in));
            if (format == V2 || format == V4)
                model = model.withBudgetTags(
                        new LlmBudgetTags(tags(in, LlmBudgetTags.MAX_EFFECTIVE), tags(in), tags(in)));
            boolean stream = in.readBoolean();
            long started = in.readLong(), lease = in.readLong();
            boolean count = in.readBoolean();
            LlmRoutingSignal.Attempt attempt = null;
            if (in.readBoolean()) {
                var kind = LlmRoutingSignal.Kind.valueOf(in.readUTF());
                long version = in.readLong(), routeLease = in.readLong();
                Long priceVersion = number(in);
                Boolean fallback =
                        switch (in.readUnsignedByte()) {
                            case 0 -> null;
                            case 1 -> true;
                            case 2 -> false;
                            default -> throw invalid();
                        };
                attempt = new LlmRoutingSignal.Attempt(
                        kind, version, routeLease, priceVersion, fallback, pricing(in), in.readBoolean());
                if (in.readBoolean())
                    attempt = attempt.withAttribution(new LlmUsageAttribution(in.readUTF(), text(in), text(in)));
            }
            String account = text(in);
            var price = pricing(in);
            var scopes = new ArrayList<LlmQuotaStore.Scope>();
            for (int n = size(in, LlmQuotaStore.Scope.values().length); n > 0; n--)
                scopes.add(LlmQuotaStore.Scope.valueOf(in.readUTF()));
            var rates = new ArrayList<JdbcLlmQuotaSnapshot.DeferredRate>();
            for (int n = size(in, 2 * LlmQuotaPolicy.MAX_POLICIES_PER_SCOPE); n > 0; n--)
                rates.add(new JdbcLlmQuotaSnapshot.DeferredRate(
                        in.readUTF(),
                        in.readLong(),
                        in.readUTF(),
                        LlmQuotaPolicy.Window.valueOf(in.readUTF()),
                        in.readLong()));
            var outcome = LlmStreamOutcome.valueOf(in.readUTF());
            var counts = in.readBoolean()
                    ? new LlmUsageStore.Counts(
                            in.readLong(), in.readLong(), number(in), in.readLong(), number(in), in.readBoolean())
                    : null;
            var event = new LlmUsageEvent.AttemptCompleted(
                    key,
                    caller,
                    model,
                    stream,
                    started,
                    lease,
                    count,
                    attempt,
                    account,
                    price,
                    scopes,
                    rates,
                    outcome,
                    counts,
                    number(in),
                    in.readLong(),
                    number(in),
                    in.readBoolean(),
                    in.readBoolean());
            if (in.read() != -1) throw invalid();
            return new Receipt(event, format >= V3 ? LlmEstimatedQuota.EXCLUDE : LlmEstimatedQuota.CHARGE);
        } catch (IOException | RuntimeException malformed) {
            throw invalid();
        }
    }

    private static IOException invalid() {
        return new IOException("Invalid billing journal event");
    }

    private static int size(DataInputStream in, int max) throws IOException {
        int size = in.readInt();
        if (size < 0 || size > max) throw invalid();
        return size;
    }

    private static void text(DataOutputStream out, String s) throws IOException {
        out.writeBoolean(s != null);
        if (s != null) out.writeUTF(s);
    }

    private static String text(DataInputStream in) throws IOException {
        return in.readBoolean() ? in.readUTF() : null;
    }

    private static void number(DataOutputStream out, Long v) throws IOException {
        out.writeBoolean(v != null);
        if (v != null) out.writeLong(v);
    }

    private static Long number(DataInputStream in) throws IOException {
        return in.readBoolean() ? in.readLong() : null;
    }

    private static void tags(DataOutputStream out, Map<String, String> tags) throws IOException {
        out.writeInt(tags.size());
        for (var tag : tags.entrySet()) {
            out.writeUTF(tag.getKey());
            out.writeUTF(tag.getValue());
        }
    }

    private static Map<String, String> tags(DataInputStream in) throws IOException {
        return tags(in, 32);
    }

    private static Map<String, String> tags(DataInputStream in, int max) throws IOException {
        var tags = new HashMap<String, String>();
        for (int n = size(in, max); n > 0; n--) if (tags.put(in.readUTF(), in.readUTF()) != null) throw invalid();
        return tags;
    }

    private static void pricing(DataOutputStream out, LlmSpendStore.Pricing pricing) throws IOException {
        out.writeBoolean(pricing != null);
        if (pricing == null) return;
        out.writeLong(pricing.version());
        var p = pricing.price();
        out.writeBoolean(p != null);
        if (p == null) return;
        out.writeUTF(p.currency().name());
        out.writeUTF(p.input().toString());
        out.writeUTF(p.cachedInput().toString());
        out.writeUTF(p.output().toString());
        out.writeUTF(p.hold().toString());
        text(out, p.audioPerSecond() == null ? null : p.audioPerSecond().toString());
    }

    private static LlmSpendStore.Pricing pricing(DataInputStream in) throws IOException {
        if (!in.readBoolean()) return null;
        long version = in.readLong();
        if (!in.readBoolean()) return new LlmSpendStore.Pricing(version, null);
        var currency = LlmSpendStore.Currency.valueOf(in.readUTF());
        var input = new BigDecimal(in.readUTF());
        var cached = new BigDecimal(in.readUTF());
        var output = new BigDecimal(in.readUTF());
        var hold = new BigDecimal(in.readUTF());
        String audio = text(in);
        return new LlmSpendStore.Pricing(
                version,
                new LlmSpendStore.Price(
                        currency, input, cached, output, hold, audio == null ? null : new BigDecimal(audio)));
    }
}

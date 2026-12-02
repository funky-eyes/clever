package icu.funkye.clever.llm;

import icu.funkye.clever.routing.GatewayRequest;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class LlmClientIpTest {
    @Test
    void trustsOnlyTheImmediateConfiguredPeerAndUsesTheRightmostAddressByDefault() {
        var trusted = new LlmClientIp(List.of("127.0.0.1", "10.10.0.0/16"), false);
        var hop = Map.of("X-Forwarded-For", List.of("198.51.100.17, 10.10.1.7:8443"));
        assertEquals(ip("127.0.0.1"), LlmClientIp.DIRECT.resolve(request("127.0.0.1", hop)));
        assertEquals(ip("192.168.1.3"), trusted.resolve(request("192.168.1.3", hop)));
        assertEquals(ip("10.10.1.7"), trusted.resolve(request("127.0.0.1", hop)));
        assertEquals(ip("127.0.0.1"), trusted.resolve(request("127.0.0.1", Map.of())));
        assertNull(trusted.resolve(request(null, hop)));
    }

    @Test
    void walksRepeatedFieldsFromTheTrustedEndAndNeverUsesHostnameResolution() {
        var recursive = new LlmClientIp(List.of("127.0.0.1/32", "10.10.0.0/16", "2001:db8:abcd::/48"), true);
        Map<String, List<String>> headers = new LinkedHashMap<>();
        headers.put("X-Forwarded-For", List.of("192.0.2.2, 198.51.100.17"));
        headers.put("x-forwarded-for", List.of("localhost, \t10.10.1.7, [2001:db8:abcd::4]:443"));
        assertEquals(ip("198.51.100.17"), recursive.resolve(request("127.0.0.1", headers)));
        assertEquals(
                ip("10.10.1.7"),
                recursive.resolve(
                        request("127.0.0.1", Map.of("x-forwarded-for", List.of("10.10.1.7, 2001:db8:abcd::4")))));
        assertEquals(
                ip("127.0.0.1"),
                recursive.resolve(request(
                        "127.0.0.1", Map.of("x-forwarded-for", List.of("localhost, 127.1, [::1]bad, 123456")))));
        assertNull(
                recursive.resolve(request("127.0.0.1", Map.of("x-forwarded-for", List.of("10.10.1.7,".repeat(130))))));
    }

    @Test
    void resolvesFromWireValuesAfterHeaderTransforms() {
        var trusted = new LlmClientIp(List.of("127.0.0.1/32"), false);
        var injected = Map.of("x-forwarded-for", List.of("192.0.2.1"));
        var wire = request("127.0.0.1", Map.of("X-Forwarded-For", List.of("203.0.113.8")));
        assertEquals(
                ip("203.0.113.8"), trusted.resolve(wire.withHeaders(injected).withPathParams(Map.of())));
        assertEquals(
                ip("127.0.0.1"), trusted.resolve(request("127.0.0.1", Map.of()).withHeaders(injected)));
    }

    @Test
    void matchesNumericPrefixesIncludingMappedAddressesAndRejectsMalformedConfiguration() {
        var ranges = new LlmIpRanges(List.of("192.0.2.128/25", "2001:db8:1234::/49", "::ffff:198.51.100.0/120"));
        assertTrue(ranges.contains(ip("::ffff:192.0.2.128")));
        assertTrue(ranges.contains(ip("192.0.2.255")));
        assertFalse(ranges.contains(ip("192.0.2.127")));
        assertTrue(ranges.contains(ip("2001:db8:1234:7fff::1")));
        assertFalse(ranges.contains(ip("2001:db8:1234:8000::1")));
        assertTrue(ranges.contains(ip("198.51.100.255")));
        assertFalse(ranges.contains(ip("198.51.101.1")));
        assertFalse(ranges.contains(null));
        for (String raw : List.of("localhost/32", "127.1", "192.168.1.1/33", "01.2.3.4/8", "fe80::1%lo", "::/129")) {
            assertThrows(IllegalArgumentException.class, () -> new LlmIpRanges(List.of(raw)));
        }
    }

    private static InetAddress ip(String value) {
        return InetAddress.ofLiteral(value);
    }

    private static GatewayRequest request(String peer, Map<String, List<String>> headers) {
        return new GatewayRequest(
                "POST",
                "/v1/chat/completions",
                null,
                headers,
                new byte[0],
                peer == null ? null : new InetSocketAddress(ip(peer), 12345));
    }
}

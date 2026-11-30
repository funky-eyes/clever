package icu.funkye.clever.upstream;

import org.apache.hc.core5.http.HttpResponse;

import java.net.http.HttpHeaders;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

final class ApacheAsyncSupport {
    private ApacheAsyncSupport() {}

    static HttpHeaders headers(HttpResponse response) {
        var values = new TreeMap<String, List<String>>(String.CASE_INSENSITIVE_ORDER);
        for (var header : response.getHeaders())
            values.computeIfAbsent(header.getName(), ignored -> new ArrayList<>())
                    .add(header.getValue());
        return HttpHeaders.of(values, (name, value) -> true);
    }
}

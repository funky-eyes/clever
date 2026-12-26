package icu.funkye.clever.llm;

import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.apache.hc.core5.http.ContentType;

import javax.xml.XMLConstants;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static icu.funkye.clever.llm.LlmAwsIdentity.unavailable;

/** Regional STS query API. Accept credentials only at the documented XML path. */
final class LlmAwsSts {
    private static final String NAMESPACE = "https://sts.amazonaws.com/doc/2011-06-15/";
    private static final List<String> CREDENTIALS =
            List.of("AssumeRoleWithWebIdentityResponse", "AssumeRoleWithWebIdentityResult", "Credentials");

    private LlmAwsSts() {}

    static LlmAwsIdentity.Keys assume(
            ApacheLlmTransport http, URI endpoint, String role, String name, String token, long deadline)
            throws IOException, InterruptedException {
        String form = "Action=AssumeRoleWithWebIdentity&Version=2011-06-15&RoleArn=" + encode(role)
                + "&RoleSessionName=" + encode(name) + "&WebIdentityToken=" + encode(token);
        var request = new ApacheLlmTransport.Request(
                endpoint, Map.of(), form.getBytes(StandardCharsets.US_ASCII), ContentType.APPLICATION_FORM_URLENCODED);
        var response = http.send(request, LlmCloudIdentity.remaining(deadline), 32768, RequestAbortSignal.NONE);
        if (response.statusCode() != 200) throw unavailable();
        return credentials(response.body());
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static LlmAwsIdentity.Keys credentials(byte[] bytes) throws IOException {
        var factory = XMLInputFactory.newDefaultFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        var path = new ArrayList<String>();
        var fields = new HashMap<String, String>();
        boolean seen = false;
        try {
            var reader = factory.createXMLStreamReader(new ByteArrayInputStream(bytes), "UTF-8");
            try {
                while (reader.hasNext()) {
                    switch (reader.next()) {
                        case XMLStreamConstants.START_ELEMENT -> {
                            if (path.size() >= 16 || !NAMESPACE.equals(reader.getNamespaceURI())) throw unavailable();
                            String key = reader.getLocalName();
                            if ("Error".equals(key)) throw unavailable();
                            if (path.equals(CREDENTIALS)) {
                                if (fields.putIfAbsent(key, reader.getElementText()) != null) throw unavailable();
                            } else {
                                path.add(key);
                                if (path.equals(CREDENTIALS)) {
                                    if (seen) throw unavailable();
                                    seen = true;
                                }
                            }
                        }
                        case XMLStreamConstants.END_ELEMENT -> path.removeLast();
                        case XMLStreamConstants.DTD, XMLStreamConstants.ENTITY_REFERENCE -> throw unavailable();
                        default -> {}
                    }
                }
            } finally {
                reader.close();
            }
        } catch (XMLStreamException malformed) {
            throw unavailable();
        }
        return LlmAwsIdentity.temporary(
                fields.get("AccessKeyId"),
                fields.get("SecretAccessKey"),
                fields.get("SessionToken"),
                fields.get("Expiration"));
    }
}

package icu.funkye.clever.grpc;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.EnumDescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.DescriptorProtos.MethodDescriptorProto;
import com.google.protobuf.DescriptorProtos.ServiceDescriptorProto;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Reflection-only protobuf descriptor projection; no generated application classes are required. */
public final class GrpcDescriptorCatalog {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final int MAX_METHODS = 4096;
    private static final int MAX_SCHEMA_MESSAGES = 128;
    private static final int MAX_FIELDS_PER_MESSAGE = 256;
    private final Map<String, DescriptorProto> messages = new LinkedHashMap<>();
    private final Map<String, EnumDescriptorProto> enums = new LinkedHashMap<>();
    private final List<ServiceEntry> services = new ArrayList<>();

    private GrpcDescriptorCatalog(FileDescriptorSet set) throws GrpcReflectionException {
        for (FileDescriptorProto file : set.getFileList()) indexFile(file);
    }

    public static CatalogResult build(FileDescriptorSet set) throws GrpcReflectionException {
        GrpcDescriptorCatalog catalog = new GrpcDescriptorCatalog(set);
        ArrayList<GrpcMethodDefinition> methods = new ArrayList<>();
        for (ServiceEntry service : catalog.services) {
            for (MethodDescriptorProto method : service.descriptor().getMethodList()) {
                if (methods.size() >= MAX_METHODS)
                    throw new GrpcReflectionException("gRPC reflection method limit exceeded");
                String input = normalizeType(method.getInputType());
                String output = normalizeType(method.getOutputType());
                methods.add(new GrpcMethodDefinition(
                        service.fullName(),
                        method.getName(),
                        service.fullName() + "." + method.getName(),
                        input,
                        output,
                        method.getClientStreaming(),
                        method.getServerStreaming(),
                        catalog.schema(input),
                        catalog.schema(output)));
            }
        }
        return new CatalogResult(catalog.services.size(), List.copyOf(methods));
    }

    private void indexFile(FileDescriptorProto file) throws GrpcReflectionException {
        String prefix = file.getPackage().isBlank() ? "" : file.getPackage() + ".";
        for (DescriptorProto message : file.getMessageTypeList()) indexMessage(prefix + message.getName(), message);
        for (EnumDescriptorProto value : file.getEnumTypeList())
            putUnique(enums, prefix + value.getName(), value, "enum");
        for (ServiceDescriptorProto service : file.getServiceList()) {
            String fullName = prefix + service.getName();
            if (isReflectionService(fullName)) continue;
            services.add(new ServiceEntry(fullName, service));
        }
    }

    private void indexMessage(String fullName, DescriptorProto message) throws GrpcReflectionException {
        putUnique(messages, fullName, message, "message");
        for (DescriptorProto nested : message.getNestedTypeList())
            indexMessage(fullName + "." + nested.getName(), nested);
        for (EnumDescriptorProto value : message.getEnumTypeList())
            putUnique(enums, fullName + "." + value.getName(), value, "enum");
    }

    private <T> void putUnique(Map<String, T> target, String name, T value, String kind)
            throws GrpcReflectionException {
        if (target.putIfAbsent(name, value) != null)
            throw new GrpcReflectionException("duplicate protobuf " + kind + " descriptor");
    }

    private ObjectNode schema(String rootType) throws GrpcReflectionException {
        DescriptorProto root = messages.get(rootType);
        if (root == null) return wellKnownSchema(rootType);
        SchemaBuild build = new SchemaBuild();
        ObjectNode rootSchema = build.messageSchema(rootType, root);
        build.expandReferences();
        if (!build.defs.isEmpty()) rootSchema.set("$defs", build.defs);
        return rootSchema;
    }

    private final class SchemaBuild {
        private final ArrayNode pending = JSON.createArrayNode();
        private final ArrayDeque<String> queue = new ArrayDeque<>();
        private final Set<String> seen = new LinkedHashSet<>();
        private final ObjectNode defs = JSON.createObjectNode();

        ObjectNode messageSchema(String type, DescriptorProto message) throws GrpcReflectionException {
            if (message.getFieldCount() > MAX_FIELDS_PER_MESSAGE)
                throw new GrpcReflectionException("protobuf message field limit exceeded");
            ObjectNode schema = JSON.createObjectNode().put("type", "object");
            ObjectNode properties = schema.putObject("properties");
            ArrayNode required = JSON.createArrayNode();
            for (FieldDescriptorProto field : message.getFieldList()) {
                String name = jsonName(field);
                properties.set(name, fieldSchema(field));
                if (field.getLabel() == FieldDescriptorProto.Label.LABEL_REQUIRED) required.add(name);
            }
            if (!required.isEmpty()) schema.set("required", required);
            schema.put("additionalProperties", false);
            return schema;
        }

        private ObjectNode fieldSchema(FieldDescriptorProto field) throws GrpcReflectionException {
            ObjectNode base;
            if (field.getType() == FieldDescriptorProto.Type.TYPE_MESSAGE) {
                String type = normalizeType(field.getTypeName());
                DescriptorProto message = messages.get(type);
                if (message != null && message.getOptions().getMapEntry()) {
                    if (message.getFieldCount() != 2)
                        throw new GrpcReflectionException("invalid protobuf map-entry descriptor");
                    ObjectNode map = JSON.createObjectNode().put("type", "object");
                    map.set(
                            "additionalProperties",
                            scalarOrRef(message.getFieldList().get(1)));
                    return map;
                }
                base = reference(type);
            } else if (field.getType() == FieldDescriptorProto.Type.TYPE_ENUM) {
                base = enumSchema(normalizeType(field.getTypeName()));
            } else {
                base = scalar(field.getType());
            }
            if (field.getLabel() == FieldDescriptorProto.Label.LABEL_REPEATED) {
                ObjectNode array = JSON.createObjectNode().put("type", "array");
                array.set("items", base);
                return array;
            }
            return base;
        }

        private ObjectNode scalarOrRef(FieldDescriptorProto field) throws GrpcReflectionException {
            if (field.getType() == FieldDescriptorProto.Type.TYPE_MESSAGE)
                return reference(normalizeType(field.getTypeName()));
            if (field.getType() == FieldDescriptorProto.Type.TYPE_ENUM)
                return enumSchema(normalizeType(field.getTypeName()));
            return scalar(field.getType());
        }

        private ObjectNode reference(String type) throws GrpcReflectionException {
            ObjectNode wellKnown = wellKnownOrNull(type);
            if (wellKnown != null) return wellKnown;
            if (!messages.containsKey(type))
                throw new GrpcReflectionException("protobuf message dependency is missing");
            if (!seen.contains(type)) queue.add(type);
            return JSON.createObjectNode().put("$ref", "#/$defs/" + type);
        }

        private void expandReferences() throws GrpcReflectionException {
            while (!queue.isEmpty()) {
                String type = queue.removeFirst();
                if (!seen.add(type)) continue;
                if (seen.size() > MAX_SCHEMA_MESSAGES)
                    throw new GrpcReflectionException("protobuf schema dependency limit exceeded");
                DescriptorProto message = messages.get(type);
                if (message == null) throw new GrpcReflectionException("protobuf message dependency is missing");
                defs.set(type, messageSchema(type, message));
            }
        }
    }

    private ObjectNode enumSchema(String type) throws GrpcReflectionException {
        EnumDescriptorProto value = enums.get(type);
        if (value == null) throw new GrpcReflectionException("protobuf enum dependency is missing");
        ObjectNode schema = JSON.createObjectNode().put("type", "string");
        ArrayNode values = schema.putArray("enum");
        value.getValueList().forEach(v -> values.add(v.getName()));
        return schema;
    }

    private static ObjectNode scalar(FieldDescriptorProto.Type type) throws GrpcReflectionException {
        ObjectNode schema = JSON.createObjectNode();
        return switch (type) {
            case TYPE_BOOL -> schema.put("type", "boolean");
            case TYPE_STRING -> schema.put("type", "string");
            case TYPE_BYTES -> schema.put("type", "string").put("contentEncoding", "base64");
            case TYPE_DOUBLE, TYPE_FLOAT -> {
                ArrayNode oneOf = schema.putArray("oneOf");
                oneOf.addObject().put("type", "number");
                ArrayNode special = oneOf.addObject().put("type", "string").putArray("enum");
                special.add("NaN").add("Infinity").add("-Infinity");
                yield schema;
            }
            case TYPE_INT32, TYPE_SINT32, TYPE_SFIXED32, TYPE_UINT32, TYPE_FIXED32 -> schema.put("type", "integer");
            case TYPE_INT64, TYPE_SINT64, TYPE_SFIXED64 ->
                schema.put("type", "string").put("pattern", "^-?[0-9]+$");
            case TYPE_UINT64, TYPE_FIXED64 -> schema.put("type", "string").put("pattern", "^[0-9]+$");
            default -> throw new GrpcReflectionException("unsupported protobuf scalar type");
        };
    }

    private static ObjectNode wellKnownSchema(String type) throws GrpcReflectionException {
        ObjectNode schema = wellKnownOrNull(type);
        if (schema == null) throw new GrpcReflectionException("protobuf message descriptor is missing");
        return schema;
    }

    private static ObjectNode wellKnownOrNull(String type) {
        return switch (type) {
            case "google.protobuf.Empty" ->
                JSON.createObjectNode().put("type", "object").put("additionalProperties", false);
            case "google.protobuf.Timestamp" ->
                JSON.createObjectNode().put("type", "string").put("format", "date-time");
            case "google.protobuf.Duration" ->
                JSON.createObjectNode().put("type", "string").put("pattern", "^-?[0-9]+(\\.[0-9]{1,9})?s$");
            case "google.protobuf.StringValue" -> JSON.createObjectNode().put("type", "string");
            case "google.protobuf.BoolValue" -> JSON.createObjectNode().put("type", "boolean");
            case "google.protobuf.BytesValue" ->
                JSON.createObjectNode().put("type", "string").put("contentEncoding", "base64");
            case "google.protobuf.DoubleValue", "google.protobuf.FloatValue" ->
                JSON.createObjectNode().put("type", "number");
            case "google.protobuf.Int32Value", "google.protobuf.UInt32Value" ->
                JSON.createObjectNode().put("type", "integer");
            case "google.protobuf.Int64Value" ->
                JSON.createObjectNode().put("type", "string").put("pattern", "^-?[0-9]+$");
            case "google.protobuf.UInt64Value" ->
                JSON.createObjectNode().put("type", "string").put("pattern", "^[0-9]+$");
            case "google.protobuf.Struct", "google.protobuf.Any" ->
                JSON.createObjectNode().put("type", "object");
            case "google.protobuf.ListValue" -> JSON.createObjectNode().put("type", "array");
            case "google.protobuf.Value" -> JSON.createObjectNode();
            default -> null;
        };
    }

    private static String normalizeType(String value) {
        return value != null && value.startsWith(".") ? value.substring(1) : value;
    }

    private static String jsonName(FieldDescriptorProto field) {
        if (field.hasJsonName() && !field.getJsonName().isBlank()) return field.getJsonName();
        String raw = field.getName();
        StringBuilder out = new StringBuilder(raw.length());
        boolean upper = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '_') {
                upper = true;
                continue;
            }
            out.append(upper ? Character.toUpperCase(c) : c);
            upper = false;
        }
        return out.toString();
    }

    private static boolean isReflectionService(String name) {
        return "grpc.reflection.v1.ServerReflection".equals(name)
                || "grpc.reflection.v1alpha.ServerReflection".equals(name);
    }

    private record ServiceEntry(String fullName, ServiceDescriptorProto descriptor) {}

    public record CatalogResult(int serviceCount, List<GrpcMethodDefinition> methods) {
        public CatalogResult {
            methods = List.copyOf(methods);
        }
    }
}

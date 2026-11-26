package icu.funkye.clever.grpc;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.DescriptorProtos.MethodDescriptorProto;
import com.google.protobuf.DescriptorProtos.ServiceDescriptorProto;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class GrpcDescriptorCatalogTest {
    @Test
    void convertsReflectedDescriptorsIntoBoundedProtobufJsonSchemas() throws Exception {
        DescriptorProto request = DescriptorProto.newBuilder()
                .setName("Request")
                .addField(FieldDescriptorProto.newBuilder()
                        .setName("user_name")
                        .setJsonName("userName")
                        .setNumber(1)
                        .setType(FieldDescriptorProto.Type.TYPE_STRING))
                .addField(FieldDescriptorProto.newBuilder()
                        .setName("large_count")
                        .setJsonName("largeCount")
                        .setNumber(2)
                        .setType(FieldDescriptorProto.Type.TYPE_INT64))
                .addField(FieldDescriptorProto.newBuilder()
                        .setName("labels")
                        .setNumber(3)
                        .setType(FieldDescriptorProto.Type.TYPE_STRING)
                        .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED))
                .build();
        DescriptorProto response = DescriptorProto.newBuilder()
                .setName("Response")
                .addField(FieldDescriptorProto.newBuilder()
                        .setName("ok")
                        .setNumber(1)
                        .setType(FieldDescriptorProto.Type.TYPE_BOOL))
                .build();
        ServiceDescriptorProto service = ServiceDescriptorProto.newBuilder()
                .setName("Echo")
                .addMethod(MethodDescriptorProto.newBuilder()
                        .setName("Call")
                        .setInputType(".demo.Request")
                        .setOutputType(".demo.Response"))
                .addMethod(MethodDescriptorProto.newBuilder()
                        .setName("Watch")
                        .setInputType(".demo.Request")
                        .setOutputType(".demo.Response")
                        .setServerStreaming(true))
                .build();
        FileDescriptorSet set = FileDescriptorSet.newBuilder()
                .addFile(FileDescriptorProto.newBuilder()
                        .setName("demo.proto")
                        .setPackage("demo")
                        .addMessageType(request)
                        .addMessageType(response)
                        .addService(service))
                .build();

        var result = GrpcDescriptorCatalog.build(set);
        assertThat(result.serviceCount()).isEqualTo(1);
        assertThat(result.methods()).hasSize(2);
        GrpcMethodDefinition call = result.methods().getFirst();
        assertThat(call.fullName()).isEqualTo("demo.Echo.Call");
        assertThat(call.inputSchema()
                        .path("properties")
                        .path("userName")
                        .path("type")
                        .asText())
                .isEqualTo("string");
        assertThat(call.inputSchema()
                        .path("properties")
                        .path("largeCount")
                        .path("type")
                        .asText())
                .isEqualTo("string");
        assertThat(call.inputSchema()
                        .path("properties")
                        .path("labels")
                        .path("type")
                        .asText())
                .isEqualTo("array");
        assertThat(result.methods().get(1).serverStreaming()).isTrue();
    }
}

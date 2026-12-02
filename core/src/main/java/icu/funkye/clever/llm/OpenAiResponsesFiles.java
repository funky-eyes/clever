package icu.funkye.clever.llm;

import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Set;

import static icu.funkye.clever.llm.OpenAiApi.Failure;
import static icu.funkye.clever.llm.OpenAiResponses.matches;

/** Resolves team-owned PDF handles and fences their identity again immediately before inference. */
final class OpenAiResponsesFiles {
    static final long MAX_PDF_BYTES = 50_000_000;
    private static final Set<String> PDF_PURPOSES = Set.of("user_data", "assistants");
    private static final Set<String> FILE_STATUSES = Set.of("uploaded", "processed");

    private final LlmFileStore files;
    private final LlmCallerAccess access;
    private final LlmCallerAccess.Caller caller;
    private final String team;
    private final Map<String, LlmFileStore.Entry> entries;
    private final long pdfBytes;

    private OpenAiResponsesFiles(
            LlmFileStore files,
            LlmCallerAccess access,
            LlmCallerAccess.Caller caller,
            String team,
            Map<String, LlmFileStore.Entry> entries,
            long pdfBytes) {
        this.files = files;
        this.access = access;
        this.caller = caller;
        this.team = team;
        this.entries = Map.copyOf(entries);
        this.pdfBytes = pdfBytes;
    }

    static OpenAiResponsesFiles bind(
            LlmFileStore files, LlmCallerAccess access, LlmCallerAccess.Caller caller, OpenAiResponsesMedia.Input input)
            throws Exception {
        if (input.fileIds().isEmpty()) return null;
        if (files == null) throw OpenAiFiles.notFound();
        String team = LlmCallerAccess.team(caller.current());
        var entries = files.findVisible(team, caller.credentialId(), Set.copyOf(input.fileIds()));
        long totalBytes = input.inlinePdfBytes();
        for (String id : input.fileIds()) {
            var entry = entries.get(id);
            if (entry == null || !team.equals(entry.teamId()) || !id.equals(entry.id()) || !validPdf(entry))
                throw OpenAiFiles.notFound();
            OpenAiFilesWire.upstreamId(entry.upstreamId());
            totalBytes += entry.bytes();
            if (totalBytes > MAX_PDF_BYTES) throw Failure.invalid("input", "PDF attachments exceed 50 MB.");
        }
        var bound = new OpenAiResponsesFiles(files, access, caller, team, entries, totalBytes);
        bound.checkAliasAccess();
        return bound;
    }

    private static boolean validPdf(LlmFileStore.Entry entry) {
        return PDF_PURPOSES.contains(entry.purpose())
                && OpenAiResponsesMedia.validFilename(entry.filename())
                && entry.bytes() > 0
                && entry.bytes() < MAX_PDF_BYTES
                && (entry.status() == null || FILE_STATUSES.contains(entry.status()));
    }

    boolean supports(String provider, long version) {
        return entries.values().stream()
                .allMatch(entry -> provider.equals(entry.providerId()) && version == entry.providerVersion());
    }

    OpenAiResponses.Request project(OpenAiResponses.Request request) {
        var body = request.body().deepCopy();
        for (var item : body.path("input")) {
            for (var part : item.path("content")) {
                if (!matches(part.path("type"), "input_file") || !part.has("file_id")) continue;
                var id = part.path("file_id").textValue();
                if (OpenAiChatContent.https(id)) continue;
                var entry = entries.get(id);
                if (entry == null) throw OpenAiFiles.notFound();
                ((ObjectNode) part).put("file_id", entry.upstreamId());
            }
        }
        return new OpenAiResponses.Request(
                body,
                request.stream(),
                request.tools(),
                request.bridgeTools(),
                request.media().withPdfBytes(pdfBytes),
                request.originalEffort());
    }

    void recheck() throws Exception {
        if (!team.equals(LlmCallerAccess.team(caller.current()))) throw OpenAiFiles.notFound();
        if (!entries.equals(files.findVisible(team, caller.credentialId(), entries.keySet())))
            throw OpenAiFiles.notFound();
        checkAliasAccess();
    }

    private void checkAliasAccess() throws Exception {
        record Binding(String alias, String modelId, String providerId, long providerVersion) {}
        var bindings = entries.values().stream()
                .map(entry -> new Binding(entry.alias(), entry.modelId(), entry.providerId(), entry.providerVersion()))
                .distinct()
                .toList();
        for (var binding : bindings) {
            try {
                boolean allowed = access.candidates(caller, binding.alias()).stream()
                        .anyMatch(route -> route.priority() == 0
                                && route.capability() == LlmRegistry.Capability.FILES
                                && route.modelId().equals(binding.modelId())
                                && route.providerId().equals(binding.providerId())
                                && route.providerVersion() == binding.providerVersion());
                if (!allowed) throw OpenAiFiles.notFound();
            } catch (LlmCallerAccess.Denied blocked) {
                throw OpenAiFiles.notFound();
            }
        }
    }
}

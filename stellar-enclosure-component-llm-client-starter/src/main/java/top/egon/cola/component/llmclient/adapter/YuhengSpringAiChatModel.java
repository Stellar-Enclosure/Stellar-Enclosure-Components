package top.egon.cola.component.llmclient.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.content.Media;
import org.springframework.ai.content.MediaContent;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import reactor.core.publisher.Flux;
import top.egon.cola.component.llmclient.properties.YuhengLlmClientProperties;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 中文说明：{@code YuhengSpringAiChatModel} 将 Spring AI {@link ChatModel} 统一适配至玉衡大模型网关 {@code /v1/chat/completions}，
 * 完整支持函数工具声明、多轮工具调用消息回放、SSE 流式工具增量聚合以及模型白名单约束。
 * English summary: {@code YuhengSpringAiChatModel} adapts Spring AI {@link ChatModel} to the Yuheng LLM Gateway
 * {@code /v1/chat/completions} with full tool calling, streaming tool-call aggregation, and model allowlist enforcement.
 */
@Slf4j
public class YuhengSpringAiChatModel implements ChatModel {

    private static final String COMPLETIONS_PATH = "/v1/chat/completions";
    private static final ThreadFactory STREAM_VIRTUAL_THREADS =
            Thread.ofVirtual().name("yuheng-llm-stream-", 0).factory();

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final YuhengLlmClientProperties properties;

    public YuhengSpringAiChatModel(
            RestClient restClient,
            ObjectMapper objectMapper,
            YuhengLlmClientProperties properties) {
        this.restClient = restClient;
        this.objectMapper = objectMapper;
        this.properties = properties;
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        ObjectNode body = buildRequestBody(prompt, false);
        String raw = restClient.post()
                .uri(COMPLETIONS_PATH)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .body(body.toString())
                .retrieve()
                .body(String.class);
        return parseUnaryResponse(raw);
    }

    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
        ObjectNode body = buildRequestBody(prompt, true);
        String payload = body.toString();
        return Flux.create(sink -> {
            AtomicBoolean cancelled = new AtomicBoolean(false);
            AtomicReference<InputStream> activeStream = new AtomicReference<>();
            AtomicReference<Thread> workerRef = new AtomicReference<>();
            sink.onDispose(() -> {
                cancelled.set(true);
                closeQuietly(activeStream.getAndSet(null));
                Thread worker = workerRef.get();
                if (worker != null) {
                    worker.interrupt();
                }
            });
            Thread worker = STREAM_VIRTUAL_THREADS.newThread(() -> {
                try {
                    restClient.post()
                            .uri(COMPLETIONS_PATH)
                            .contentType(MediaType.APPLICATION_JSON)
                            .accept(MediaType.TEXT_EVENT_STREAM)
                            .body(payload)
                            .exchange((req, res) -> {
                                if (cancelled.get() || sink.isCancelled()) {
                                    return null;
                                }
                                if (res.getStatusCode().isError()) {
                                    sink.error(new IllegalStateException(
                                            "Yuheng LLM stream failed status=" + res.getStatusCode().value()));
                                    return null;
                                }
                                StreamToolAccumulator toolAccumulator = new StreamToolAccumulator();
                                try (InputStream is = res.getBody()) {
                                    activeStream.set(is);
                                    if (cancelled.get() || sink.isCancelled()) {
                                        closeQuietly(is);
                                        return null;
                                    }
                                    try (BufferedReader reader = new BufferedReader(
                                            new InputStreamReader(is, StandardCharsets.UTF_8))) {
                                        String line;
                                        while (!cancelled.get() && !sink.isCancelled()
                                                && (line = reader.readLine()) != null) {
                                            if (!line.startsWith("data:")) {
                                                continue;
                                            }
                                            String data = line.substring(5).trim();
                                            if (data.isEmpty() || "[DONE]".equals(data)) {
                                                continue;
                                            }
                                            ChatResponse chunk = parseStreamChunk(data, toolAccumulator);
                                            if (chunk != null && !cancelled.get() && !sink.isCancelled()) {
                                                sink.next(chunk);
                                            }
                                        }
                                        if (!cancelled.get() && !sink.isCancelled()) {
                                            ChatResponse flushedTools = toolAccumulator.flushIfPending();
                                            if (flushedTools != null) {
                                                sink.next(flushedTools);
                                            }
                                            sink.complete();
                                        }
                                    }
                                } finally {
                                    activeStream.set(null);
                                }
                                return null;
                            });
                } catch (Exception ex) {
                    if (!cancelled.get() && !sink.isCancelled()) {
                        sink.error(ex);
                    }
                }
            });
            workerRef.set(worker);
            if (!cancelled.get() && !sink.isCancelled()) {
                worker.start();
            }
        });
    }

    private static void closeQuietly(InputStream stream) {
        if (stream == null) {
            return;
        }
        try {
            stream.close();
        } catch (IOException ignored) {
        }
    }

    @Override
    public ChatOptions getDefaultOptions() {
        return ChatOptions.builder()
                .model(properties.getDefaultModel())
                .build();
    }

    private ObjectNode buildRequestBody(Prompt prompt, boolean stream) {
        ObjectNode root = objectMapper.createObjectNode();
        String model = prompt.getOptions() != null && StringUtils.isNotBlank(prompt.getOptions().getModel())
                ? prompt.getOptions().getModel().trim()
                : StringUtils.trimToNull(properties.getDefaultModel());
        enforceAllowedModel(model);
        root.put("model", model);
        root.put("stream", stream);
        if (stream) {
            root.putObject("stream_options").put("include_usage", true);
        }
        boolean hasTools = false;
        if (prompt.getOptions() != null) {
            if (prompt.getOptions().getTemperature() != null) {
                root.put("temperature", prompt.getOptions().getTemperature());
            }
            if (prompt.getOptions().getTopP() != null) {
                root.put("top_p", prompt.getOptions().getTopP());
            }
            if (prompt.getOptions().getMaxTokens() != null) {
                String budgetField = properties.isUseMaxCompletionTokens() ? "max_completion_tokens" : "max_tokens";
                root.put(budgetField, prompt.getOptions().getMaxTokens());
            }
            if (prompt.getOptions() instanceof ToolCallingChatOptions toolOptions
                    && toolOptions.getToolCallbacks() != null && !toolOptions.getToolCallbacks().isEmpty()) {
                ArrayNode toolsArray = root.putArray("tools");
                for (ToolCallback callback : toolOptions.getToolCallbacks()) {
                    if (callback == null || callback.getToolDefinition() == null) {
                        continue;
                    }
                    ToolDefinition def = callback.getToolDefinition();
                    ObjectNode toolNode = toolsArray.addObject();
                    toolNode.put("type", "function");
                    ObjectNode fnNode = toolNode.putObject("function");
                    fnNode.put("name", def.name());
                    if (StringUtils.isNotBlank(def.description())) {
                        fnNode.put("description", def.description());
                    }
                    fnNode.set("parameters", parseSchema(def.inputSchema()));
                    hasTools = true;
                }
                if (hasTools) {
                    root.put("tool_choice", "auto");
                    String reasoningEffort = StringUtils.trimToNull(properties.getToolCallReasoningEffort());
                    if (reasoningEffort != null) {
                        root.put("reasoning_effort", reasoningEffort);
                    }
                }
            }
        }
        ArrayNode messages = root.putArray("messages");
        for (Message msg : prompt.getInstructions()) {
            appendMessage(messages, msg);
        }
        return root;
    }

    private void enforceAllowedModel(String model) {
        if (StringUtils.isBlank(model)) {
            throw new IllegalArgumentException("Yuheng LLM model must not be blank");
        }
        List<String> allowlist = properties.getAllowedModels();
        if (allowlist != null && !allowlist.isEmpty()) {
            boolean allowed = allowlist.stream()
                    .filter(StringUtils::isNotBlank)
                    .map(String::trim)
                    .anyMatch(model::equals);
            if (!allowed) {
                throw new IllegalArgumentException("Model is not permitted by allowedModels policy: " + model);
            }
        }
    }

    private JsonNode parseSchema(String inputSchema) {
        if (StringUtils.isBlank(inputSchema)) {
            ObjectNode empty = objectMapper.createObjectNode();
            empty.put("type", "object");
            empty.putObject("properties");
            return empty;
        }
        try {
            JsonNode parsed = objectMapper.readTree(inputSchema);
            return parsed != null && parsed.isObject() ? parsed : objectMapper.createObjectNode().put("type", "object");
        } catch (Exception ex) {
            throw new IllegalArgumentException("Invalid tool input schema JSON", ex);
        }
    }

    private void appendMessage(ArrayNode messages, Message msg) {
        if (msg instanceof ToolResponseMessage toolResponse) {
            for (ToolResponseMessage.ToolResponse response : toolResponse.getResponses()) {
                ObjectNode node = messages.addObject();
                node.put("role", "tool");
                node.put("tool_call_id", response.id());
                if (StringUtils.isNotBlank(response.name())) {
                    node.put("name", response.name());
                }
                node.put("content", response.responseData() == null ? "" : response.responseData());
            }
            return;
        }
        if (msg instanceof AssistantMessage assistant && assistant.hasToolCalls()) {
            ObjectNode node = messages.addObject();
            node.put("role", "assistant");
            if (StringUtils.isNotBlank(assistant.getText())) {
                node.put("content", assistant.getText());
            } else {
                node.putNull("content");
            }
            ArrayNode calls = node.putArray("tool_calls");
            for (AssistantMessage.ToolCall call : assistant.getToolCalls()) {
                ObjectNode callNode = calls.addObject();
                callNode.put("id", call.id());
                callNode.put("type", StringUtils.defaultIfBlank(call.type(), "function"));
                ObjectNode fn = callNode.putObject("function");
                fn.put("name", call.name());
                fn.put("arguments", call.arguments() == null ? "{}" : call.arguments());
            }
            return;
        }
        ObjectNode node = messages.addObject();
        node.put("role", mapRole(msg.getMessageType()));
        if (msg instanceof MediaContent mediaContent
                && mediaContent.getMedia() != null
                && !mediaContent.getMedia().isEmpty()) {
            ArrayNode parts = node.putArray("content");
            if (StringUtils.isNotBlank(msg.getText())) {
                ObjectNode textPart = parts.addObject();
                textPart.put("type", "text");
                textPart.put("text", msg.getText());
            }
            for (Media media : mediaContent.getMedia()) {
                if (media != null) {
                    appendMediaPart(parts, media);
                }
            }
            return;
        }
        node.put("content", msg.getText() == null ? "" : msg.getText());
    }

    private void appendMediaPart(ArrayNode parts, Media media) {
        String rawMime = media.getMimeType() != null
                ? media.getMimeType().toString().trim().toLowerCase(Locale.ROOT)
                : "application/octet-stream";
        int semi = rawMime.indexOf(';');
        String baseMime = (semi > 0 ? rawMime.substring(0, semi).trim() : rawMime);
        if (baseMime.isEmpty()) {
            baseMime = "application/octet-stream";
        }
        Object rawData = media.getData();
        String directUrl = extractDirectMediaUrl(rawData);

        if (baseMime.startsWith("image/")) {
            ObjectNode part = parts.addObject();
            part.put("type", "image_url");
            ObjectNode imageUrl = part.putObject("image_url");
            if (directUrl != null) {
                imageUrl.put("url", directUrl);
            } else {
                byte[] bytes = media.getDataAsByteArray();
                String b64 = Base64.getEncoder().encodeToString(bytes == null ? new byte[0] : bytes);
                imageUrl.put("url", "data:" + baseMime + ";base64," + b64);
            }
            return;
        }

        if (baseMime.startsWith("audio/")) {
            byte[] bytes = media.getDataAsByteArray();
            String b64 = Base64.getEncoder().encodeToString(bytes == null ? new byte[0] : bytes);
            ObjectNode part = parts.addObject();
            part.put("type", "input_audio");
            ObjectNode inputAudio = part.putObject("input_audio");
            inputAudio.put("data", b64);
            inputAudio.put("format", normalizeAudioFormat(baseMime));
            return;
        }

        ObjectNode part = parts.addObject();
        part.put("type", "file");
        ObjectNode fileNode = part.putObject("file");
        fileNode.put("filename", StringUtils.defaultIfBlank(media.getName(), "attachment"));
        if (directUrl != null && directUrl.startsWith("data:")) {
            fileNode.put("file_data", directUrl);
        } else {
            byte[] bytes = media.getDataAsByteArray();
            String b64 = Base64.getEncoder().encodeToString(bytes == null ? new byte[0] : bytes);
            fileNode.put("file_data", "data:" + baseMime + ";base64," + b64);
        }
    }

    private static String extractDirectMediaUrl(Object rawData) {
        if (rawData instanceof URI uri) {
            return uri.toString();
        }
        if (rawData instanceof URL url) {
            return url.toString();
        }
        if (rawData instanceof String str) {
            String trimmed = str.trim();
            if (trimmed.startsWith("https://") || trimmed.startsWith("http://") || trimmed.startsWith("data:")) {
                return trimmed;
            }
        }
        return null;
    }

    private static String normalizeAudioFormat(String baseMime) {
        String subtype = baseMime.substring("audio/".length()).trim();
        return switch (subtype) {
            case "mpeg", "mp3", "x-mp3" -> "mp3";
            case "wav", "x-wav", "wave", "vnd.wave" -> "wav";
            case "webm" -> "webm";
            case "ogg", "opus" -> "ogg";
            case "mp4", "m4a", "x-m4a", "mp4a-latm" -> "m4a";
            case "aac", "x-aac" -> "aac";
            case "flac", "x-flac" -> "flac";
            default -> subtype.isEmpty() ? "wav" : subtype;
        };
    }

    private ChatResponse parseUnaryResponse(String raw) {
        try {
            JsonNode root = objectMapper.readTree(raw);
            List<Generation> generations = new ArrayList<>();
            for (JsonNode choice : root.path("choices")) {
                JsonNode messageNode = choice.path("message");
                String text = messageNode.path("content").isNull() ? "" : messageNode.path("content").asText("");
                List<AssistantMessage.ToolCall> toolCalls = parseUnaryToolCalls(messageNode.path("tool_calls"));
                AssistantMessage assistant = toolCalls.isEmpty()
                        ? new AssistantMessage(text)
                        : AssistantMessage.builder().content(text).toolCalls(toolCalls).build();
                String finishReason = choice.path("finish_reason").asText(null);
                ChatGenerationMetadata genMeta = StringUtils.isNotBlank(finishReason)
                        ? ChatGenerationMetadata.builder().finishReason(finishReason).build()
                        : ChatGenerationMetadata.NULL;
                generations.add(new Generation(assistant, genMeta));
            }
            ChatResponseMetadata metadata = buildMetadata(root);
            return new ChatResponse(generations, metadata);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to parse Yuheng LLM unary response", ex);
        }
    }

    private List<AssistantMessage.ToolCall> parseUnaryToolCalls(JsonNode toolCallsNode) {
        if (toolCallsNode == null || !toolCallsNode.isArray() || toolCallsNode.isEmpty()) {
            return List.of();
        }
        List<AssistantMessage.ToolCall> result = new ArrayList<>(toolCallsNode.size());
        for (JsonNode item : toolCallsNode) {
            String id = item.path("id").asText("");
            String type = item.path("type").asText("function");
            JsonNode fn = item.path("function");
            String name = fn.path("name").asText("");
            String arguments = fn.path("arguments").asText("{}");
            result.add(new AssistantMessage.ToolCall(id, type, name, arguments));
        }
        return result;
    }

    private ChatResponse parseStreamChunk(String data, StreamToolAccumulator toolAccumulator) {
        try {
            JsonNode root = objectMapper.readTree(data);
            ChatResponseMetadata metadata = buildMetadata(root);
            toolAccumulator.updateMetadata(metadata);

            List<Generation> generations = new ArrayList<>();
            boolean finished = false;
            String finishReason = null;

            for (JsonNode choice : root.path("choices")) {
                JsonNode delta = choice.path("delta");
                if (delta.has("content") && !delta.get("content").isNull()) {
                    String content = delta.get("content").asText();
                    if (!content.isEmpty()) {
                        generations.add(new Generation(new AssistantMessage(content)));
                    }
                }
                JsonNode deltaTools = delta.get("tool_calls");
                if (deltaTools != null && deltaTools.isArray()) {
                    toolAccumulator.accept(deltaTools);
                }
                JsonNode finishNode = choice.get("finish_reason");
                if (finishNode != null && !finishNode.isNull() && !finishNode.asText().isBlank()) {
                    finished = true;
                    finishReason = finishNode.asText();
                }
            }

            if (finished && toolAccumulator.hasPending()) {
                List<AssistantMessage.ToolCall> assembled = toolAccumulator.drain();
                ChatGenerationMetadata genMeta = StringUtils.isNotBlank(finishReason)
                        ? ChatGenerationMetadata.builder().finishReason(finishReason).build()
                        : ChatGenerationMetadata.NULL;
                generations.add(new Generation(
                        AssistantMessage.builder().content("").toolCalls(assembled).build(),
                        genMeta
                ));
            } else if (finished && generations.isEmpty() && StringUtils.isNotBlank(finishReason)) {
                ChatGenerationMetadata genMeta = ChatGenerationMetadata.builder().finishReason(finishReason).build();
                generations.add(new Generation(new AssistantMessage(""), genMeta));
            }

            boolean hasUsage = root.has("usage") && root.get("usage").isObject();
            if (generations.isEmpty() && !hasUsage) {
                return null;
            }
            return new ChatResponse(generations, metadata);
        } catch (Exception ex) {
            log.warn("Failed to parse Yuheng LLM SSE chunk errorType={}", ex.getClass().getSimpleName());
            return null;
        }
    }

    private ChatResponseMetadata buildMetadata(JsonNode root) {
        ChatResponseMetadata.Builder builder = ChatResponseMetadata.builder()
                .id(root.path("id").asText(""))
                .model(root.path("model").asText(""));
        JsonNode usage = root.get("usage");
        if (usage != null && usage.isObject()) {
            int promptTokens = usage.path("prompt_tokens").asInt(0);
            int completionTokens = usage.path("completion_tokens").asInt(0);
            int totalTokens = usage.path("total_tokens").asInt(promptTokens + completionTokens);
            builder.usage(new DefaultUsage(promptTokens, completionTokens, totalTokens));
        }
        return builder.build();
    }

    private static String mapRole(MessageType type) {
        if (type == null) {
            return "user";
        }
        return switch (type) {
            case SYSTEM -> "system";
            case ASSISTANT -> "assistant";
            case TOOL -> "tool";
            default -> "user";
        };
    }

    private static final class StreamToolAccumulator {
        private final Map<Integer, ToolBuilder> builders = new LinkedHashMap<>();
        private ChatResponseMetadata lastMetadata = ChatResponseMetadata.builder().build();

        void updateMetadata(ChatResponseMetadata metadata) {
            if (metadata != null) {
                this.lastMetadata = metadata;
            }
        }

        void accept(JsonNode deltaTools) {
            for (JsonNode item : deltaTools) {
                int index = item.path("index").asInt(builders.size());
                ToolBuilder builder = builders.computeIfAbsent(index, ignored -> new ToolBuilder());
                if (item.hasNonNull("id")) {
                    builder.id = item.get("id").asText();
                }
                if (item.hasNonNull("type")) {
                    builder.type = item.get("type").asText();
                }
                JsonNode fn = item.get("function");
                if (fn != null && fn.isObject()) {
                    if (fn.hasNonNull("name")) {
                        builder.name.append(fn.get("name").asText());
                    }
                    if (fn.hasNonNull("arguments")) {
                        builder.arguments.append(fn.get("arguments").asText());
                    }
                }
            }
        }

        boolean hasPending() {
            return !builders.isEmpty();
        }

        List<AssistantMessage.ToolCall> drain() {
            List<AssistantMessage.ToolCall> result = new ArrayList<>(builders.size());
            for (ToolBuilder builder : builders.values()) {
                result.add(new AssistantMessage.ToolCall(
                        StringUtils.defaultString(builder.id),
                        StringUtils.defaultIfBlank(builder.type, "function"),
                        builder.name.toString(),
                        builder.arguments.isEmpty() ? "{}" : builder.arguments.toString()
                ));
            }
            builders.clear();
            return result;
        }

        ChatResponse flushIfPending() {
            if (!hasPending()) {
                return null;
            }
            return new ChatResponse(
                    List.of(new Generation(AssistantMessage.builder().content("").toolCalls(drain()).build())),
                    lastMetadata
            );
        }

        private static final class ToolBuilder {
            String id = "";
            String type = "function";
            final StringBuilder name = new StringBuilder();
            final StringBuilder arguments = new StringBuilder();
        }
    }
}

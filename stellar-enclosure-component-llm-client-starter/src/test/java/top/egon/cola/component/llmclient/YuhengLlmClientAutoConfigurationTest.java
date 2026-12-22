package top.egon.cola.component.llmclient;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.content.Media;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.util.MimeType;
import org.springframework.util.MimeTypeUtils;
import top.egon.cola.component.llmclient.autoconfigure.YuhengLlmClientAutoConfiguration;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class YuhengLlmClientAutoConfigurationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(YuhengLlmClientAutoConfiguration.class));

    @Test
    @DisplayName("默认关闭时不注册 ChatModel 与 EmbeddingModel；启用后通过网关完成调用并附带 Bearer Token 与 Cache-Control")
    void registersBeansWhenEnabledAndCallsGatewayWithToken() throws Exception {
        runner.run(context -> {
            assertThat(context).doesNotHaveBean(ChatModel.class);
            assertThat(context).doesNotHaveBean(EmbeddingModel.class);
        });

        AtomicReference<String> authHeader = new AtomicReference<>();
        AtomicReference<String> cacheHeader = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            authHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            cacheHeader.set(exchange.getRequestHeaders().getFirst("Cache-Control"));
            byte[] body = """
                    {
                      "id": "chatcmpl-1",
                      "object": "chat.completion",
                      "model": "gpt-6-luna",
                      "choices": [
                        {
                          "index": 0,
                          "message": {"role": "assistant", "content": "Hello from Yuheng"},
                          "finish_reason": "stop"
                        }
                      ],
                      "usage": {"prompt_tokens": 10, "completion_tokens": 4, "total_tokens": 14}
                    }
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.createContext("/v1/embeddings", exchange -> {
            byte[] body = """
                    {
                      "object": "list",
                      "model": "local-bge-m3",
                      "data": [{"object": "embedding", "index": 0, "embedding": [0.1, 0.2, 0.3]}]
                    }
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            runner.withPropertyValues(
                    "egon.cola.component.llm-client.enabled=true",
                    "egon.cola.component.llm-client.base-url=" + baseUrl,
                    "egon.cola.component.llm-client.default-model=gpt-6-luna",
                    "egon.cola.component.llm-client.default-embedding-model=local-bge-m3",
                    "egon.cola.component.llm-client.cache-control=no-cache",
                    "egon.cola.component.llm-client.allowed-models[0]=gpt-6-luna"
            ).withBean("yuhengServiceTokenSupplier",
                    top.egon.cola.component.llmclient.auth.YuhengServiceTokenInterceptor.TokenSupplier.class,
                    () -> () -> "test-service-token"
            ).run(context -> {
                assertThat(context).hasSingleBean(ChatModel.class);
                assertThat(context).hasSingleBean(EmbeddingModel.class);

                ChatModel chat = context.getBean(ChatModel.class);
                String reply = chat.call(new Prompt("hi")).getResult().getOutput().getText();
                assertThat(reply).isEqualTo("Hello from Yuheng");
                assertThat(authHeader.get()).isEqualTo("Bearer test-service-token");
                assertThat(cacheHeader.get()).isEqualTo("no-cache");

                assertThatThrownBy(() -> chat.call(new Prompt("hi", ChatOptions.builder().model("other-model").build())))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("allowedModels");

                EmbeddingModel embed = context.getBean(EmbeddingModel.class);
                float[] vector = embed.embed(List.of("hello")).get(0);
                assertThat(vector).containsExactly(0.1f, 0.2f, 0.3f);
            });
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("支持 max_completion_tokens、tools 声明与 reasoning_effort=none、ToolResponseMessage 回放以及 SSE 流式 tool_calls 聚合")
    void supportsToolCallingAndStreamingToolAggregationForGpt6Luna() throws Exception {
        AtomicReference<String> lastRequestBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            String req = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            lastRequestBody.set(req);
            JsonNode reqJson = JSON.readTree(req);
            boolean stream = reqJson.path("stream").asBoolean(false);
            if (stream) {
                String sse = ""
                        + "data: {\"id\":\"chatcmpl-s1\",\"model\":\"gpt-6-luna\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"tool_calls\":[{\"index\":0,\"id\":\"call_rag_1\",\"type\":\"function\",\"function\":{\"name\":\"yaoguang_knowledge_search\",\"arguments\":\"{\\\"query\\\":\\\"\"}}]},\"finish_reason\":null}]}\n\n"
                        + "data: {\"id\":\"chatcmpl-s1\",\"model\":\"gpt-6-luna\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"bge-m3\\\"}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\n"
                        + "data: {\"id\":\"chatcmpl-s1\",\"model\":\"gpt-6-luna\",\"choices\":[],\"usage\":{\"prompt_tokens\":30,\"completion_tokens\":12,\"total_tokens\":42}}\n\n"
                        + "data: [DONE]\n\n";
                byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            } else {
                byte[] bytes = """
                        {
                          "id": "chatcmpl-u1",
                          "model": "gpt-6-luna",
                          "choices": [
                            {
                              "index": 0,
                              "message": {
                                "role": "assistant",
                                "content": null,
                                "tool_calls": [
                                  {
                                    "id": "call_1",
                                    "type": "function",
                                    "function": {"name": "yaoguang_knowledge_search", "arguments": "{\\"query\\":\\"T1_RECON_9001\\"}"}
                                  }
                                ]
                              },
                              "finish_reason": "tool_calls"
                            }
                          ],
                          "usage": {"prompt_tokens": 25, "completion_tokens": 11, "total_tokens": 36}
                        }
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            runner.withPropertyValues(
                    "egon.cola.component.llm-client.enabled=true",
                    "egon.cola.component.llm-client.base-url=" + baseUrl,
                    "egon.cola.component.llm-client.default-model=gpt-6-luna",
                    "egon.cola.component.llm-client.allowed-models[0]=gpt-6-luna"
            ).run(context -> {
                ChatModel chat = context.getBean(ChatModel.class);
                ToolCallback ragTool = new ToolCallback() {
                    @Override
                    public ToolDefinition getToolDefinition() {
                        return DefaultToolDefinition.builder()
                                .name("yaoguang_knowledge_search")
                                .description("Search Yaoguang knowledge base")
                                .inputSchema("{\"type\":\"object\",\"properties\":{\"query\":{\"type\":\"string\"}},\"required\":[\"query\"]}")
                                .build();
                    }

                    @Override
                    public String call(String toolInput) {
                        return "{}";
                    }
                };
                ToolCallingChatOptions options = ToolCallingChatOptions.builder()
                        .model("gpt-6-luna")
                        .maxTokens(512)
                        .toolCallbacks(List.of(ragTool))
                        .build();

                // 1. Unary tool-calling roundtrip including AssistantMessage + ToolResponseMessage replay
                AssistantMessage prevAssistant = AssistantMessage.builder()
                        .content("")
                        .toolCalls(List.of(new AssistantMessage.ToolCall("call_0", "function", "yaoguang_knowledge_search", "{\"query\":\"init\"}")))
                        .build();
                ToolResponseMessage prevToolResponse = ToolResponseMessage.builder()
                        .responses(List.of(new ToolResponseMessage.ToolResponse("call_0", "yaoguang_knowledge_search", "{\"citations\":[]}")))
                        .build();
                ChatResponse unary = chat.call(new Prompt(List.of(new UserMessage("查一下 T1_RECON_9001"), prevAssistant, prevToolResponse), options));
                assertThat(unary.getResult().getOutput().getToolCalls()).hasSize(1);
                assertThat(unary.getResult().getOutput().getToolCalls().getFirst().name()).isEqualTo("yaoguang_knowledge_search");

                JsonNode sent = JSON.readTree(lastRequestBody.get());
                assertThat(sent.path("max_completion_tokens").asInt()).isEqualTo(512);
                assertThat(sent.has("max_tokens")).isFalse();
                assertThat(sent.path("reasoning_effort").asText()).isEqualTo("none");
                assertThat(sent.path("tools").get(0).path("function").path("name").asText()).isEqualTo("yaoguang_knowledge_search");
                assertThat(sent.path("messages").get(1).path("tool_calls").get(0).path("id").asText()).isEqualTo("call_0");
                assertThat(sent.path("messages").get(2).path("role").asText()).isEqualTo("tool");
                assertThat(sent.path("messages").get(2).path("tool_call_id").asText()).isEqualTo("call_0");

                // 2. Streaming SSE tool call accumulation
                List<ChatResponse> streamed = chat.stream(new Prompt(List.of(new UserMessage("查一下 bge-m3")), options)).collectList().block();
                assertThat(streamed).isNotNull();
                List<AssistantMessage.ToolCall> streamedCalls = streamed.stream()
                        .filter(r -> r.getResult() != null && r.getResult().getOutput().hasToolCalls())
                        .flatMap(r -> r.getResult().getOutput().getToolCalls().stream())
                        .toList();
                assertThat(streamedCalls).hasSize(1);
                assertThat(streamedCalls.getFirst().id()).isEqualTo("call_rag_1");
                assertThat(streamedCalls.getFirst().name()).isEqualTo("yaoguang_knowledge_search");
                assertThat(streamedCalls.getFirst().arguments()).isEqualTo("{\"query\":\"bge-m3\"}");
            });
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("支持多模态 UserMessage 序列化为 image_url（字节 Base64 / URI）、input_audio（语音格式归一化）与 file 部分")
    void supportsMultimodalImageAudioAndFileParts() throws Exception {
        AtomicReference<String> lastRequestBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            lastRequestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] bytes = """
                    {
                      "id": "chatcmpl-mm1",
                      "model": "gemini-3-8-flash",
                      "choices": [
                        {
                          "index": 0,
                          "message": {"role": "assistant", "content": "Multimodal parsed"},
                          "finish_reason": "stop"
                        }
                      ],
                      "usage": {"prompt_tokens": 80, "completion_tokens": 5, "total_tokens": 85}
                    }
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            runner.withPropertyValues(
                    "egon.cola.component.llm-client.enabled=true",
                    "egon.cola.component.llm-client.base-url=" + baseUrl,
                    "egon.cola.component.llm-client.default-model=gemini-3-8-flash",
                    "egon.cola.component.llm-client.allowed-models[0]=gemini-3-8-flash"
            ).run(context -> {
                ChatModel chat = context.getBean(ChatModel.class);
                byte[] pngBytes = new byte[]{(byte) 0x89, 0x50, 0x4e, 0x47};
                byte[] audioBytes = new byte[]{0x1a, 0x45, (byte) 0xdf, (byte) 0xa3};
                byte[] pdfBytes = "%PDF-1.7".getBytes(StandardCharsets.UTF_8);

                Media inlineImage = new Media(MimeTypeUtils.IMAGE_PNG, new ByteArrayResource(pngBytes));
                Media uriImage = new Media(MimeTypeUtils.IMAGE_JPEG, URI.create("https://s3.svc.internal.egon.top/business-files/demo.jpg"));
                Media audioWebm = new Media(MimeType.valueOf("audio/webm;codecs=opus"), new ByteArrayResource(audioBytes));
                Media pdfDoc = Media.builder()
                        .mimeType(MimeType.valueOf("application/pdf"))
                        .name("spec.pdf")
                        .data(new ByteArrayResource(pdfBytes))
                        .build();

                UserMessage userMsg = UserMessage.builder()
                        .text("请分析图片、录音与 PDF")
                        .media(List.of(inlineImage, uriImage, audioWebm, pdfDoc))
                        .build();

                String reply = chat.call(new Prompt(List.of(userMsg))).getResult().getOutput().getText();
                assertThat(reply).isEqualTo("Multimodal parsed");

                JsonNode sent = JSON.readTree(lastRequestBody.get());
                JsonNode parts = sent.path("messages").get(0).path("content");
                assertThat(parts.isArray()).isTrue();
                assertThat(parts).hasSize(5);

                assertThat(parts.get(0).path("type").asText()).isEqualTo("text");
                assertThat(parts.get(0).path("text").asText()).isEqualTo("请分析图片、录音与 PDF");

                assertThat(parts.get(1).path("type").asText()).isEqualTo("image_url");
                assertThat(parts.get(1).path("image_url").path("url").asText())
                        .isEqualTo("data:image/png;base64," + Base64.getEncoder().encodeToString(pngBytes));

                assertThat(parts.get(2).path("type").asText()).isEqualTo("image_url");
                assertThat(parts.get(2).path("image_url").path("url").asText())
                        .isEqualTo("https://s3.svc.internal.egon.top/business-files/demo.jpg");

                assertThat(parts.get(3).path("type").asText()).isEqualTo("input_audio");
                assertThat(parts.get(3).path("input_audio").path("format").asText()).isEqualTo("webm");
                assertThat(parts.get(3).path("input_audio").path("data").asText())
                        .isEqualTo(Base64.getEncoder().encodeToString(audioBytes));

                assertThat(parts.get(4).path("type").asText()).isEqualTo("file");
                assertThat(parts.get(4).path("file").path("filename").asText()).isEqualTo("spec.pdf");
                assertThat(parts.get(4).path("file").path("file_data").asText())
                        .isEqualTo("data:application/pdf;base64," + Base64.getEncoder().encodeToString(pdfBytes));
            });
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("复用连接池化 HttpClient 并在 JDK 25 虚拟线程上驱动 SSE 流，下游取消时立即关闭底层响应流")
    void streamsOnVirtualThreadAndAbortsImmediatelyOnDownstreamCancel() throws Exception {
        java.util.concurrent.CountDownLatch firstChunkFlushed = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseServer = new java.util.concurrent.CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                byte[] first = ("data: {\"id\":\"chatcmpl-vt\",\"model\":\"gpt-6-luna\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"first\"},\"finish_reason\":null}]}\n\n")
                        .getBytes(StandardCharsets.UTF_8);
                os.write(first);
                os.flush();
                firstChunkFlushed.countDown();
                releaseServer.await(15, java.util.concurrent.TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // Client aborted stream early
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            runner.withPropertyValues(
                    "egon.cola.component.llm-client.enabled=true",
                    "egon.cola.component.llm-client.base-url=" + baseUrl,
                    "egon.cola.component.llm-client.default-model=gpt-6-luna",
                    "egon.cola.component.llm-client.connect-timeout=5s",
                    "egon.cola.component.llm-client.read-timeout=30s"
            ).run(context -> {
                assertThat(context).hasBean("yuhengLlmHttpClient");
                ChatModel chat = context.getBean(ChatModel.class);
                AtomicReference<Thread> emissionThread = new AtomicReference<>();
                long startNanos = System.nanoTime();
                ChatResponse first = chat.stream(new Prompt("stream-cancel-test"))
                        .doOnNext(ignored -> emissionThread.set(Thread.currentThread()))
                        .take(1)
                        .blockFirst(java.time.Duration.ofSeconds(5));
                long elapsedMillis = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

                assertThat(firstChunkFlushed.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                assertThat(first).isNotNull();
                assertThat(first.getResult().getOutput().getText()).isEqualTo("first");
                assertThat(emissionThread.get()).isNotNull();
                assertThat(emissionThread.get().isVirtual()).isTrue();
                assertThat(emissionThread.get().getName()).startsWith("yuheng-llm-stream-");
                assertThat(elapsedMillis).isLessThan(4_000L);
            });
        } finally {
            releaseServer.countDown();
            server.stop(0);
        }
    }
}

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
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import top.egon.cola.component.llmclient.autoconfigure.YuhengLlmClientAutoConfiguration;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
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
}

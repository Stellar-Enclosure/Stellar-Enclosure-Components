package top.egon.cola.component.llmclient.properties;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.experimental.Accessors;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * 中文说明：{@code YuhengLlmClientProperties} 绑定统一玉衡 LLM 网关客户端配置。
 * English summary: {@code YuhengLlmClientProperties} binds the unified Yuheng LLM gateway client configuration.
 */
@Validated
@Data
@NoArgsConstructor
@AllArgsConstructor
@Accessors(chain = true)
@ConfigurationProperties(prefix = "egon.cola.component.llm-client")
public class YuhengLlmClientProperties {

    private boolean enabled;

    @NotBlank
    private String baseUrl = "https://llm.yuheng.internal";

    private String defaultModel;

    private String defaultEmbeddingModel;

    private String cacheControl;

    private String apiKey;

    /**
     * 可选的模型白名单；非空时严格拒绝白名单之外的模型调用（如仅允许 gpt-6-luna）。
     */
    private List<String> allowedModels = new ArrayList<>();

    /**
     * OpenAI 兼容 Chat Completions 是否使用 {@code max_completion_tokens}（新一代推理/GPT-6 模型必填）。
     */
    private boolean useMaxCompletionTokens = true;

    /**
     * 当请求携带 {@code tools} 函数声明时附带的 {@code reasoning_effort} 值（gpt-6-luna 在 /v1/chat/completions
     * 下启用 function tools 要求为 {@code none}）；留空时不附带该字段。
     */
    private String toolCallReasoningEffort = "none";

    /**
     * 连接玉衡大模型网关的 TCP/TLS 建连超时（默认 10s）。
     */
    @NotNull
    private Duration connectTimeout = Duration.ofSeconds(10);

    /**
     * 单次调用与流式首包读取超时（默认 120s，与网关总预算对齐）。
     */
    @NotNull
    private Duration readTimeout = Duration.ofSeconds(120);
}

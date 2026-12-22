package top.egon.cola.component.llmclient.autoconfigure;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import top.egon.cola.component.llmclient.adapter.YuhengSpringAiChatModel;
import top.egon.cola.component.llmclient.adapter.YuhengSpringAiEmbeddingModel;
import top.egon.cola.component.llmclient.auth.YuhengServiceTokenInterceptor;
import top.egon.cola.component.llmclient.properties.YuhengLlmClientProperties;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.Executors;

/**
 * 中文说明：{@code YuhengLlmClientAutoConfiguration} 自动装配统一连接玉衡大模型网关的 Spring AI 客户端 Bean，
 * 复用基于 JDK 25 虚拟线程执行器的连接池化 {@link HttpClient}。
 * English summary: {@code YuhengLlmClientAutoConfiguration} auto-configures Spring AI client beans backed by Yuheng LLM Gateway
 * using a shared pooled {@link HttpClient} on JDK 25 virtual threads.
 */
@AutoConfiguration
@EnableConfigurationProperties(YuhengLlmClientProperties.class)
@ConditionalOnProperty(prefix = "egon.cola.component.llm-client", name = "enabled", havingValue = "true")
public class YuhengLlmClientAutoConfiguration {

    @Bean("yuhengLlmHttpClient")
    @ConditionalOnMissingBean(name = "yuhengLlmHttpClient")
    public HttpClient yuhengLlmHttpClient(YuhengLlmClientProperties properties) {
        Duration connectTimeout = properties.getConnectTimeout() != null && !properties.getConnectTimeout().isNegative()
                && !properties.getConnectTimeout().isZero()
                ? properties.getConnectTimeout()
                : Duration.ofSeconds(10);
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(connectTimeout)
                .executor(Executors.newThreadPerTaskExecutor(
                        Thread.ofVirtual().name("yuheng-llm-http-", 0).factory()))
                .build();
    }

    @Bean("yuhengLlmRestClient")
    @ConditionalOnMissingBean(name = "yuhengLlmRestClient")
    public RestClient yuhengLlmRestClient(
            YuhengLlmClientProperties properties,
            @Qualifier("yuhengLlmHttpClient") HttpClient yuhengLlmHttpClient,
            ObjectProvider<RestClient.Builder> restClientBuilderProvider,
            ObjectProvider<YuhengServiceTokenInterceptor.TokenSupplier> tokenSupplierProvider) {
        YuhengServiceTokenInterceptor.TokenSupplier supplier = tokenSupplierProvider.getIfAvailable(() ->
                () -> StringUtils.trimToNull(properties.getApiKey()));
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(yuhengLlmHttpClient);
        Duration readTimeout = properties.getReadTimeout() != null && !properties.getReadTimeout().isNegative()
                && !properties.getReadTimeout().isZero()
                ? properties.getReadTimeout()
                : Duration.ofSeconds(120);
        requestFactory.setReadTimeout(readTimeout);
        RestClient.Builder builder = restClientBuilderProvider.getIfAvailable(RestClient::builder);
        return builder.clone()
                .baseUrl(properties.getBaseUrl())
                .requestFactory(requestFactory)
                .requestInterceptor(new YuhengServiceTokenInterceptor(supplier, properties.getCacheControl()))
                .build();
    }

    @Bean("yuhengSpringAiChatModel")
    @ConditionalOnMissingBean(name = "yuhengSpringAiChatModel")
    public YuhengSpringAiChatModel yuhengSpringAiChatModel(
            @Qualifier("yuhengLlmRestClient") RestClient yuhengLlmRestClient,
            ObjectProvider<ObjectMapper> objectMapperProvider,
            YuhengLlmClientProperties properties) {
        ObjectMapper mapper = objectMapperProvider.getIfAvailable(ObjectMapper::new);
        return new YuhengSpringAiChatModel(yuhengLlmRestClient, mapper, properties);
    }

    @Bean("yuhengSpringAiEmbeddingModel")
    @ConditionalOnMissingBean(name = "yuhengSpringAiEmbeddingModel")
    public YuhengSpringAiEmbeddingModel yuhengSpringAiEmbeddingModel(
            @Qualifier("yuhengLlmRestClient") RestClient yuhengLlmRestClient,
            ObjectProvider<ObjectMapper> objectMapperProvider,
            YuhengLlmClientProperties properties) {
        ObjectMapper mapper = objectMapperProvider.getIfAvailable(ObjectMapper::new);
        return new YuhengSpringAiEmbeddingModel(yuhengLlmRestClient, mapper, properties);
    }
}

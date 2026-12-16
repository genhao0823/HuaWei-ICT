package cloide.server.module.ai.provider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cloide.server.common.BusinessException;
import cloide.server.common.ErrorCode;
import cloide.server.config.AppProperties;
import cloide.server.module.ai.tools.AiReadOnlyTools;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.function.Executable;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConversionException;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestClientException;

/** 验证工具化问答的响应空值防线、错误映射、字节上限与禁重定向行为。 */
@ExtendWith(MockitoExtension.class)
class SpringAiChatClientTests {

    @Mock private ChatClient chatClient;
    @Mock private ChatClient.ChatClientRequestSpec requestSpec;
    @Mock private ChatClient.CallResponseSpec callResponseSpec;
    @Mock private AiReadOnlyTools tools;

    private AppProperties appProperties;
    private SpringAiChatClient client;

    @BeforeEach
    void setUp() {
        appProperties = new AppProperties();
        AppProperties.Ai ai = appProperties.getAi();
        ai.setEnabled(true);
        ai.setBaseUrl("https://model.example.test/v1");
        ai.setApiKey("test-api-key");
        ai.setModel("test-model");
        ai.setConnectTimeoutMs(1000);
        ai.setReadTimeoutMs(1000);
        client = new SpringAiChatClient(appProperties, tools);
    }

    /** 消息转换失败统一映射为稳定 50305，并保留底层失败原因。 */
    @Test
    void httpMessageConversionExceptionShouldMapToResponseInvalid() {
        HttpMessageConversionException failure = new HttpMessageConversionException("bad envelope");
        stubFailure(failure);

        AiProviderException exception = assertInvalid(() -> client.ask("question"));

        assertSame(failure, exception.getCause());
    }

    /** 非 HTTP 状态、非网络访问类 RestClientException 同样属于响应无效。 */
    @Test
    void restClientExceptionShouldMapToResponseInvalid() {
        RestClientException failure = new RestClientException("bad response");
        stubFailure(failure);

        AiProviderException exception = assertInvalid(() -> client.ask("question"));

        assertSame(failure, exception.getCause());
    }

    /** 已携带业务语义的错误不能被下游通用异常映射覆盖。 */
    @Test
    void businessExceptionShouldPropagateWithoutTranslation() {
        BusinessException failure = new BusinessException(ErrorCode.AI_DISABLED_OR_REDACTION_FAILED);
        stubFailure(failure);

        BusinessException actual = assertThrows(BusinessException.class, () -> client.ask("question"));

        assertSame(failure, actual);
    }

    @Test
    void aiProviderExceptionShouldPropagateWithoutTranslation() {
        AiProviderException failure = new AiProviderException(ErrorCode.AI_PROVIDER_ENDPOINT_BLOCKED);
        stubFailure(failure);

        AiProviderException actual = assertThrows(AiProviderException.class, () -> client.ask("question"));

        assertSame(failure, actual);
    }

    @Test
    void nullResponseShouldMapToResponseInvalid() {
        stubResponse(null);

        assertInvalid(() -> client.ask("question"));
    }

    /** results 中的首项也必须判空，不能只判断列表本身。 */
    @Test
    void nullResultShouldMapToResponseInvalid() {
        ChatResponse response = mock(ChatResponse.class);
        when(response.getResults()).thenReturn(Collections.singletonList(null));
        stubResponse(response);

        assertInvalid(() -> client.ask("question"));
    }

    @Test
    void nullOutputShouldMapToResponseInvalid() {
        Generation result = mock(Generation.class);
        when(result.getOutput()).thenReturn(null);
        ChatResponse response = mock(ChatResponse.class);
        when(response.getResults()).thenReturn(List.of(result));
        stubResponse(response);

        assertInvalid(() -> client.ask("question"));
    }

    /** 专项回归：metadata 为 null 必须拒绝，不得按零 usage 放行。 */
    @Test
    void nullMetadataShouldMapToResponseInvalid() {
        ChatResponse response = mock(ChatResponse.class);
        when(response.getResults()).thenReturn(List.of(new Generation(new AssistantMessage("answer"))));
        when(response.getMetadata()).thenReturn(null);
        stubResponse(response);

        AiProviderException exception = assertInvalid(() -> client.ask("question"));

        assertEquals(50305, exception.getErrorCode().getCode());
    }

    /** 多字节中文按 UTF-8 实际字节数计限，不能用字符数代替。 */
    @Test
    void utf8ContentOverMaxResponseBytesShouldMapToResponseInvalid() {
        appProperties.getAi().setMaxResponseBytes(5);
        stubResponse(response("界界", new ChatResponseMetadata()));

        assertInvalid(() -> client.ask("question"));
    }

    /** metadata 存在但 usage 缺失仍保留原有零值兜底。 */
    @Test
    void metadataWithoutUsageShouldReturnZeroUsage() {
        stubResponse(response("answer", new ChatResponseMetadata()));

        AiQaAnswer answer = client.ask("question");

        assertEquals("answer", answer.answer());
        assertEquals(0, answer.usage().getInputTokens());
        assertEquals(0, answer.usage().getOutputTokens());
        assertEquals(0, answer.usage().getTotalTokens());
    }

    @Test
    void validResponseShouldKeepTrimmedAnswerAndUsage() {
        ChatResponseMetadata metadata = mock(ChatResponseMetadata.class);
        Usage usage = mock(Usage.class);
        when(metadata.getUsage()).thenReturn(usage);
        when(usage.getPromptTokens()).thenReturn(10);
        when(usage.getCompletionTokens()).thenReturn(5);
        when(usage.getTotalTokens()).thenReturn(15);
        stubResponse(response("  正常答复  ", metadata));

        AiQaAnswer answer = client.ask("question");

        assertEquals("正常答复", answer.answer());
        assertEquals(10, answer.usage().getInputTokens());
        assertEquals(5, answer.usage().getOutputTokens());
        assertEquals(15, answer.usage().getTotalTokens());
    }

    /** SpringAI 自有工厂也必须停在受控 302，不访问同回环服务器上的重定向目标。 */
    @Test
    void shouldNotFollowRedirectWhenClientOwnsRequestFactory() throws Exception {
        AtomicInteger redirectedCalls = new AtomicInteger();
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/v1/chat/completions", exchange -> {
            try {
                exchange.getResponseHeaders().add("Location", "/redirected/chat/completions");
                exchange.sendResponseHeaders(HttpStatus.FOUND.value(), -1);
            } finally {
                exchange.close();
            }
        });
        upstream.createContext("/redirected/chat/completions", exchange -> {
            redirectedCalls.incrementAndGet();
            byte[] body = successBody("answer").getBytes(StandardCharsets.UTF_8);
            try {
                exchange.getResponseHeaders().add("Content-Type", MediaType.APPLICATION_JSON_VALUE);
                exchange.sendResponseHeaders(HttpStatus.OK.value(), body.length);
                exchange.getResponseBody().write(body);
            } finally {
                exchange.close();
            }
        });
        upstream.start();
        try {
            appProperties.getAi().setAllowInsecureHttp(true);
            appProperties.getAi().setBaseUrl(
                    "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1");
            client = new SpringAiChatClient(appProperties, tools);

            AiProviderException exception = assertTimeoutPreemptively(Duration.ofSeconds(5),
                    () -> assertThrows(AiProviderException.class, () -> client.ask("question")));

            assertEquals(ErrorCode.AI_RESPONSE_INVALID, exception.getErrorCode());
            assertEquals(0, redirectedCalls.get(), "重定向目标不应收到请求");
        } finally {
            upstream.stop(0);
        }
    }

    private ChatResponse response(String content, ChatResponseMetadata metadata) {
        return new ChatResponse(
                List.of(new Generation(new AssistantMessage(content))), metadata);
    }

    private String successBody(String content) {
        return "{\"choices\":[{\"index\":0,\"finish_reason\":\"stop\",\"message\":{"
                + "\"role\":\"assistant\",\"content\":\"" + content + "\"}}],"
                + "\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}";
    }

    private void stubResponse(ChatResponse response) {
        stubCall();
        when(callResponseSpec.chatResponse()).thenReturn(response);
    }

    private void stubFailure(RuntimeException failure) {
        stubCall();
        when(callResponseSpec.chatResponse()).thenThrow(failure);
    }

    /** 只替换 ChatClient 协作对象，构造与 ask 的真实校验逻辑保持原样。 */
    private void stubCall() {
        ReflectionTestUtils.setField(client, "chatClient", chatClient);
        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.system(anyString())).thenReturn(requestSpec);
        when(requestSpec.user(anyString())).thenReturn(requestSpec);
        when(requestSpec.tools(any())).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callResponseSpec);
    }

    private AiProviderException assertInvalid(Executable invocation) {
        AiProviderException exception = assertThrows(AiProviderException.class, invocation);
        assertEquals(ErrorCode.AI_RESPONSE_INVALID, exception.getErrorCode());
        return exception;
    }
}

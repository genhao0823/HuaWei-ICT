package cloide.server.module.ai.provider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.sun.net.httpserver.HttpServer;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;

/** 验证 AI 出站请求工厂同时从连接配置与真实回环 302 行为上关闭重定向。 */
class NoRedirectClientHttpRequestFactoryTests {

    /** prepareConnection 必须覆盖 JDK 默认的自动跟随行为。 */
    @Test
    void prepareConnectionShouldDisableInstanceFollowRedirects() throws Exception {
        NoRedirectClientHttpRequestFactory factory = new NoRedirectClientHttpRequestFactory();
        HttpURLConnection connection = mock(HttpURLConnection.class);

        factory.prepareConnection(connection, "GET");

        verify(connection).setInstanceFollowRedirects(false);
    }

    /** 只访问动态回环端口：收到 302 后停在原响应，目标处理器不得执行。 */
    @Test
    void loopbackRedirectShouldNotBeFollowed() throws Exception {
        AtomicInteger sourceCalls = new AtomicInteger();
        AtomicInteger targetCalls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/redirect-source", exchange -> {
            sourceCalls.incrementAndGet();
            try {
                exchange.getResponseHeaders().add("Location", "/redirect-target");
                exchange.sendResponseHeaders(HttpStatus.FOUND.value(), -1);
            } finally {
                exchange.close();
            }
        });
        server.createContext("/redirect-target", exchange -> {
            targetCalls.incrementAndGet();
            try {
                exchange.sendResponseHeaders(HttpStatus.NO_CONTENT.value(), -1);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            NoRedirectClientHttpRequestFactory factory = new NoRedirectClientHttpRequestFactory();
            factory.setConnectTimeout(1000);
            factory.setReadTimeout(1000);
            RestClient client = RestClient.builder().requestFactory(factory).build();
            String source = "http://127.0.0.1:" + server.getAddress().getPort() + "/redirect-source";

            ResponseEntity<String> response = assertTimeoutPreemptively(Duration.ofSeconds(5),
                    () -> client.get().uri(source).retrieve().toEntity(String.class));

            assertEquals(HttpStatus.FOUND, response.getStatusCode());
            assertEquals(1, sourceCalls.get());
            assertEquals(0, targetCalls.get(), "重定向目标不应收到请求");
        } finally {
            server.stop(0);
        }
    }
}

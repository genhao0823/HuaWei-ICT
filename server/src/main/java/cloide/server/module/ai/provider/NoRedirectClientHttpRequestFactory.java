package cloide.server.module.ai.provider;

import java.io.IOException;
import java.net.HttpURLConnection;
import org.springframework.http.client.SimpleClientHttpRequestFactory;

/**
 * AI 出站专用 HTTP 请求工厂：禁止 JDK 自动跟随重定向，避免目标地址变化后绕过
 * {@link AiEgressPolicy} 在首次请求前执行的地址校验。
 */
public final class NoRedirectClientHttpRequestFactory extends SimpleClientHttpRequestFactory {

    @Override
    protected void prepareConnection(HttpURLConnection connection, String httpMethod) throws IOException {
        super.prepareConnection(connection, httpMethod);
        connection.setInstanceFollowRedirects(false);
    }
}

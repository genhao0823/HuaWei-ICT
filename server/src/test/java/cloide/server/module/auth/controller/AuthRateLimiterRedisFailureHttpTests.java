package cloide.server.module.auth.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import cloide.server.common.ClientIpResolver;
import cloide.server.common.GlobalExceptionHandler;
import cloide.server.config.AppProperties;
import cloide.server.module.auth.limit.LoginRateLimiter;
import cloide.server.module.auth.limit.RedisLoginRateLimiter;
import cloide.server.module.auth.limit.RegisterRateLimiter;
import cloide.server.module.auth.service.UserService;
import cloide.server.security.RedisTokenBlacklist;
import java.time.Clock;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** U26 HTTP 回归：真实 Redis 登录限流器遇 Redis 故障返回 503/50302。 */
class AuthRateLimiterRedisFailureHttpTests {

    /** Redis 抛 DataAccessException 时登录端点返回 503/50302，不进入登录业务。 */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void loginShouldReturnServiceUnavailableWhenRedisRateLimiterFails() throws Exception {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        when(redisTemplate.execute(ArgumentMatchers.<RedisScript<Long>>any(), anyList(),
                any(Object[].class)))
                .thenThrow(new DataAccessResourceFailureException("redis down"));
        AppProperties properties = new AppProperties();
        properties.getSecurity().setLoginLimitMaxAttempts(3);
        properties.getSecurity().setLoginLimitWindowSeconds(60);
        LoginRateLimiter loginLimiter = new RedisLoginRateLimiter(redisTemplate, properties);
        ObjectProvider<LoginRateLimiter> loginProvider = mock(ObjectProvider.class);
        when(loginProvider.getIfAvailable()).thenReturn(loginLimiter);
        ObjectProvider<RegisterRateLimiter> registerProvider = mock(ObjectProvider.class);
        when(registerProvider.getIfAvailable()).thenReturn(null);
        ObjectProvider<RedisTokenBlacklist> blacklistProvider = mock(ObjectProvider.class);
        when(blacklistProvider.getIfAvailable()).thenReturn(null);
        UserService userService = mock(UserService.class);
        AuthController controller = new AuthController(userService, blacklistProvider, loginProvider,
                registerProvider, new ClientIpResolver(properties), Clock.systemUTC(), properties);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler(60L))
                .build();

        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"Password123\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value(50302))
                .andExpect(jsonPath("$.message").value("redis unavailable"));

        verify(userService, never()).login(any());
    }
}

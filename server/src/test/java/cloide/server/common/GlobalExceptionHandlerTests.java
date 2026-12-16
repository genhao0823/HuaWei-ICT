package cloide.server.common;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.BindException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * 验证全局异常处理器的内建信号异常映射：未映射路径必须 404/40400，
 * 不允许落入 Exception 兜底误报 500（2026-09-14 联调缺陷回归）。
 */
class GlobalExceptionHandlerTests {

    /** NoResourceFoundException（静态资源缺失）映射为 HTTP 404 + 40400，而非兜底 500。 */
    @Test
    void noResourceFoundShouldMapToNotFound() {
        GlobalExceptionHandler handler = new GlobalExceptionHandler(60);
        NoResourceFoundException exception =
                new NoResourceFoundException(null, "api/no-such-path");

        ResponseEntity<ApiResponse<Void>> response = handler.handleNoResourceFound(exception);

        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
        assertEquals(40400, response.getBody().getCode());
    }

    /** NoHandlerFoundException（DispatcherServlet 无处理器，内网实测的真实类型）同样映射 404/40400。 */
    @Test
    void noHandlerFoundShouldMapToNotFound() {
        GlobalExceptionHandler handler = new GlobalExceptionHandler(60);
        NoHandlerFoundException exception = new NoHandlerFoundException("GET", "/api/no-such-path",
                org.springframework.http.HttpHeaders.EMPTY);

        ResponseEntity<ApiResponse<Void>> response = handler.handleNoResourceFound(exception);

        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
        assertEquals(40400, response.getBody().getCode());
    }

    /** 注册窗口 120 秒不能被共用的 42905 错映射为 Handler 配置的登录窗口 60 秒。 */
    @Test
    void registerWindowShouldOverrideLoginFallbackForRetryAfter() {
        GlobalExceptionHandler handler = new GlobalExceptionHandler(60);

        ResponseEntity<ApiResponse<Object>> response = handler.handleBusinessException(
                BusinessException.rateLimited(ErrorCode.LOGIN_RATE_LIMIT_REACHED, 120L));

        assertEquals(HttpStatus.TOO_MANY_REQUESTS, response.getStatusCode());
        assertEquals(42905, response.getBody().getCode());
        assertEquals("120", response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER));
    }

    /** 旧的登录限流异常未携带秒数时，继续回退到登录窗口配置。 */
    @Test
    void legacyLoginRateLimitShouldFallBackToConfiguredWindow() {
        GlobalExceptionHandler handler = new GlobalExceptionHandler(60);
        BusinessException exception = new BusinessException(ErrorCode.LOGIN_RATE_LIMIT_REACHED);

        ResponseEntity<ApiResponse<Object>> response = handler.handleBusinessException(exception);

        assertNull(exception.getRetryAfterSeconds());
        assertEquals("60", response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER));
        assertEquals(42905, response.getBody().getCode());
    }

    /** 零和负数都不是有效的 Retry-After 秒数，共用 42905 时仍采用旧回退规则。 */
    @Test
    void nonPositiveRetryAfterShouldFallBackToLoginWindow() {
        GlobalExceptionHandler handler = new GlobalExceptionHandler(60);

        for (long retryAfterSeconds : new long[]{0L, -1L}) {
            ResponseEntity<ApiResponse<Object>> response = handler.handleBusinessException(
                    BusinessException.rateLimited(ErrorCode.LOGIN_RATE_LIMIT_REACHED, retryAfterSeconds));

            assertEquals("60", response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER));
        }
    }

    /** 其他限流错误码未携带秒数时，不套用登录窗口或额外添加响应头。 */
    @Test
    void otherBusinessExceptionShouldNotAddRetryAfterHeader() {
        GlobalExceptionHandler handler = new GlobalExceptionHandler(60);

        ResponseEntity<ApiResponse<Object>> response = handler.handleBusinessException(
                new BusinessException(ErrorCode.AI_RATE_LIMIT_REACHED));

        assertFalse(response.getHeaders().containsKey(HttpHeaders.RETRY_AFTER));
    }

    /** 所有旧构造器均不隐式生成重试秒数，保持既有业务异常语义。 */
    @Test
    void legacyConstructorsShouldLeaveRetryAfterSecondsNull() {
        assertNull(new BusinessException(ErrorCode.RESOURCE_NOT_FOUND).getRetryAfterSeconds());
        assertNull(new BusinessException(ErrorCode.RESOURCE_CONFLICT, Map.of("id", 1))
                .getRetryAfterSeconds());
        assertNull(new BusinessException(ErrorCode.INTERNAL_SERVER_ERROR, new IllegalStateException("test"))
                .getRetryAfterSeconds());
    }

    /** 只用于触发框架级异常的探针控制器；真实接口上的同类行为见各控制器测试。 */
    @RestController
    public static class ProbeController {
        @GetMapping("/probe/header")
        String header(@RequestHeader("X-Required") String required) { return required; }

        @GetMapping("/probe/cookie")
        String cookie(@CookieValue("session") String session) { return session; }

        @PostMapping(value = "/probe/body", consumes = MediaType.APPLICATION_JSON_VALUE)
        String body(@RequestBody String payload) { return payload; }

        @GetMapping(value = "/probe/accept", produces = MediaType.APPLICATION_JSON_VALUE)
        Map<String, String> accept() { return Map.of("status", "ok"); }

        @GetMapping("/probe/path/{id}")
        String path(@PathVariable("missing") String missing) { return missing; }

        @PostMapping(value = "/probe/part", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
        String part(@RequestPart("file") MultipartFile file) { return file.getOriginalFilename(); }

        @GetMapping("/probe/bind")
        String bind() throws BindException {
            BeanPropertyBindingResult result = new BeanPropertyBindingResult(new Object(), "probe");
            result.addError(new FieldError("probe", "zeta", "SECRET_FIELD_VALUE_MARKER", false,
                    null, null, "invalid"));
            result.addError(new FieldError("probe", "alpha", "duplicate"));
            result.addError(new FieldError("probe", "alpha", "SECRET_FIELD_VALUE_MARKER_2", false,
                    null, null, "invalid"));
            throw new BindException(result);
        }
    }

    private MockMvc probe() {
        return MockMvcBuilders.standaloneSetup(new ProbeController())
                .setControllerAdvice(new GlobalExceptionHandler(60L)).build();
    }

    /** 后端审计 #16：缺必填请求头返回 400/40002，不能被 Exception 兜底成 500。 */
    @Test
    void missingRequiredHeaderShouldReturnBadRequest() throws Exception {
        probe().perform(get("/probe/header"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(40002));
    }

    /** 缺必填 Cookie 同样返回 400/40002。 */
    @Test
    void missingRequiredCookieShouldReturnBadRequest() throws Exception {
        probe().perform(get("/probe/cookie"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(40002));
    }

    /** 方法不支持返回 405/40500，并带 Allow 头。 */
    @Test
    void unsupportedMethodShouldReturnMethodNotAllowedWithAllowHeader() throws Exception {
        probe().perform(delete("/probe/header"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(header().string(HttpHeaders.ALLOW, containsString("GET")))
                .andExpect(jsonPath("$.code").value(40500));
    }

    /** 媒体类型不支持返回 415/41500。 */
    @Test
    void unsupportedMediaTypeShouldReturnUnsupportedMediaType() throws Exception {
        probe().perform(post("/probe/body").contentType(MediaType.TEXT_PLAIN).content("hello"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.code").value(41500));
    }

    /** U39：客户端 Accept 不可接受返回 406/40600，显式 JSON 避免内容协商二次失败。 */
    @Test
    void unacceptableAcceptShouldReturnNotAcceptableWithJsonBody() throws Exception {
        probe().perform(get("/probe/accept").accept(MediaType.IMAGE_PNG))
                .andExpect(status().isNotAcceptable())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value(40600))
                .andExpect(jsonPath("$.message").value("not acceptable"));
    }

    /** U40：缺路径变量返回 400/40002，日志只记录缺失变量名，不记录路径值。 */
    @Test
    void missingPathVariableShouldReturnBadRequestAndLogOnlyName() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);

        try {
            probe().perform(get("/probe/path/PATH_VALUE_MARKER"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value(40002));

            String logOutput = appender.list.stream()
                    .map(ILoggingEvent::getFormattedMessage)
                    .collect(Collectors.joining(System.lineSeparator()));
            assertTrue(logOutput.contains("missing"));
            assertFalse(logOutput.contains("PATH_VALUE_MARKER"));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    /** U40：缺 multipart 请求部分返回 400/40002。 */
    @Test
    void missingServletRequestPartShouldReturnBadRequest() throws Exception {
        probe().perform(multipart("/probe/part"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(40002));
    }

    /** U40：BindException 返回 400/40002，日志只记录去重排序后的字段名。 */
    @Test
    void bindExceptionShouldReturnBadRequestAndLogSortedUniqueFieldNames() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);

        try {
            probe().perform(get("/probe/bind"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value(40002));

            String logOutput = appender.list.stream()
                    .map(ILoggingEvent::getFormattedMessage)
                    .collect(Collectors.joining(System.lineSeparator()));
            assertTrue(logOutput.contains("[alpha, zeta]"));
            assertFalse(logOutput.contains("SECRET_FIELD_VALUE_MARKER"));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    /** 合规请求仍然到达控制器，新增的处理器不拦截正常流量。 */
    @Test
    void validRequestShouldStillReachTheController() throws Exception {
        probe().perform(get("/probe/header").header("X-Required", "value"))
                .andExpect(status().isOk())
                .andExpect(content().string("value"));
    }
}

package cloide.server.common;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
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

    /** 只用于触发框架级异常的探针控制器；真实接口上的同类行为见各控制器测试。 */
    @RestController
    public static class ProbeController {
        @GetMapping("/probe/header")
        String header(@RequestHeader("X-Required") String required) { return required; }

        @GetMapping("/probe/cookie")
        String cookie(@CookieValue("session") String session) { return session; }

        @PostMapping(value = "/probe/body", consumes = MediaType.APPLICATION_JSON_VALUE)
        String body(@RequestBody String payload) { return payload; }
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

    /** 合规请求仍然到达控制器，新增的处理器不拦截正常流量。 */
    @Test
    void validRequestShouldStillReachTheController() throws Exception {
        probe().perform(get("/probe/header").header("X-Required", "value"))
                .andExpect(status().isOk())
                .andExpect(content().string("value"));
    }
}

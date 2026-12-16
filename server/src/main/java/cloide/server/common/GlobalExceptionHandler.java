package cloide.server.common;

import jakarta.validation.ConstraintViolationException;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BindException;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingPathVariableException;
import org.springframework.web.bind.MissingRequestCookieException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.validation.FieldError;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * 将异常转换为统一的 API 响应格式。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private final long loginLimitWindowSeconds;

    /** 注入登录防爆破窗口秒数（Retry-After 头；属性缺失时默认 60）。 */
    public GlobalExceptionHandler(
            @Value("${cloide.security.login-limit-window-seconds:60}") long loginLimitWindowSeconds) {
        this.loginLimitWindowSeconds = loginLimitWindowSeconds;
    }

    /**
     * 处理业务异常，从异常中提取 ErrorCode 并返回对应的 HTTP 状态和响应体。
     * 携带冲突上下文数据时（如分支前移后的实际 SHA），透出到错误响应的 data 字段。
     *
     * @param exception 业务异常，携带 ErrorCode
     * @return 统一错误响应，状态码和文案由 ErrorCode 决定
     */
    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<ApiResponse<Object>> handleBusinessException(BusinessException exception) {
        ErrorCode errorCode = exception.getErrorCode();
        LOGGER.warn("Business exception: {}", errorCode.getMessage());
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(errorCode.getHttpStatus());
        Long retryAfterSeconds = exception.getRetryAfterSeconds();
        if (retryAfterSeconds != null && retryAfterSeconds > 0) {
            // 注册与登录共用错误码，优先使用实际触发限流的窗口秒数。
            builder.header(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfterSeconds));
        } else if (errorCode == ErrorCode.LOGIN_RATE_LIMIT_REACHED) {
            // 兼容未携带有效重试秒数的旧调用方，仍按登录窗口回退。
            builder.header(HttpHeaders.RETRY_AFTER, String.valueOf(loginLimitWindowSeconds));
        }
        if (exception.getData() != null) {
            return builder.body(ApiResponse.error(errorCode, errorCode.getMessage(), exception.getData()));
        }
        // 泛型不变：无数据路径也走 Object 工厂，统一返回 ApiResponse<Object>。
        return builder.body(ApiResponse.error(errorCode, errorCode.getMessage(), null));
    }

    /**
     * 处理 @Valid 请求体校验失败，仅记录校验不通过的字段名，不记录字段值。
     *
     * @param exception 请求体校验异常，包含校验失败的字段信息
     * @return 统一参数错误响应（400）
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Void>> handleMethodArgumentNotValidException(
            MethodArgumentNotValidException exception) {
        List<String> invalidFields = exception.getBindingResult()
                .getFieldErrors()
                .stream()
                .map(FieldError::getField)
                .distinct()
                .sorted()
                .toList();
        LOGGER.warn("Request validation failed for fields: {}", invalidFields);

        ErrorCode errorCode = ErrorCode.INVALID_REQUEST_PARAMETER;
        return ResponseEntity.status(errorCode.getHttpStatus()).body(ApiResponse.error(errorCode));
    }

    /**
     * 处理 @Validated 参数/路径参数校验失败，仅记录约束路径，不记录参数实际值。
     *
     * @param exception 约束校验异常，包含校验失败的参数路径
     * @return 统一参数错误响应（400）
     */
    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ApiResponse<Void>> handleConstraintViolationException(
            ConstraintViolationException exception) {
        List<String> invalidPaths = exception.getConstraintViolations()
                .stream()
                .map(violation -> violation.getPropertyPath().toString())
                .distinct()
                .sorted()
                .toList();
        LOGGER.warn("Constraint validation failed for paths: {}", invalidPaths);

        ErrorCode errorCode = ErrorCode.INVALID_REQUEST_PARAMETER;
        return ResponseEntity.status(errorCode.getHttpStatus()).body(ApiResponse.error(errorCode));
    }

    /**
     * 将缺失的必填查询参数转换为统一参数错误，不记录请求参数值。
     *
     * @param exception 必填查询参数缺失异常
     * @return 统一参数错误响应
     */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ApiResponse<Void>> handleMissingServletRequestParameterException(
            MissingServletRequestParameterException exception) {
        LOGGER.warn("Required request parameter is missing: {}", exception.getParameterName());
        ErrorCode errorCode = ErrorCode.INVALID_REQUEST_PARAMETER;
        return ResponseEntity.status(errorCode.getHttpStatus()).body(ApiResponse.error(errorCode));
    }

    /**
     * 将查询参数类型或时间格式转换失败统一映射为参数错误，不记录可能敏感的原始值。
     *
     * @param exception 查询参数类型转换异常
     * @return 统一参数错误响应
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiResponse<Void>> handleMethodArgumentTypeMismatchException(
            MethodArgumentTypeMismatchException exception) {
        LOGGER.warn("Request parameter type conversion failed: {}", exception.getName());
        ErrorCode errorCode = ErrorCode.INVALID_REQUEST_PARAMETER;
        return ResponseEntity.status(errorCode.getHttpStatus()).body(ApiResponse.error(errorCode));
    }

    /**
     * 将无法解析的 JSON 请求体转换为参数错误，不记录可能包含敏感字段的原始请求内容。
     *
     * @param exception JSON 反序列化异常
     * @return 统一参数错误响应
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiResponse<Void>> handleHttpMessageNotReadableException(
            HttpMessageNotReadableException exception) {
        LOGGER.warn("Request body could not be parsed");
        ErrorCode errorCode = ErrorCode.INVALID_REQUEST_PARAMETER;
        return ResponseEntity.status(errorCode.getHttpStatus()).body(ApiResponse.error(errorCode));
    }

    /**
     * 未映射的 API 路径会以两类内建信号异常出现——DispatcherServlet 无处理器时抛
     * NoHandlerFoundException，静态资源缺失时抛 NoResourceFoundException——必须在
     * 兜底之前统一转 404/40400；否则会被 Exception.class 兜底误判为内部错误
     * （2026-09-14 联调缺陷，见 Bug-fix/2026-09-14-unmapped-api-path-500.md）。
     *
     * @param exception 无处理器/资源异常
     * @return 统一资源不存在响应（404）
     */
    @ExceptionHandler({NoHandlerFoundException.class, NoResourceFoundException.class})
    public ResponseEntity<ApiResponse<Void>> handleNoResourceFound(Exception exception) {
        LOGGER.warn("No handler for requested path: {}", exception.getMessage());
        return ResponseEntity.status(ErrorCode.RESOURCE_NOT_FOUND.getHttpStatus())
                .body(ApiResponse.error(ErrorCode.RESOURCE_NOT_FOUND));
    }

    /**
     * 缺必填请求头或 Cookie 时映射为参数错误（400/40002），只记录缺失的名称。
     * 这些是框架级异常，不显式处理会被 Exception 兜底误报 500（后端审计 #16）。
     *
     * @param exception 缺请求头或缺 Cookie 异常
     * @return 统一参数错误响应
     */
    @ExceptionHandler({MissingRequestHeaderException.class, MissingRequestCookieException.class})
    public ResponseEntity<ApiResponse<Void>> handleMissingHeaderOrCookie(Exception exception) {
        String name = exception instanceof MissingRequestHeaderException header ? header.getHeaderName()
                : ((MissingRequestCookieException) exception).getCookieName();
        LOGGER.warn("Required request header or cookie is missing: {}", name);
        ErrorCode errorCode = ErrorCode.INVALID_REQUEST_PARAMETER;
        return ResponseEntity.status(errorCode.getHttpStatus()).body(ApiResponse.error(errorCode));
    }

    /**
     * 缺失路径变量或请求部分时映射为参数错误（400/40002），仅记录缺失名称，不记录值。
     *
     * @param exception 缺失路径变量或请求部分异常
     * @return 统一参数错误响应
     */
    @ExceptionHandler({MissingPathVariableException.class, MissingServletRequestPartException.class})
    public ResponseEntity<ApiResponse<Void>> handleMissingPathVariableOrPart(Exception exception) {
        String name = exception instanceof MissingPathVariableException pathVariable
                ? pathVariable.getVariableName()
                : ((MissingServletRequestPartException) exception).getRequestPartName();
        LOGGER.warn("Required request path variable or part is missing: {}", name);
        ErrorCode errorCode = ErrorCode.INVALID_REQUEST_PARAMETER;
        return ResponseEntity.status(errorCode.getHttpStatus()).body(ApiResponse.error(errorCode));
    }

    /**
     * 参数绑定失败时映射为参数错误（400/40002），仅记录去重排序后的字段名，不记录字段值。
     * 更具体的 MethodArgumentNotValidException 由上方专用处理器优先匹配。
     *
     * @param exception 参数绑定异常
     * @return 统一参数错误响应
     */
    @ExceptionHandler(BindException.class)
    public ResponseEntity<ApiResponse<Void>> handleBindException(BindException exception) {
        List<String> invalidFields = exception.getBindingResult()
                .getFieldErrors()
                .stream()
                .map(FieldError::getField)
                .distinct()
                .sorted()
                .toList();
        LOGGER.warn("Request binding failed for fields: {}", invalidFields);
        ErrorCode errorCode = ErrorCode.INVALID_REQUEST_PARAMETER;
        return ResponseEntity.status(errorCode.getHttpStatus()).body(ApiResponse.error(errorCode));
    }

    /**
     * 请求方法不支持时映射为 405/40500，并按 RFC 9110 带 Allow 头。
     *
     * @param exception 方法不支持异常
     * @return 统一方法不允许响应（405）
     */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiResponse<Void>> handleMethodNotSupported(HttpRequestMethodNotSupportedException exception) {
        LOGGER.warn("Request method not supported: {}", exception.getMethod());
        ErrorCode errorCode = ErrorCode.METHOD_NOT_ALLOWED;
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(errorCode.getHttpStatus());
        if (exception.getSupportedHttpMethods() != null) {
            builder.header(HttpHeaders.ALLOW,
                    String.join(", ", exception.getSupportedHttpMethods().stream().map(HttpMethod::name).toList()));
        }
        return builder.body(ApiResponse.error(errorCode));
    }

    /**
     * 请求体媒体类型不支持时映射为 415/41500。
     *
     * @param exception 媒体类型不支持异常
     * @return 统一媒体类型不支持响应（415）
     */
    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ApiResponse<Void>> handleMediaTypeNotSupported(HttpMediaTypeNotSupportedException exception) {
        LOGGER.warn("Request media type not supported: {}", exception.getContentType());
        ErrorCode errorCode = ErrorCode.UNSUPPORTED_MEDIA_TYPE;
        return ResponseEntity.status(errorCode.getHttpStatus()).body(ApiResponse.error(errorCode));
    }

    /**
     * 客户端 Accept 媒体类型不可接受时映射为 406/40600；显式指定 JSON 避免内容协商二次失败。
     *
     * @param exception 媒体类型不可接受异常
     * @return 统一媒体类型不可接受响应（406，JSON）
     */
    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    public ResponseEntity<ApiResponse<Void>> handleMediaTypeNotAcceptable(
            HttpMediaTypeNotAcceptableException exception) {
        LOGGER.warn("Requested response media type is not acceptable");
        ErrorCode errorCode = ErrorCode.NOT_ACCEPTABLE;
        return ResponseEntity.status(errorCode.getHttpStatus())
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(errorCode));
    }

    /**
     * 兜底处理所有未匹配的异常，返回 500 内部错误，完整堆栈仅记录到日志。
     *
     * @param exception 未处理的异常
     * @return 固定内部错误响应（500）
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleException(Exception exception) {
        LOGGER.error("Unhandled exception", exception);
        ErrorCode errorCode = ErrorCode.INTERNAL_SERVER_ERROR;
        return ResponseEntity.status(errorCode.getHttpStatus()).body(ApiResponse.error(errorCode));
    }
}

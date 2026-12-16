package cloide.server.common;

/**
 * 业务异常，携带稳定的 API 错误码；可选携带供客户端处理冲突的业务数据与重试等待秒数。
 */
public class BusinessException extends RuntimeException {

    private final ErrorCode errorCode;
    private final transient Object data;
    private final Long retryAfterSeconds;

    /**
     * 创建一个业务异常，根据错误码设置异常消息。
     *
     * @param errorCode 业务错误码，决定 HTTP 状态和响应文案
     */
    public BusinessException(ErrorCode errorCode) {
        this(errorCode, null, null, null);
    }

    /**
     * 创建一个业务异常，携带供客户端继续处理所需的最小业务数据（如分支前移后的实际 SHA）。
     *
     * @param errorCode 业务错误码，决定 HTTP 状态和响应文案
     * @param data      冲突上下文数据，序列化进错误响应的 data 字段；不得包含敏感值
     */
    public BusinessException(ErrorCode errorCode, Object data) {
        this(errorCode, null, data, null);
    }

    /**
     * 创建一个业务异常，携带原始底层异常 cause，用于异常翻译场景。
     *
     * @param errorCode 业务错误码，决定 HTTP 状态和响应文案
     * @param cause     原始异常（如 DuplicateKeyException），保留技术原因便于排查
     */
    public BusinessException(ErrorCode errorCode, Throwable cause) {
        this(errorCode, cause, null, null);
    }

    private BusinessException(ErrorCode errorCode, Throwable cause, Object data, Long retryAfterSeconds) {
        super(errorCode.getMessage(), cause);
        this.errorCode = errorCode;
        this.data = data;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    /**
     * 创建限流异常，重试等待秒数由实际触发限流的窗口决定。
     *
     * @param errorCode         业务错误码，保持原有限流错误码不变
     * @param retryAfterSeconds 建议客户端等待的秒数；非正值由处理器按错误码执行既有回退规则
     * @return 携带重试等待秒数的业务异常
     */
    public static BusinessException rateLimited(ErrorCode errorCode, long retryAfterSeconds) {
        return new BusinessException(errorCode, null, null, retryAfterSeconds);
    }

    /**
     * 获取异常携带的业务错误码。
     *
     * @return 业务错误码，供 GlobalExceptionHandler 决定响应状态和文案
     */
    public ErrorCode getErrorCode() {
        return errorCode;
    }

    /**
     * 获取冲突上下文数据；null 表示无附加数据。
     *
     * @return 序列化进错误响应 data 字段的最小业务数据
     */
    public Object getData() {
        return data;
    }

    /**
     * 获取建议客户端等待的秒数；null 表示异常未携带该信息。
     *
     * @return 可空的重试等待秒数
     */
    public Long getRetryAfterSeconds() {
        return retryAfterSeconds;
    }
}

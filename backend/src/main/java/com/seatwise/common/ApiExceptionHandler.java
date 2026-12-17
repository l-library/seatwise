package com.seatwise.common;

import java.net.URI;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/** 统一错误体：RFC 9457 problem+json，附加 code 与 trace_id（docs/API.md 1.5）。 */
@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    private static final Map<String, String> TITLES = Map.ofEntries(
            Map.entry("UNAUTHENTICATED", "未认证"),
            Map.entry("FORBIDDEN", "无权访问"),
            Map.entry("NOT_FOUND", "资源不存在"),
            Map.entry("VALIDATION_FAILED", "参数校验失败"),
            Map.entry("POLICY_PARAM_OUT_OF_RANGE", "政策参数越界"),
            Map.entry("CONFIRMATION_REQUIRED", "缺少二次确认"),
            Map.entry("APPEAL_ALREADY_OPEN", "已有未结申诉"),
            Map.entry("BOOKING_STATE_CONFLICT", "当前状态不允许该操作"),
            Map.entry("LAYOUT_CONFLICT", "布局已被修改"),
            Map.entry("RULE_VIOLATION", "业务规则不满足"),
            Map.entry("SEAT_TAKEN", "该座位刚被占用"),
            Map.entry("SEAT_CODE_INVALID", "签到码无效"),
            Map.entry("QR_TOKEN_INVALID", "签到二维码无效"),
            Map.entry("QR_TOKEN_EXPIRED", "签到二维码已过期"),
            Map.entry("QR_TOKEN_ZONE_MISMATCH", "签到二维码不属于该区域"),
            Map.entry("WAITLIST_FULL", "候补队列已满"),
            Map.entry("WAITLIST_ALREADY_JOINED", "已加入该候补队列"),
            Map.entry("RATE_LIMITED", "请求过于频繁"),
            Map.entry("ACCOUNT_LOCKED", "账号已锁定"),
            Map.entry("IDEMPOTENCY_RESULT_UNAVAILABLE", "首次响应结果不可用"),
            Map.entry("SERVICE_UNAVAILABLE", "服务暂不可用"));

    @ExceptionHandler(ProblemException.class)
    public ResponseEntity<ProblemDetail> problem(ProblemException ex) {
        ProblemDetail detail = ProblemDetail.forStatusAndDetail(ex.status(), ex.getMessage());
        detail.setTitle(TITLES.getOrDefault(ex.code(), "请求失败"));
        detail.setType(URI.create("https://seatwise.local/problems/" + slug(ex.code())));
        detail.setProperty("code", ex.code());
        detail.setProperty("trace_id", traceId());
        ex.extras().forEach(detail::setProperty);
        ResponseEntity.BodyBuilder response = ResponseEntity.status(ex.status())
                .contentType(MediaType.APPLICATION_PROBLEM_JSON);
        Object retryAfter = ex.extras().get("retry_after_seconds");
        if (("RATE_LIMITED".equals(ex.code()) || "ACCOUNT_LOCKED".equals(ex.code()))
                && retryAfter != null) {
            response.header(HttpHeaders.RETRY_AFTER, retryAfter.toString());
        }
        return response.body(detail);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ProblemDetail> unreadable(HttpMessageNotReadableException ex) {
        return problem(new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                "请求体不是合法 JSON"));
    }

    @ExceptionHandler({
            MissingServletRequestParameterException.class,
            MissingRequestHeaderException.class,
            MissingServletRequestPartException.class,
            MethodArgumentTypeMismatchException.class,
            MethodArgumentNotValidException.class
    })
    public ResponseEntity<ProblemDetail> badRequest(Exception ex) {
        return problem(new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                "请求参数缺失或格式错误", validationExtras(fieldOf(ex))));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ProblemDetail> uploadTooLarge(MaxUploadSizeExceededException ex) {
        return problem(new ProblemException(HttpStatus.PAYLOAD_TOO_LARGE, "VALIDATION_FAILED",
                "上传超限：图片不得超过 10 MiB，请缩小后重试"));
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ProblemDetail> notFound(NoResourceFoundException ex) {
        return problem(new ProblemException(HttpStatus.NOT_FOUND, "NOT_FOUND", "资源不存在"));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ProblemDetail> unexpected(Exception ex) {
        String traceId = traceId();
        log.error("unexpected error, trace_id={}", traceId, ex);
        ProblemDetail detail = ProblemDetail.forStatusAndDetail(
                HttpStatus.INTERNAL_SERVER_ERROR, "服务器内部错误");
        detail.setTitle("服务器内部错误");
        detail.setType(URI.create("https://seatwise.local/problems/internal"));
        detail.setProperty("code", "INTERNAL");
        detail.setProperty("trace_id", traceId);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(detail);
    }

    private static String fieldOf(Exception ex) {
        return switch (ex) {
            case MissingServletRequestParameterException missing -> missing.getParameterName();
            case MissingRequestHeaderException missing -> missing.getHeaderName();
            case MethodArgumentTypeMismatchException mismatch -> mismatch.getName();
            case MethodArgumentNotValidException invalid -> invalid.getBindingResult().getFieldError() == null
                    ? null
                    : invalid.getBindingResult().getFieldError().getField();
            default -> null;
        };
    }

    private static Map<String, Object> validationExtras(String field) {
        return field == null
                ? Map.of()
                : Map.of("errors", List.of(Map.of("field", field, "message", "参数缺失或格式错误")));
    }

    private static String slug(String code) {
        return code.toLowerCase(Locale.ROOT).replace('_', '-');
    }

    private static String traceId() {
        byte[] bytes = new byte[6];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }
}

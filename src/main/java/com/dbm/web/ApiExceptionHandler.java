package com.dbm.web;

import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BindException;
import org.springframework.validation.ObjectError;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import com.dbm.safety.AuditService;
import com.dbm.safety.ReadOnlyViolationException;
import com.dbm.safety.SafetyException;

import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;

/**
 * 统一的 REST 错误处理：所有 AJAX 接口失败时都返回同一套 JSON。
 *
 * <pre>{ "ok": false, "error": true, "status": 403, "message": "…", "detail": "…" }</pre>
 *
 * <p>映射规则（见 CONTRACTS.md §5.4）：</p>
 * <ul>
 *   <li>安全策略拒绝 / 只读违规 → 403，并写入 DENIED 审计；</li>
 *   <li>参数非法 → 400；</li>
 *   <li>数据库连接或 SQL 失败 → 502；</li>
 *   <li>其它未预期异常 → 500，并写入 ERROR 审计。</li>
 * </ul>
 */
@Slf4j
@RestControllerAdvice
public class ApiExceptionHandler {

    private final AuditService audit;

    public ApiExceptionHandler(AuditService audit) {
        this.audit = audit;
    }

    // --------------------------------------------------------------- 403 safety

    @ExceptionHandler({SafetyException.class, ReadOnlyViolationException.class})
    public ResponseEntity<Map<String, Object>> handleSafety(RuntimeException e,
                                                           HttpServletRequest request) {
        String message = blankToDefault(e.getMessage(), "安全策略拒绝了本次操作。");
        audit.denied("API_SAFETY_" + requestLabel(request), safeTarget(request), abbreviate(message));
        log.warn("安全策略拒绝 {}: {}", requestLabel(request), message);
        return body(HttpStatus.FORBIDDEN, message, null);
    }

    // ------------------------------------------------------------ 400 bad input

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> handleIllegalArgument(IllegalArgumentException e) {
        return body(HttpStatus.BAD_REQUEST, blankToDefault(e.getMessage(), "请求参数不合法。"), null);
    }

    @ExceptionHandler(BindException.class)
    public ResponseEntity<Map<String, Object>> handleBinding(BindException e) {
        StringBuilder sb = new StringBuilder();
        for (ObjectError error : e.getBindingResult().getAllErrors()) {
            if (sb.length() > 0) {
                sb.append("；");
            }
            sb.append(error.getDefaultMessage());
        }
        return body(HttpStatus.BAD_REQUEST, blankToDefault(sb.toString(), "请求参数校验失败。"), null);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> handleUnreadable(HttpMessageNotReadableException e) {
        return body(HttpStatus.BAD_REQUEST, "请求体不是合法的 JSON 或字段类型不正确。", null);
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<Map<String, Object>> handleMissingParam(
            MissingServletRequestParameterException e) {
        return body(HttpStatus.BAD_REQUEST, "缺少必需的参数：" + e.getParameterName(), null);
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Map<String, Object>> handleTypeMismatch(
            MethodArgumentTypeMismatchException e) {
        return body(HttpStatus.BAD_REQUEST, "参数 " + e.getName() + " 的格式不正确。", null);
    }

    // --------------------------------------------------------- 405 / 404 routing

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> handleMethod(HttpRequestMethodNotSupportedException e) {
        return body(HttpStatus.METHOD_NOT_ALLOWED, "不支持的请求方法：" + e.getMethod() + "。", null);
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Map<String, Object>> handleNoResource(NoResourceFoundException e) {
        return body(HttpStatus.NOT_FOUND, "请求的资源不存在：" + e.getResourcePath(), null);
    }

    // -------------------------------------------------------------- 502 database

    @ExceptionHandler(SQLException.class)
    public ResponseEntity<Map<String, Object>> handleSql(SQLException e, HttpServletRequest request) {
        String message = blankToDefault(e.getMessage(), "数据库操作失败。");
        audit.error("API_SQL_" + requestLabel(request), safeTarget(request), abbreviate(message));
        log.warn("数据库操作失败 {}: {}", requestLabel(request), message);
        return body(HttpStatus.BAD_GATEWAY, message, e.getSQLState());
    }

    // --------------------------------------------------------------- 500 others

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleOther(Exception e, HttpServletRequest request) {
        String message = blankToDefault(e.getMessage(), e.getClass().getSimpleName());
        audit.error("API_ERROR_" + requestLabel(request), safeTarget(request), abbreviate(message));
        log.error("接口处理异常 {}: {}", requestLabel(request), message, e);
        return body(HttpStatus.INTERNAL_SERVER_ERROR, "服务器内部错误：" + message, null);
    }

    // ------------------------------------------------------------------ helpers

    private static ResponseEntity<Map<String, Object>> body(HttpStatus status, String message,
                                                            String detail) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ok", false);
        payload.put("error", true);
        payload.put("status", status.value());
        payload.put("message", message);
        if (detail != null && !detail.isBlank()) {
            payload.put("detail", detail);
        }
        return ResponseEntity.status(status).body(payload);
    }

    private static String requestLabel(HttpServletRequest request) {
        return request == null ? "unknown" : request.getMethod() + " " + request.getRequestURI();
    }

    private static String safeTarget(HttpServletRequest request) {
        if (request == null) {
            return "web";
        }
        String uri = request.getRequestURI();
        return uri == null || uri.isBlank() ? "web" : uri;
    }

    private static String blankToDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.strip();
    }

    /** 审计 detail 只保留有限长度，防止异常消息过长。 */
    private static String abbreviate(String value) {
        if (value == null) {
            return null;
        }
        String text = value.strip();
        return text.length() <= 800 ? text : text.substring(0, 800) + "…";
    }
}

package com.ontomind.common.exception;

import com.fasterxml.jackson.databind.exc.InvalidFormatException;
import com.ontomind.common.response.Result;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.apache.catalina.connector.ClientAbortException;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;

import java.util.stream.Collectors;

/**
 * 全局异常处理器
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    /**
     * 业务异常（根据异常 code 动态设置 HTTP 状态码）
     */
    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<Result<Void>> handleBusinessException(BusinessException e) {
        log.warn("业务异常: {}", e.getMessage());
        HttpStatus httpStatus = HttpStatus.resolve(e.getCode());
        if (httpStatus == null) {
            httpStatus = HttpStatus.INTERNAL_SERVER_ERROR;
        }
        return ResponseEntity.status(httpStatus).body(Result.error(e.getCode(), e.getMessage()));
    }

    /**
     * 资源未找到
     */
    @ExceptionHandler(NotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Result<Void> handleNotFoundException(NotFoundException e) {
        log.warn("资源未找到: {}", e.getMessage());
        return Result.notFound(e.getMessage());
    }

    /**
     * 数据库唯一约束冲突（并发/重复提交时应用层 exists 检查拦不住，由唯一约束兜底）。
     * 注意：DataIntegrityViolationException 也会包裹「值太长」等非唯一约束错误
     * （如把文件夹路径写进 varchar(36) 的 tenant_id），必须区分开，否则会误导为「名称重复」。
     */
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<Result<Void>> handleDataIntegrityViolation(DataIntegrityViolationException e) {
        String msg = e.getMostSpecificCause() != null
                ? e.getMostSpecificCause().getMessage()
                : e.getMessage();
        log.warn("数据完整性冲突: {}", msg);
        // 「值太长」是列宽不足，并非名称重复，返回 400 并给出真实原因。
        if (msg != null && (msg.contains("value too long") || msg.contains("22001"))) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(Result.error(400, "数据值超出字段长度限制"));
        }
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(Result.error(409, "数据已存在（名称重复，可能是重复提交），请刷新后重试"));
    }

    /**
     * 接口不存在（URL 无匹配的 Controller 方法）
     */
    @ExceptionHandler(NoHandlerFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public Result<Void> handleNoHandlerFoundException(NoHandlerFoundException e) {
        log.warn("接口不存在: {} {}", e.getHttpMethod(), e.getRequestURL());
        return Result.error(404, "接口不存在: " + e.getRequestURL());
    }

    /**
     * 参数校验异常
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Result<Void> handleValidationException(MethodArgumentNotValidException e) {
        String message = e.getBindingResult().getFieldErrors().stream()
                .map(error -> error.getField() + ": " + error.getDefaultMessage())
                .collect(Collectors.joining("; "));
        log.warn("参数校验失败: {}", message);
        return Result.badRequest(message);
    }

    /**
     * 请求体解析异常（如枚举值不匹配）
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Result<Void> handleHttpMessageNotReadableException(HttpMessageNotReadableException e) {
        String message = "请求参数格式错误";
        if (e.getCause() instanceof InvalidFormatException) {
            InvalidFormatException ife = (InvalidFormatException) e.getCause();
            if (ife.getTargetType() != null && ife.getTargetType().isEnum()) {
                message = "枚举值无效: " + ife.getValue() + ", 可选值: " + java.util.Arrays.toString(ife.getTargetType().getEnumConstants());
            }
        }
        log.warn("请求体解析失败: {} - {}", message, e.getMessage());
        return Result.badRequest(message);
    }

    /**
     * 访问被拒绝
     */
    @ExceptionHandler(AccessDeniedException.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    public Result<Void> handleAccessDeniedException(AccessDeniedException e) {
        log.warn("访问被拒绝: {}", e.getMessage());
        return Result.forbidden("权限不足，无法访问该资源");
    }

    /**
     * Content-Type 不支持（如 curl 缺少 -H "Content-Type: application/json"）
     */
    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    @ResponseStatus(HttpStatus.UNSUPPORTED_MEDIA_TYPE)
    public Result<Void> handleHttpMediaTypeNotSupportedException(HttpMediaTypeNotSupportedException e) {
        log.warn("不支持的 Content-Type: {}", e.getContentType());
        return Result.error(415, "不支持的 Content-Type: " + e.getContentType()
                + "，请使用 application/json，示例: -H \"Content-Type: application/json\"");
    }

    /**
     * HTTP 方法不支持（如 GET 请求 POST 接口）
     */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    @ResponseStatus(HttpStatus.METHOD_NOT_ALLOWED)
    public Result<Void> handleHttpRequestMethodNotSupportedException(HttpRequestMethodNotSupportedException e) {
        log.warn("不支持的 HTTP 方法: {}，支持的方法: {}", e.getMethod(), e.getSupportedHttpMethods());
        return Result.error(405, "不支持的 HTTP 方法: " + e.getMethod()
                + "，请使用: " + e.getSupportedHttpMethods());
    }

    /**
     * 缺少必填参数
     */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Result<Void> handleMissingServletRequestParameterException(MissingServletRequestParameterException e) {
        log.warn("缺少必填参数: {}", e.getParameterName());
        return Result.badRequest("缺少必填参数: " + e.getParameterName());
    }

    /**
     * 客户端主动断开连接（Broken pipe / Connection reset）或异步请求超时/连接不可用。
     * 均非服务端错误：不打印堆栈、不生成 errorId，仅 debug 级记录，避免刷屏掩盖真实故障。
     */
    @ExceptionHandler({ClientAbortException.class, AsyncRequestTimeoutException.class, AsyncRequestNotUsableException.class})
    public void handleClientDisconnect(Exception e) {
        log.debug("客户端连接中断或异步超时（非服务端错误）: {}", e.getClass().getSimpleName());
    }

    /**
     * 其他未捕获异常
     */
    @ExceptionHandler(Exception.class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    public Result<Void> handleException(Exception e) {
        // 客户端主动断开（关闭页面/点击停止/网络中断等）属正常现象，降噪处理，避免 ERROR 刷屏
        if (ClientAbortUtils.isClientAbort(e)) {
            log.debug("客户端连接中断（非服务端错误）: {}", e.getClass().getSimpleName());
            return Result.error("请求已中断");
        }
        String errorId = java.util.UUID.randomUUID().toString().substring(0, 8);
        log.error("系统异常 [errorId={}]: ", errorId, e);
        // 只返回通用错误信息和 errorId，不泄露内部异常细节（SQL 语句、堆栈等）
        // 用户可凭 errorId 联系管理员在日志中定位具体错误
        return Result.error("系统内部错误，请联系管理员，错误ID: " + errorId);
    }
}

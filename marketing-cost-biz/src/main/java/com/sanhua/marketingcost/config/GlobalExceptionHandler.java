package com.sanhua.marketingcost.config;

import cn.iocoder.yudao.framework.common.exception.enums.GlobalErrorCodeConstants;
import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.service.reprice.MonthlyQuotationControl.QuotationBlocked;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.Set;

/**
 * 全局异常处理。v1.3 起统一返回若依 {@link CommonResult}，
 * 错误码来自 {@link GlobalErrorCodeConstants}，与前端 /http.js 拦截器约定字段 {@code code/msg/data}。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);
    private static final Set<String> TRUSTED_AUTH_MESSAGES = Set.of(
            "账号未绑定业务单元，请联系管理员",
            "当前账号不属于所选业务单元"
    );

    @ExceptionHandler(MethodArgumentNotValidException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public CommonResult<Void> handleValidation(MethodArgumentNotValidException ex) {
        String message = ex.getBindingResult().getFieldErrors().stream()
                .map(e -> e.getField() + ": " + e.getDefaultMessage())
                .reduce((a, b) -> a + "; " + b)
                .orElse("参数校验失败");
        log.warn("参数校验失败: {}", message);
        return CommonResult.error(GlobalErrorCodeConstants.BAD_REQUEST.getCode(), message);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public CommonResult<Void> handleNotReadable(HttpMessageNotReadableException ex) {
        log.warn("请求体不可读: {}", ex.getMessage());
        return CommonResult.error(GlobalErrorCodeConstants.BAD_REQUEST.getCode(), "请求体格式错误");
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public CommonResult<Void> handleMissingParam(MissingServletRequestParameterException ex) {
        log.warn("缺少请求参数: {}", ex.getMessage());
        return CommonResult.error(GlobalErrorCodeConstants.BAD_REQUEST.getCode(),
                "缺少必要参数: " + ex.getParameterName());
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public CommonResult<Void> handleTypeMismatch(MethodArgumentTypeMismatchException ex) {
        log.warn("参数类型不匹配: {}", ex.getMessage());
        return CommonResult.error(GlobalErrorCodeConstants.BAD_REQUEST.getCode(),
                "参数类型错误: " + ex.getName());
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    @ResponseStatus(HttpStatus.METHOD_NOT_ALLOWED)
    public CommonResult<Void> handleMethodNotSupported(HttpRequestMethodNotSupportedException ex) {
        log.warn("不支持的请求方法: {}", ex.getMessage());
        return CommonResult.error(GlobalErrorCodeConstants.METHOD_NOT_ALLOWED.getCode(),
                "不支持的请求方法: " + ex.getMethod());
    }

    @ExceptionHandler(NoResourceFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public CommonResult<Void> handleNotFound(NoResourceFoundException ex) {
        return CommonResult.error(GlobalErrorCodeConstants.NOT_FOUND.getCode(), "资源不存在");
    }

    @ExceptionHandler(BadCredentialsException.class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    public CommonResult<Void> handleBadCredentials(BadCredentialsException ex) {
        log.warn("认证失败: {}", ex.getMessage());
        String message = TRUSTED_AUTH_MESSAGES.contains(ex.getMessage())
                ? ex.getMessage()
                : "用户名或密码错误";
        return CommonResult.error(GlobalErrorCodeConstants.UNAUTHORIZED.getCode(), message);
    }

    @ExceptionHandler(DisabledException.class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    public CommonResult<Void> handleDisabled(DisabledException ex) {
        log.warn("账户已禁用: {}", ex.getMessage());
        return CommonResult.error(GlobalErrorCodeConstants.UNAUTHORIZED.getCode(), "账户已禁用");
    }

    @ExceptionHandler(AccessDeniedException.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    public CommonResult<Void> handleAccessDenied(AccessDeniedException ex) {
        log.warn("权限不足: {}", ex.getMessage());
        return CommonResult.error(GlobalErrorCodeConstants.FORBIDDEN.getCode(), "权限不足");
    }

    /**
     * 业务层参数非法 —— 服务层手抛 {@link IllegalArgumentException}（如唯一性冲突、schema 不符）。
     * Plan B T9a 起使用：{@code PriceVariableService} 的 CRUD 校验失败走这条。
     */
    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public CommonResult<Void> handleIllegalArgument(IllegalArgumentException ex) {
        log.warn("业务参数非法: {}", ex.getMessage());
        return CommonResult.error(GlobalErrorCodeConstants.BAD_REQUEST.getCode(),
                ex.getMessage() == null ? "参数非法" : ex.getMessage());
    }

    @ExceptionHandler(OptimisticLockingFailureException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public CommonResult<Void> handleOptimisticLock(OptimisticLockingFailureException ex) {
        log.warn("编辑版本冲突: {}", ex.getMessage());
        return CommonResult.error(HttpStatus.CONFLICT.value(),
                ex.getMessage() == null ? "数据已被修改，请刷新后重试" : ex.getMessage());
    }

    @ExceptionHandler(com.sanhua.marketingcost.service.jjb.CostVersionRequiredException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public CommonResult<Void> handleCostVersionRequired(com.sanhua.marketingcost.service.jjb.CostVersionRequiredException ex) {
        return CommonResult.error(HttpStatus.CONFLICT.value(), ex.getMessage());
    }

    @ExceptionHandler(com.sanhua.marketingcost.service.EffectiveTechnicalDataException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public CommonResult<Void> handleTechnicalData(com.sanhua.marketingcost.service.EffectiveTechnicalDataException ex) {
        log.warn("核算资料未就绪: itemId={}, month={}, code={}",
                ex.oaFormItemId(), ex.accountingMonth(), ex.errorCode());
        return CommonResult.error(GlobalErrorCodeConstants.BAD_REQUEST.getCode(),
                ex.errorCode() + ": " + ex.getMessage());
    }

    @ExceptionHandler(QuotationBlocked.class)
    @ResponseStatus(HttpStatus.LOCKED)
    public CommonResult<Void> handleQuotationBlocked(QuotationBlocked ex) {
        return CommonResult.error(HttpStatus.LOCKED.value(), ex.getMessage());
    }

    @ExceptionHandler(Exception.class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    public CommonResult<Void> handleException(Exception ex) {
        log.error("未处理异常", ex);
        return CommonResult.error(GlobalErrorCodeConstants.INTERNAL_SERVER_ERROR.getCode(), "服务器内部错误");
    }
}

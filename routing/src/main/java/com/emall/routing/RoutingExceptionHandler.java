package com.emall.routing;

import com.emall.common.api.CommonExceptionHandlerSupport;
import com.emall.common.api.ErrorCode;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
class RoutingExceptionHandler extends CommonExceptionHandlerSupport {
    @Override
    protected HttpStatus statusFor(ErrorCode errorCode) {
        return errorCode == ErrorCode.CONFLICT ? HttpStatus.CONFLICT : super.statusFor(errorCode);
    }
}

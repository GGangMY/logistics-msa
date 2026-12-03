package com.yuksabal.company.global.exception;

import com.yuksabal.common.response.ApiResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

// company-service 전용 예외 처리. 여기서 처리하지 않는 예외는 common GlobalExceptionHandler가 처리한다.
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice
public class CompanyExceptionHandler {

    // @Version 충돌. flush·커밋 시점에 발생해 서비스 안에서 잡지 않고 여기서 409로 변환한다
    // 예: 업체 비활성화가 먼저 커밋한 뒤, 그 전에 읽은 상품·업체를 수정하려는 요청
    @ExceptionHandler(OptimisticLockingFailureException.class)
    public ResponseEntity<ApiResponse<Void>> handleOptimisticLock(OptimisticLockingFailureException e) {
        CompanyErrorCode errorCode = CompanyErrorCode.CONCURRENT_UPDATE;
        return ResponseEntity
                .status(errorCode.getStatus())
                .body(ApiResponse.fail(errorCode));
    }
}

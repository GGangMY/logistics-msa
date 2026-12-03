package com.yuksabal.company.global.exception;

import com.yuksabal.common.response.ApiResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.orm.ObjectOptimisticLockingFailureException;

import static org.assertj.core.api.Assertions.assertThat;

class CompanyExceptionHandlerTest {

    private final CompanyExceptionHandler handler = new CompanyExceptionHandler();

    @Test
    @DisplayName("@Version 충돌은 409 CONCURRENT_UPDATE로 응답한다")
    void optimisticLockConflictIs409() {
        // JPA 저장소가 flush·커밋 때 던지는 예외 (Spring이 Hibernate의 StaleObjectStateException을 바꾼 것)
        var conflict = new ObjectOptimisticLockingFailureException("Product", "id");

        ResponseEntity<ApiResponse<Void>> response = handler.handleOptimisticLock(conflict);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().success()).isFalse();
        assertThat(response.getBody().error().code()).isEqualTo(CompanyErrorCode.CONCURRENT_UPDATE.name());
    }
}

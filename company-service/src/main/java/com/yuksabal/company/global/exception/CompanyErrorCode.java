package com.yuksabal.company.global.exception;

import com.yuksabal.common.exception.ErrorCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;

// company-service 도메인 에러. 공통 에러는 CommonErrorCode를 사용한다.
@Getter
@RequiredArgsConstructor
public enum CompanyErrorCode implements ErrorCode {
    // COMPANY 역할이 본인이 관리하지 않는 업체를 생성·수정하거나, 그 업체의 상품을 생성·수정·상태 변경·삭제하려 할 때
    COMPANY_ACCESS_DENIED(HttpStatus.FORBIDDEN, "본인 업체만 관리할 수 있습니다."),

    // 상품·업체 삭제(#137), 업체 관리 허브 변경(#161) 시 허브 재고나 진행 중인 주문이 남아 있음. 무엇이 남았는지는 details로 알려준다
    // 실제 응답 메시지는 요청별로 다르다 (예: "재고나 진행 중인 주문이 있어 상품을 삭제할 수 없습니다.")
    HAS_ACTIVE_WORK(HttpStatus.CONFLICT, "재고나 진행 중인 주문이 남아 있어 처리할 수 없습니다."),

    // 업체·상품을 읽은 뒤 다른 요청(업체 비활성화 등)이 먼저 바꿔 커밋함 (@Version 충돌)
    CONCURRENT_UPDATE(HttpStatus.CONFLICT, "다른 요청이 먼저 변경했습니다. 다시 조회 후 시도해 주세요.");

    private final HttpStatus status;
    private final String message;
}

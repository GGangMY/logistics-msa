package com.yuksabal.company.integration;

import com.yuksabal.common.auth.UserRole;
import com.yuksabal.common.exception.BusinessException;
import com.yuksabal.company.company.dto.request.CompanyStatusRequest;
import com.yuksabal.company.company.dto.request.CompanyUpdateRequest;
import com.yuksabal.company.company.entity.Company;
import com.yuksabal.company.company.service.CompanyService;
import com.yuksabal.company.product.dto.request.ProductCreateRequest;
import com.yuksabal.company.product.dto.request.ProductStatusRequest;
import com.yuksabal.company.product.dto.request.ProductUpdateRequest;
import com.yuksabal.company.product.entity.Product;
import com.yuksabal.company.product.service.ProductService;
import com.yuksabal.company.support.PostgresConcurrencyTestSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.OptimisticLockingFailureException;

import java.sql.Connection;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.yuksabal.common.exception.CommonErrorCode.BUSINESS_RULE_VIOLATION;
import static org.assertj.core.api.Assertions.assertThat;

// 업체 상태 변경과 겹치는 요청이 "활성 상품은 항상 활성 업체에 속한다"와 MASTER의 비활성화를 지키는지 확인한다
// 모든 시나리오는 업체 비활성화(T2)가 먼저 잠금 줄에 서고, 겹치는 요청(T1)이 뒤에 서는 순서를 강제한다 (PostgresConcurrencyTestSupport)
// 응답 순서가 아니라 최종 데이터로 확인한다
class CompanyStatusConcurrencyTest extends PostgresConcurrencyTestSupport {

    @Autowired
    private CompanyService companyService;
    @Autowired
    private ProductService productService;

    @Test
    @DisplayName("#147 업체 비활성화 중 상품 등록: 업체 잠금을 기다린 뒤 422, 비활성 업체에 활성 상품 없음")
    void createProductWhileDeactivating() throws Exception {
        // 사전 조건: 활성 업체 C와 활성 상품 P0. P0 행을 잡아 업체 비활성화를 "업체 잠금 후, 상품 갱신 전"에 멈춘다
        Company company = saveCompany("[CT] 등록 경합");
        Product held = saveProduct(company, "기존 상품");
        Connection lockHolder = lockRow("p_products", "product_id", held.getId());

        // 이렇게 하면: 업체 비활성화(T2)가 P0에서 기다리는 동안 상품 등록(T1)을 보낸다
        Future<?> deactivate = start(() -> companyService.changeCompanyStatus(
                company.getId(), new CompanyStatusRequest(false), UserRole.MASTER));
        awaitLockWaiters(1);
        Future<?> create = start(() -> productService.createProduct(
                company.getId(), new ProductCreateRequest("새 상품", null, 1000L), MASTER_ID, UserRole.MASTER));
        awaitLockWaitersOrDone(2, create);
        release(lockHolder);

        // 이렇게 돼야 한다: 비활성화는 성공, 등록은 비활성 업체라 422, 규칙 위반 0건
        assertThat(failureOf(deactivate)).isNull();
        assertThat(failureOf(create)).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(BUSINESS_RULE_VIOLATION));
        assertThat(activeProductsInInactiveCompanies()).isZero();
    }

    @Test
    @DisplayName("#147 업체 비활성화 중 상품 활성화: 업체 잠금을 기다린 뒤 422, 상품은 비활성 그대로")
    void activateProductWhileDeactivating() throws Exception {
        // 사전 조건: 활성 업체 C, 활성 상품 P0(잡아 둘 행), 비활성 상품 P1(활성화할 상품)
        Company company = saveCompany("[CT] 활성화 경합");
        Product held = saveProduct(company, "기존 상품");
        Product target = saveProduct(company, "비활성 상품");
        setProductActive(target.getId(), false);
        Connection lockHolder = lockRow("p_products", "product_id", held.getId());

        // 이렇게 하면: 업체 비활성화(T2)가 P0에서 기다리는 동안 P1 활성화(T1)를 보낸다
        Future<?> deactivate = start(() -> companyService.changeCompanyStatus(
                company.getId(), new CompanyStatusRequest(false), UserRole.MASTER));
        awaitLockWaiters(1);
        Future<?> activate = start(() -> productService.changeProductStatus(
                target.getId(), new ProductStatusRequest(true), MASTER_ID, UserRole.MASTER));
        awaitLockWaitersOrDone(2, activate);
        release(lockHolder);

        // 이렇게 돼야 한다: 활성화는 비활성 업체라 422, P1은 비활성, 규칙 위반 0건
        assertThat(failureOf(deactivate)).isNull();
        assertThat(failureOf(activate)).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(BUSINESS_RULE_VIOLATION));
        assertThat(isProductActive(target.getId())).isFalse();
        assertThat(activeProductsInInactiveCompanies()).isZero();
    }

    @Test
    @DisplayName("업체 비활성화 중 상품 정보 수정: 수정이 비활성화된 상품을 다시 활성으로 덮어쓰지 않는다")
    void updateProductWhileDeactivating() throws Exception {
        // 사전 조건: 활성 업체 C와 활성 상품 P0. P0 행을 잡아 업체 비활성화를 "상품 갱신 직전"에 멈춘다
        Company company = saveCompany("[CT] 상품 수정 경합");
        Product product = saveProduct(company, "수정할 상품");
        Connection lockHolder = lockRow("p_products", "product_id", product.getId());

        // 이렇게 하면: 업체 비활성화(T2)가 P0에서 기다리는 동안, 상품 이름 수정(T1)이 P0을 (활성 상태로) 읽고 갱신하려 한다
        Future<?> deactivate = start(() -> companyService.changeCompanyStatus(
                company.getId(), new CompanyStatusRequest(false), UserRole.MASTER));
        awaitLockWaiters(1);
        Future<?> update = start(() -> productService.updateProduct(
                product.getId(), new ProductUpdateRequest("바뀐 이름", null, null), MASTER_ID, UserRole.MASTER));
        awaitLockWaitersOrDone(2, update);
        release(lockHolder);

        // 이렇게 돼야 한다: 비활성화가 먼저 커밋하고, 그 전에 읽은 상품으로 수정한 요청은 @Version 충돌(409)로 끝난다
        // 업체 비활성화가 끈 상품은 비활성으로 남는다
        assertThat(failureOf(deactivate)).isNull();
        assertThat(failureOf(update)).isInstanceOf(OptimisticLockingFailureException.class);
        assertThat(isCompanyActive(company.getId())).isFalse();
        assertThat(isProductActive(product.getId())).as("상품 is_active").isFalse();
        assertThat(activeProductsInInactiveCompanies()).isZero();
    }

    @Test
    @DisplayName("업체 비활성화 중 업체 정보 수정: 수정이 MASTER의 비활성화를 되돌리지 않는다")
    void updateCompanyWhileDeactivating() throws Exception {
        // 사전 조건: 활성 업체 C. C 행을 잡아 업체 비활성화가 잠금 줄에 서게 한다
        Company company = saveCompany("[CT] 업체 수정 경합");
        Connection lockHolder = lockRow("p_companies", "company_id", company.getId());

        // 이렇게 하면: 업체 비활성화(T2)가 C 잠금을 기다리는 동안, 업체 이름 수정(T1)이 C를 (활성 상태로) 읽고 갱신하려 한다
        Future<?> deactivate = start(() -> companyService.changeCompanyStatus(
                company.getId(), new CompanyStatusRequest(false), UserRole.MASTER));
        awaitLockWaiters(1);
        Future<?> update = start(() -> companyService.updateCompany(
                company.getId(), new CompanyUpdateRequest("바뀐 업체명", null, null, null, null, null),
                MASTER_ID, UserRole.MASTER));
        awaitLockWaitersOrDone(2, update);
        release(lockHolder);

        // 이렇게 돼야 한다: 비활성화가 먼저 커밋하고, 그 전에 읽은 업체로 수정한 요청은 @Version 충돌(409)로 끝난다
        // 업체는 비활성으로 남는다
        assertThat(failureOf(deactivate)).isNull();
        assertThat(failureOf(update)).isInstanceOf(OptimisticLockingFailureException.class);
        assertThat(isCompanyActive(company.getId())).as("업체 is_active").isFalse();
    }

    // 요청이 끝날 때까지 기다리고, 실패했으면 원인 예외를 돌려준다 (성공이면 null)
    private static Throwable failureOf(Future<?> request) throws InterruptedException {
        try {
            request.get(10, TimeUnit.SECONDS);
            return null;
        } catch (ExecutionException e) {
            return e.getCause();
        } catch (java.util.concurrent.TimeoutException e) {
            throw new AssertionError("요청이 10초 안에 끝나지 않았습니다.", e);
        }
    }
}

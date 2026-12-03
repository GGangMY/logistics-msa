package com.yuksabal.company.integration;

import com.yuksabal.common.auth.UserRole;
import com.yuksabal.company.company.dto.request.CompanyStatusRequest;
import com.yuksabal.company.company.entity.Company;
import com.yuksabal.company.company.service.CompanyService;
import com.yuksabal.company.product.dto.request.ProductUpdateRequest;
import com.yuksabal.company.product.entity.Product;
import com.yuksabal.company.product.service.ProductService;
import com.yuksabal.company.support.PostgresConcurrencyTestSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.OptimisticLockingFailureException;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

// 측정 전용 (평소 테스트에서는 돌지 않는다): MEASURE=1 ./gradlew :company-service:test --tests '*ConcurrencyMeasurement'
// 결과는 build/measure.log에 [측정] 줄로 덧붙인다 (Windows 콘솔은 한글 출력이 깨진다). 판정(assert)은 하지 않는다
@EnabledIfEnvironmentVariable(named = "MEASURE", matches = "1")
class CompanyStatusConcurrencyMeasurement extends PostgresConcurrencyTestSupport {

    private static final int ROUNDS = 100;
    private static final int THREADS = 10;
    private static final int UPDATES_PER_THREAD = 50;

    @Autowired
    private CompanyService companyService;
    @Autowired
    private ProductService productService;

    // 순서를 강제하지 않고 상품 수정과 업체 비활성화를 동시에 출발시켰을 때 규칙이 깨지는 횟수
    @Test
    void naturalRaceRate() throws Exception {
        int violations = 0;
        int conflicts = 0;
        for (int round = 0; round < ROUNDS; round++) {
            Company company = saveCompany("[CM] 경합 " + round);
            Product product = saveProduct(company, "상품 " + round);
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);

            Future<?> update = start(() -> {
                ready.countDown();
                go.await();
                return productService.updateProduct(product.getId(),
                        new ProductUpdateRequest("바뀐 이름", null, null), MASTER_ID, UserRole.MASTER);
            });
            Future<?> deactivate = start(() -> {
                ready.countDown();
                go.await();
                return companyService.changeCompanyStatus(company.getId(), new CompanyStatusRequest(false), UserRole.MASTER);
            });
            ready.await();
            go.countDown();
            if (waitQuietly(update) instanceof OptimisticLockingFailureException) {
                conflicts++;
            }
            waitQuietly(deactivate);

            if (!isCompanyActive(company.getId()) && isProductActive(product.getId())) {
                violations++;
            }
        }
        record("[측정] 강제 없는 동시 출발 %d회 중 규칙 위반 %d회, 상품 수정 충돌(409) %d회", ROUNDS, violations, conflicts);
    }

    // 같은 업체의 서로 다른 상품을 스레드마다 하나씩 맡아 연달아 수정한다 (업체 비활성화 없음, 평소 비용)
    @Test
    void updateLatencySameCompany() throws Exception {
        Company company = saveCompany("[CM] 지연");
        List<Product> products = new ArrayList<>();
        for (int i = 0; i < THREADS; i++) {
            products.add(saveProduct(company, "상품 " + i));
        }
        warmUp(products.get(0));

        List<Long> latenciesNanos = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger conflicts = new AtomicInteger();
        CountDownLatch ready = new CountDownLatch(THREADS);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<?>> workers = new ArrayList<>();
        for (Product product : products) {
            workers.add(start(() -> {
                ready.countDown();
                go.await();
                for (int i = 0; i < UPDATES_PER_THREAD; i++) {
                    long begin = System.nanoTime();
                    try {
                        productService.updateProduct(product.getId(),
                                new ProductUpdateRequest("이름 " + i, null, null), MASTER_ID, UserRole.MASTER);
                    } catch (OptimisticLockingFailureException e) {
                        conflicts.incrementAndGet();   // 충돌도 응답 하나로 보고 지연에 넣는다
                    }
                    latenciesNanos.add(System.nanoTime() - begin);
                }
                return null;
            }));
        }
        ready.await();
        long begin = System.nanoTime();
        go.countDown();
        for (Future<?> worker : workers) {
            worker.get(60, TimeUnit.SECONDS);
        }
        double seconds = (System.nanoTime() - begin) / 1e9;

        List<Long> sorted = new ArrayList<>(latenciesNanos);
        Collections.sort(sorted);
        record("[측정] 같은 업체 상품 수정 %d스레드 × %d회: 처리량 %.0f건/초, p50 %.2fms, p95 %.2fms, 최대 %.2fms, 충돌(409) %d건",
                THREADS, UPDATES_PER_THREAD, sorted.size() / seconds,
                percentileMillis(sorted, 0.50), percentileMillis(sorted, 0.95), sorted.get(sorted.size() - 1) / 1e6,
                conflicts.get());
    }

    private static void record(String format, Object... args) throws java.io.IOException {
        String line = String.format(format, args) + System.lineSeparator();
        java.nio.file.Files.writeString(java.nio.file.Path.of("build", "measure.log"), line, java.nio.charset.StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
    }

    private void warmUp(Product product) {
        for (int i = 0; i < 100; i++) {
            productService.updateProduct(product.getId(), new ProductUpdateRequest("예열 " + i, null, null),
                    MASTER_ID, UserRole.MASTER);
        }
    }

    private static double percentileMillis(List<Long> sorted, double p) {
        int index = (int) Math.ceil(p * sorted.size()) - 1;
        return sorted.get(Math.max(index, 0)) / 1e6;
    }

    // 실패 응답(409 등)도 결과의 하나로 보고, 실패 원인 예외를 돌려준다 (성공이면 null)
    private static Throwable waitQuietly(Future<?> request) throws InterruptedException {
        try {
            request.get(10, TimeUnit.SECONDS);
            return null;
        } catch (InterruptedException e) {
            throw e;
        } catch (java.util.concurrent.ExecutionException e) {
            return e.getCause();
        } catch (Exception e) {
            return e;
        }
    }
}

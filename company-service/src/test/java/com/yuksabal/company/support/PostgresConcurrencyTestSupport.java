package com.yuksabal.company.support;

import com.yuksabal.company.company.entity.Company;
import com.yuksabal.company.company.repository.CompanyRepository;
import com.yuksabal.company.global.client.HubClient;
import com.yuksabal.company.global.client.OrderClient;
import com.yuksabal.company.global.client.UserClient;
import com.yuksabal.company.product.entity.Product;
import com.yuksabal.company.product.repository.ProductRepository;
import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;

// 동시성 테스트: Service → DB(PostgreSQL 컨테이너)까지 실제로 실행하고, 다른 서비스(Feign)만 가짜로 둔다
// H2 대신 PostgreSQL을 쓰는 이유: 행 잠금(FOR UPDATE)의 대기 순서와 READ COMMITTED에서의 UPDATE 재평가가 실제 DB 동작이어야 한다
// Docker가 없으면 이 클래스를 상속한 테스트는 건너뛴다
//
// 경합 순서는 "잠금 잡는 연결(lockHolder)"로 강제한다 (T-11 수동 재현을 자동화한 것)
// → 별도 JDBC 연결이 행을 FOR UPDATE로 잡아 두고, 요청을 하나씩 출발시키며 pg_stat_activity로 잠금 대기에 들어갔는지 확인한 뒤 다음 요청을 보낸다
// → PostgreSQL은 같은 행을 기다리는 트랜잭션을 도착 순서대로 깨우므로, 매번 같은 순서가 재현된다
@SpringBootTest
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
public abstract class PostgresConcurrencyTestSupport {

    // 모든 테스트 클래스가 컨테이너 하나를 같이 쓴다. JVM이 끝나면 Testcontainers(Ryuk)가 정리한다
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    protected static final UUID HUB_ID = UUID.fromString("20000000-0000-4000-8000-000000000001");
    protected static final UUID MASTER_ID = UUID.fromString("10000000-0000-4000-8000-000000000001");

    private static final Duration WAIT_LIMIT = Duration.ofSeconds(10);

    @Autowired
    protected CompanyRepository companyRepository;
    @Autowired
    protected ProductRepository productRepository;
    @Autowired
    protected JdbcTemplate jdbcTemplate;

    @MockBean
    protected HubClient hubClient;
    @MockBean
    protected UserClient userClient;
    @MockBean
    protected OrderClient orderClient;

    protected final ExecutorService executor = Executors.newCachedThreadPool();

    // test 프로필의 H2 설정을 PostgreSQL 컨테이너로 덮어쓴다. schema.sql(부분 유니크 인덱스)도 실행한다
    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        POSTGRES.start();
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.sql.init.mode", () -> "always");
    }

    @AfterEach
    void cleanUp() {
        executor.shutdownNow();
        jdbcTemplate.update("DELETE FROM company_service.p_products");
        jdbcTemplate.update("DELETE FROM company_service.p_companies");
    }

    // ---- 준비 데이터 ----

    protected Company saveCompany(String name) {
        return companyRepository.save(Company.builder()
                .hubId(HUB_ID)
                .ownerId(UUID.randomUUID())
                .companyName(name)
                .address("서울특별시 테스트로 1")
                .build());
    }

    protected Product saveProduct(Company company, String name) {
        return productRepository.save(Product.builder()
                .company(company)
                .productName(name)
                .unitPrice(1000L)
                .build());
    }

    protected void setProductActive(UUID productId, boolean active) {
        jdbcTemplate.update("UPDATE company_service.p_products SET is_active = ? WHERE product_id = ?", active, productId);
    }

    // ---- 확인 ----

    // 규칙 "활성 상품은 항상 활성 업체에 속한다"를 어긴 상품 수 (삭제되지 않은 행만)
    protected int activeProductsInInactiveCompanies() {
        Integer count = jdbcTemplate.queryForObject("""
                SELECT count(*) FROM company_service.p_products p
                JOIN company_service.p_companies c ON c.company_id = p.company_id
                WHERE p.deleted_at IS NULL AND c.deleted_at IS NULL
                  AND p.is_active AND NOT c.is_active
                """, Integer.class);
        return count == null ? 0 : count;
    }

    protected boolean isCompanyActive(UUID companyId) {
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject(
                "SELECT is_active FROM company_service.p_companies WHERE company_id = ?", Boolean.class, companyId));
    }

    protected boolean isProductActive(UUID productId) {
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject(
                "SELECT is_active FROM company_service.p_products WHERE product_id = ?", Boolean.class, productId));
    }

    // ---- 순서 강제 도구 ----

    // 앱의 커넥션 풀 밖에서 행을 잡는 연결. 닫으면(rollback) 잠금이 풀린다
    protected Connection lockRow(String table, String idColumn, UUID id) throws SQLException {
        Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        connection.setAutoCommit(false);
        try (var statement = connection.prepareStatement(
                "SELECT 1 FROM company_service." + table + " WHERE " + idColumn + " = ? FOR UPDATE")) {
            statement.setObject(1, id);
            statement.executeQuery();
        }
        return connection;
    }

    protected static void release(Connection lockHolder) throws SQLException {
        lockHolder.rollback();
        lockHolder.close();
    }

    protected <T> Future<T> start(Callable<T> request) {
        return executor.submit(request);
    }

    // 행 잠금을 기다리는 세션이 count개가 될 때까지 기다린다 (잠금 대기에 들어가기 전에 다음 요청을 보내면 순서가 바뀐다)
    protected void awaitLockWaiters(int count) {
        awaitUntil(() -> lockWaiters() >= count, "잠금 대기 세션 " + count + "개");
    }

    // 조건이 먼저 참이 되거나 요청이 끝날 때까지 기다린다 (잠금이 없으면 요청이 기다리지 않고 끝난다 → 변이 테스트에서 이 경로를 탄다)
    protected void awaitLockWaitersOrDone(int count, Future<?> request) {
        awaitUntil(() -> lockWaiters() >= count || request.isDone(), "잠금 대기 세션 " + count + "개 또는 요청 종료");
    }

    private int lockWaiters() {
        Integer waiting = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'",
                Integer.class);
        return waiting == null ? 0 : waiting;
    }

    private static void awaitUntil(BooleanSupplier condition, String what) {
        long deadline = System.nanoTime() + WAIT_LIMIT.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError(what + "을(를) " + WAIT_LIMIT.toSeconds() + "초 안에 확인하지 못했습니다.");
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }
}

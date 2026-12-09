package com.example.ticketing.availability.inventory.application;

import com.example.ticketing.availability.inventory.domain.vo.HoldTarget;
import com.example.ticketing.availability.inventory.domain.vo.SaleTarget;
import com.example.ticketing.availability.inventory.domain.vo.TicketQuantity;
import com.example.ticketing.availability.inventory.infrastructure.JpaTicketStockStore;
import com.example.ticketing.availability.inventory.infrastructure.RedisStockInventoryStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static com.example.ticketing.availability.inventory.application.StockInventory.HoldOutcome.EXPIRED;
import static com.example.ticketing.availability.inventory.application.StockInventory.HoldOutcome.HELD;
import static com.example.ticketing.availability.inventory.application.StockInventory.HoldOutcome.INSUFFICIENT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named = "TICKETING_VERIFY_REDIS", matches = "true")
class StockInventoryTest {
    private final String screeningId = UUID.randomUUID().toString();
    private final List<String> keys = new ArrayList<>();
    private LettuceConnectionFactory connection;
    private StringRedisTemplate redis;
    private StockInventory inventory;

    @BeforeEach
    void prepareStock() {
        connection = new LettuceConnectionFactory("127.0.0.1", 6379);
        connection.afterPropertiesSet();
        redis = new StringRedisTemplate(connection);
        String key = "ticket:screening:" + screeningId + ":stock";
        keys.add(key);
        redis.opsForHash().putAll(key, Map.of("total", "3", "available", "3", "held", "0"));
        inventory = new StockInventory(new RedisStockInventoryStore(redis));
    }

    @AfterEach
    void cleanStock() {
        try {
            redis.delete(keys);
        } finally {
            connection.destroy();
        }
    }

    @Test
    @DisplayName("두 요청이 교차하면 한 건만 전량 확보하고 같은 키는 성공이나 부족을 재사용한다")
    void holdsTheFullQuantityAtMostOnce() {
        String firstId = newHoldId();
        String secondId = newHoldId();
        HoldTarget first = target("first", 2);
        HoldTarget second = target("second", 2);
        Instant deadline = Instant.now().plusSeconds(30);
        var firstResult = CompletableFuture.supplyAsync(() -> inventory.hold(firstId, first, deadline));
        var secondResult = CompletableFuture.supplyAsync(() -> inventory.hold(secondId, second, deadline));
        boolean firstWon = firstResult.join().outcome() == HELD;
        String winnerId = firstWon ? firstId : secondId;
        HoldTarget winner = firstWon ? first : second;
        String loserId = firstWon ? secondId : firstId;
        HoldTarget loser = firstWon ? second : first;
        var success = firstWon ? firstResult.join() : secondResult.join();
        assertNotNull(success.heldAt());
        assertEquals(HELD, success.outcome());
        assertEquals(INSUFFICIENT, (firstWon ? secondResult : firstResult).join().outcome());
        assertEquals(success, inventory.hold(winnerId, winner, Instant.EPOCH));
        assertEquals(1, inventory.balance(screeningId).available().value());
        assertTrue(inventory.release(winnerId, winner));
        assertEquals(INSUFFICIENT, inventory.hold(loserId, loser, deadline).outcome());
        assertEquals(3, inventory.balance(screeningId).available().value());
        assertThrows(IllegalStateException.class, () -> inventory.hold(winnerId, loser, deadline));
        assertEquals(EXPIRED, inventory.hold(newHoldId(), winner, Instant.EPOCH).outcome());
    }

    @Test
    @DisplayName("보호한 선점은 일반 해제가 막히고 소진과 복구는 각각 한 번만 반영된다")
    void consumesAndRestoresTheSameHoldOnlyOnce() {
        String id = newHoldId();
        HoldTarget target = target("buyer", 2);
        inventory.hold(id, target, Instant.now().plusSeconds(30));
        assertTrue(inventory.protect(id, target, "attempt"));
        assertFalse(inventory.release(id, target));
        assertTrue(inventory.consume(id, target));
        assertTrue(inventory.consume(id, target));
        assertEquals(1, inventory.balance(screeningId).available().value());
        assertEquals(0, inventory.balance(screeningId).held().value());
        var sale = new SaleTarget(id, screeningId, target.reservationId(), target.quantity());
        assertTrue(inventory.reflectRestoration(sale));
        assertTrue(inventory.reflectRestoration(sale));
        assertEquals(3, inventory.balance(screeningId).available().value());
    }

    @Test
    @DisplayName("이미 해제된 클릭의 지연 응답은 다음 클릭의 선점 보호를 바꿀 수 없다")
    void staleAttemptCannotTouchNewProtection() {
        String holdId = newHoldId();
        var target = target("buyer", 2);
        inventory.hold(holdId, target, Instant.now().plusSeconds(30));
        assertTrue(inventory.protect(holdId, target, "first"));
        assertTrue(inventory.unprotect(holdId, target, "first"));
        assertFalse(inventory.protect(holdId, target, "first"));
        assertTrue(inventory.protect(holdId, target, "second"));
        assertTrue(inventory.unprotect(holdId, target, "first"));
        assertFalse(inventory.unprotect(holdId, target, "unrelated"));
        assertFalse(inventory.release(holdId, target));
        assertTrue(inventory.unprotect(holdId, target, "second"));
        assertTrue(inventory.release(holdId, target));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "TICKETING_VERIFY_POSTGRES", matches = "true")
    @DisplayName("판매·복구는 원거래별 한 번만 반영되며 같은 트랜잭션에서 롤백된다")
    void sellsAndRestoresWithTheOriginalReceipt() {
        String schema = "inventory_test_" + UUID.randomUUID().toString().replace("-", "");
        var database = dataSource("");
        var admin = JdbcClient.create(database);
        admin.sql("CREATE SCHEMA " + schema).update();
        var factory = new LocalContainerEntityManagerFactoryBean();
        try {
            var fixture = dataSource("?currentSchema=" + schema);
            new ResourceDatabasePopulator(new ClassPathResource("db/migration/V1__screening.sql"),
                    new ClassPathResource("db/migration/V3__sales.sql")).execute(fixture);
            JdbcClient jdbc = JdbcClient.create(fixture);
            jdbc.sql("""
                    INSERT INTO screening (screening_id, opens_at, closes_at, starts_at, total_quantity,
                        registered_at, checkout_capacity, waiting_limit)
                    VALUES (:id, now(), now() + interval '1 hour', now() + interval '2 hours', 3, now(), 1, 10)
                    """).param("id", screeningId).update();
            jdbc.sql("INSERT INTO screening_stock (screening_id, total_quantity, sold_quantity) VALUES (:id, 3, 0)")
                    .param("id", screeningId).update();
            factory.setDataSource(fixture);
            factory.setPackagesToScan(JpaTicketStockStore.class.getPackageName());
            factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
            factory.afterPropertiesSet();
            var emf = factory.getObject();
            var transaction = new TransactionTemplate(new JpaTransactionManager(emf));
            var sales = new TicketStockSales(new JpaTicketStockStore(SharedEntityManagerCreator.createSharedEntityManager(emf)));
            var sale = new SaleTarget(newHoldId(), screeningId, "buyer", new TicketQuantity(2));
            var wrongSale = new SaleTarget(sale.holdId(), screeningId, "other", sale.quantity());

            transaction.executeWithoutResult(status -> {
                sales.sell(sale, sale);
                status.setRollbackOnly();
            });
            assertEquals(3, sales.unsold(screeningId));
            assertThrows(IllegalStateException.class,
                    () -> transaction.executeWithoutResult(status -> sales.restore(sale, sale)));
            transaction.executeWithoutResult(status -> sales.sell(sale, sale));
            transaction.executeWithoutResult(status -> sales.sell(sale, sale));
            assertEquals(1, sales.unsold(screeningId));
            assertThrows(IllegalStateException.class,
                    () -> transaction.executeWithoutResult(status -> sales.restore(wrongSale, wrongSale)));
            transaction.executeWithoutResult(status -> sales.restore(sale, sale));
            transaction.executeWithoutResult(status -> sales.restore(sale, sale));
            transaction.executeWithoutResult(status -> sales.sell(sale, sale));
            assertEquals(3, sales.unsold(screeningId));
        } finally {
            factory.destroy();
            admin.sql("DROP SCHEMA " + schema + " CASCADE").update();
        }
    }

    private static DriverManagerDataSource dataSource(String suffix) {
        var password = System.getenv().getOrDefault("TICKETING_POSTGRES_PASSWORD", "ticketing-local");
        return new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:5432/ticket_availability" + suffix,
                "postgres", password);
    }

    private HoldTarget target(String reservationId, int quantity) {
        return new HoldTarget(screeningId, reservationId, 1, new TicketQuantity(quantity));
    }

    private String newHoldId() {
        String id = UUID.randomUUID().toString();
        keys.add("ticket:hold:" + id);
        return id;
    }
}

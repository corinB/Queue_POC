package com.example.ticketing.availability.inventory.infrastructure;

import com.example.ticketing.availability.inventory.domain.model.TicketStock;
import com.example.ticketing.availability.inventory.domain.vo.SaleTarget;
import com.example.ticketing.availability.inventory.domain.vo.StockBalance;
import com.example.ticketing.availability.inventory.domain.vo.TicketQuantity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Id;
import jakarta.persistence.LockModeType;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public class JpaTicketStockStore {
    private final EntityManager entityManager;

    public JpaTicketStockStore(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    public TicketStock findStock(String screeningId) {
        return stockRow(screeningId, LockModeType.NONE).toDomain();
    }

    public TicketStock lockStock(String screeningId) {
        return stockRow(screeningId, LockModeType.PESSIMISTIC_WRITE).toDomain();
    }

    public Optional<Receipt> findReceipt(String holdId) {
        return Optional.ofNullable(entityManager.find(SaleReceiptRow.class, holdId)).map(SaleReceiptRow::toReceipt);
    }

    public void saveBalance(TicketStock stock) {
        stockRow(stock.screeningId(), LockModeType.NONE).soldQuantity = stock.balance().sold().value();
    }

    public void addReceipt(SaleTarget target) {
        entityManager.persist(new SaleReceiptRow(target));
    }

    public void markRestored(String holdId) {
        entityManager.find(SaleReceiptRow.class, holdId).restored = true;
    }

    private StockRow stockRow(String screeningId, LockModeType lockMode) {
        StockRow row = entityManager.find(StockRow.class, screeningId, lockMode);
        if (row == null) {
            throw new IllegalStateException("회차 판매 재고가 초기화되지 않았습니다.");
        }
        return row;
    }

    public record Receipt(SaleTarget target, boolean restored) {}

    @Entity(name = "InventoryStock")
    @Table(name = "screening_stock")
    public static class StockRow {
        @Id
        @Column(name = "screening_id")
        private String screeningId;

        @Column(name = "total_quantity")
        private int totalQuantity;

        @Column(name = "sold_quantity")
        private int soldQuantity;

        @Version
        private long version;

        protected StockRow() {}

        private TicketStock toDomain() {
            return TicketStock.restore(screeningId,
                    new StockBalance(new TicketQuantity(totalQuantity), new TicketQuantity(soldQuantity)));
        }
    }

    @Entity(name = "InventorySaleReceipt")
    @Table(name = "screening_sale")
    public static class SaleReceiptRow {
        @Id
        @Column(name = "hold_id")
        private String holdId;

        @Column(name = "screening_id")
        private String screeningId;

        @Column(name = "reservation_id")
        private String reservationId;

        private int quantity;
        private boolean restored;

        protected SaleReceiptRow() {}

        private SaleReceiptRow(SaleTarget target) {
            holdId = target.holdId();
            screeningId = target.screeningId();
            reservationId = target.reservationId();
            quantity = target.quantity().value();
        }

        private Receipt toReceipt() {
            return new Receipt(new SaleTarget(holdId, screeningId, reservationId, new TicketQuantity(quantity)), restored);
        }
    }
}

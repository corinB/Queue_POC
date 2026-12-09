package com.example.ticketing.availability.inventory.application;

import com.example.ticketing.availability.inventory.domain.model.SaleResult;
import com.example.ticketing.availability.inventory.domain.vo.SaleTarget;
import com.example.ticketing.availability.inventory.infrastructure.JpaTicketStockStore;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TicketStockSales {
    private final JpaTicketStockStore store;

    public TicketStockSales(JpaTicketStockStore store) {
        this.store = store;
    }

    @Transactional(readOnly = true)
    public int unsold(String screeningId) {
        var balance = store.findStock(screeningId).balance();
        return balance.total().value() - balance.sold().value();
    }

    @Transactional
    public void sell(SaleTarget original, SaleTarget requested) {
        requireSameSale(original, requested);
        var stock = store.lockStock(original.screeningId());
        var existing = store.findReceipt(original.holdId());
        if (existing.isPresent()) {
            requireSameSale(existing.get().target(), original);
            return;
        }
        if (stock.confirmSale(original, requested) != SaleResult.SOLD) {
            throw new IllegalStateException("전량 판매를 확정할 수 없습니다.");
        }
        store.saveBalance(stock);
        store.addReceipt(original);
    }

    @Transactional
    public void restore(SaleTarget original, SaleTarget requested) {
        requireSameSale(original, requested);
        var stock = store.lockStock(original.screeningId());
        var existing = store.findReceipt(original.holdId())
                .orElseThrow(() -> new IllegalStateException("원래 판매를 찾을 수 없습니다."));
        requireSameSale(existing.target(), original);
        if (existing.restored()) {
            return;
        }
        if (stock.restoreSale(existing.target(), requested) != SaleResult.RESTORED) {
            throw new IllegalStateException("원래 판매의 전량을 복구할 수 없습니다.");
        }
        store.saveBalance(stock);
        store.markRestored(original.holdId());
    }

    private static void requireSameSale(SaleTarget original, SaleTarget requested) {
        if (!original.equals(requested)) {
            throw new IllegalStateException("원래 판매와 요청의 대상이 일치하지 않습니다.");
        }
    }
}

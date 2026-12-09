package com.example.ticketing.availability.reservation.application;

import com.example.ticketing.availability.inventory.application.StockInventory;
import com.example.ticketing.availability.inventory.application.TicketStockSales;
import com.example.ticketing.availability.inventory.domain.vo.SaleTarget;
import com.example.ticketing.availability.inventory.domain.vo.TicketQuantity;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Service
@RequiredArgsConstructor
@Slf4j
class CancellationStockRecovery {
    private final PurchaseRepository purchases;
    private final TicketStockSales sales;
    private final StockInventory inventory;

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    void afterCancellation(CheckoutFlow.SalesRestorationRequested event) {
        try {
            restore(event.reservationId());
        } catch (RuntimeException failure) {
            log.debug("Sale restoration {} remains pending", event.reservationId(), failure);
        }
    }

    void restore(String id) {
        SaleTarget target = purchases.update(id, purchase -> {
            if (!purchase.work().restorationPending()) {
                return null;
            }
            var reservation = purchase.reservation();
            var cancellation = reservation.ticketsCancelled().orElseThrow();
            var confirmedSale = new SaleTarget(cancellation.holdId(), cancellation.screeningId(), id,
                    new TicketQuantity(cancellation.quantity()));
            if (reservation.saleToRestore().isPresent()) {
                sales.restore(confirmedSale, confirmedSale);
                if (!reservation.confirmSaleRestored(cancellation)) {
                    throw new IllegalStateException("판매 복구 근거가 취소 내용과 일치하지 않습니다");
                }
            }
            return confirmedSale;
        });
        if (target != null) {
            if (!inventory.reflectRestoration(target)) {
                throw new IllegalStateException("Redis 재고에 판매 복구를 반영할 수 없습니다");
            }
            purchases.update(id, purchase -> {
                purchase.work(purchase.work().restorationPending(false));
                return null;
            });
        }
    }
}

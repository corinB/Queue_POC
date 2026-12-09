package com.example.ticketing.availability.schedule.presentation;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Clock;
import java.time.Instant;

import com.example.ticketing.availability.inventory.application.StockInventory;
import com.example.ticketing.availability.inventory.application.TicketStockSales;
import com.example.ticketing.availability.reservation.application.PurchaseRepository;
import com.example.ticketing.availability.schedule.application.ScreeningRegistrationStore;
import com.example.ticketing.availability.schedule.application.ScreeningRuntime;
import com.example.ticketing.availability.schedule.domain.model.Screening;
import com.example.ticketing.availability.schedule.domain.repository.ScreeningRepository;
import com.example.ticketing.availability.schedule.domain.vo.ScreeningId;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class ScreeningController {
    private final ScreeningRepository screenings;
    private final ScreeningRegistrationStore opening;
    private final ScreeningRuntime runtime;
    private final Clock clock;
    private final StockInventory inventory;
    private final TicketStockSales sales;
    private final PurchaseRepository purchases;

    public ScreeningController(ScreeningRepository screenings, ScreeningRegistrationStore opening,
                               ScreeningRuntime runtime, Clock clock, StockInventory inventory, TicketStockSales sales,
                               PurchaseRepository purchases) {
        this.screenings = screenings;
        this.opening = opening;
        this.runtime = runtime;
        this.clock = clock;
        this.inventory = inventory;
        this.sales = sales;
        this.purchases = purchases;
    }

    @GetMapping("/api/v1/screenings/{screeningId}")
    public ScreeningView get(@PathVariable String screeningId) {
        try {
            return view(find(screeningId));
        } catch (DataAccessException unavailable) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "SCREENING_UNAVAILABLE", unavailable);
        }
    }

    @GetMapping("/ops/v1/screenings/{screeningId}")
    public OpsScreeningView ops(@PathVariable String screeningId, HttpServletRequest request) {
        if (!isLocal(request.getRemoteAddr())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "FORBIDDEN");
        }
        try {
            Screening screening = find(screeningId);
            ScreeningView view = view(screening);
            int total = screening.totalAllocation().value();
            var balance = view.ready() ? inventory.balance(screeningId) : null;
            String scheduleCheck = opening.hasScheduleConflict(screeningId) ? "CONFLICT"
                    : view.ready() ? "MATCHED" : "INCOMPLETE";
            int paying = runtime.payingCount(screeningId);
            return new OpsScreeningView(view, total, total - sales.unsold(screeningId),
                    balance == null ? 0 : balance.available().value(), balance == null ? 0 : balance.held().value(),
                    purchases.pendingRedisReturns(screeningId), opening.capacity(screeningId), paying, 0, paying,
                    scheduleCheck);
        } catch (DataAccessException unavailable) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "SCREENING_UNAVAILABLE", unavailable);
        }
    }

    private Screening find(String screeningId) {
        return screenings.find(new ScreeningId(screeningId))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "SCREENING_NOT_FOUND"));
    }

    private ScreeningView view(Screening screening) {
        String id = screening.id().value();
        Instant now = clock.instant();
        boolean ready = opening.wasOpened(id) && runtime.ready(id);
        return new ScreeningView(id, screening.times().opensAt(), screening.times().closesAt(),
                screening.times().startsAt(), ready, ready && screening.acceptsEntryAt(now), now);
    }

    private static boolean isLocal(String remoteAddress) {
        try {
            return InetAddress.getByName(remoteAddress).isLoopbackAddress();
        } catch (UnknownHostException invalid) {
            return false;
        }
    }

    public record OpsScreeningView(ScreeningView screening, int totalQuantity, int soldQuantity,
                                   int availableQuantity, int heldQuantity, int expectedReturnQuantity,
                                   int capacity, int payingCount, int preparingCount, int admittedCount,
                                   String scheduleCheck) {
    }

    public record ScreeningView(String screeningId, Instant opensAt, Instant closesAt, Instant startsAt,
                                boolean ready, boolean acceptingEntries, Instant observedAt) {
    }
}

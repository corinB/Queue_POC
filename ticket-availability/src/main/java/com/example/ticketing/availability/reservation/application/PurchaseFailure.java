package com.example.ticketing.availability.reservation.application;

public final class PurchaseFailure extends RuntimeException {
    private final int status;
    private final String code;

    private PurchaseFailure(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public static PurchaseFailure missing() {
        return new PurchaseFailure(404, "NOT_FOUND", "해당 예매 또는 거래를 찾을 수 없습니다");
    }

    public static PurchaseFailure invalid(String message) {
        return new PurchaseFailure(400, "INVALID_REQUEST", message);
    }

    public static PurchaseFailure forbidden() {
        return new PurchaseFailure(403, "FORBIDDEN", "예매의 구매자를 확인할 수 없습니다");
    }

    public static PurchaseFailure conflict(String code, String message) {
        return new PurchaseFailure(409, code, message);
    }

    public static PurchaseFailure unavailable() {
        return new PurchaseFailure(503, "UNAVAILABLE", "처리 결과를 확인 중입니다. 원래 요청으로 다시 확인해 주세요");
    }

    public int status() { return status; }

    public String code() { return code; }
}

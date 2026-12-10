package delivery.commerce;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** In-process PSP. A lost reply occurs after the effect and can be reconciled by replay. */
public final class SimulatedPayments implements PaymentGateway {
    public enum Reply { ACCEPT, DECLINE, LOSE_AFTER_ACCEPT }
    private record Charge(Commerce.Market market, Commerce.Method method, long amount) {}
    private record Refund(String order, String operation) {}
    private record Receipt<T>(T request, Outcome outcome) {
        Outcome replay(T repeated) {
            if (!request.equals(repeated)) throw new IllegalArgumentException("PSP key reused with different terms");
            return outcome;
        }
    }

    private final Map<String, Receipt<Charge>> charges = new HashMap<>();
    private final Map<Refund, Receipt<Long>> refunds = new HashMap<>();
    private final Map<String, Long> credited = new HashMap<>();
    private Reply nextCharge = Reply.ACCEPT;
    private Reply nextRefund = Reply.ACCEPT;

    public synchronized void nextCharge(Reply reply) { nextCharge = Objects.requireNonNull(reply); }
    public synchronized void nextRefund(Reply reply) { nextRefund = Objects.requireNonNull(reply); }

    @Override
    public synchronized Outcome charge(String orderId, Commerce.Market market, Commerce.Method method, long amount) {
        var request = new Charge(market, method, amount);
        if (charges.containsKey(orderId)) return charges.get(orderId).replay(request);
        if (amount <= 0 || method == Commerce.Method.CASH) throw new IllegalArgumentException("Invalid online charge");
        var reply = nextCharge;
        nextCharge = Reply.ACCEPT;
        var result = reply == Reply.DECLINE ? Outcome.DECLINED : Outcome.ACCEPTED;
        charges.put(orderId, new Receipt<>(request, result));
        return reply == Reply.LOSE_AFTER_ACCEPT ? Outcome.UNKNOWN : result;
    }

    @Override
    public synchronized Outcome refund(String orderId, String operationId, long amount) {
        var key = new Refund(orderId, operationId);
        if (refunds.containsKey(key)) return refunds.get(key).replay(amount);
        var charge = charges.get(orderId);
        if (amount <= 0 || charge == null || charge.outcome != Outcome.ACCEPTED
                || amount > charge.request.amount - credited.getOrDefault(orderId, 0L)) {
            throw new IllegalArgumentException("Refund exceeds captured balance");
        }
        var reply = nextRefund;
        nextRefund = Reply.ACCEPT;
        var result = reply == Reply.DECLINE ? Outcome.DECLINED : Outcome.ACCEPTED;
        refunds.put(key, new Receipt<>(amount, result));
        if (result == Outcome.ACCEPTED) credited.merge(orderId, amount, Math::addExact);
        return reply == Reply.LOSE_AFTER_ACCEPT ? Outcome.UNKNOWN : result;
    }

    public synchronized long charged(String orderId) {
        var charge = charges.get(orderId);
        return charge != null && charge.outcome == Outcome.ACCEPTED ? charge.request.amount : 0;
    }

    public synchronized long refunded(String orderId) { return credited.getOrDefault(orderId, 0L); }
}

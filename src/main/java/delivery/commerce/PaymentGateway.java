package delivery.commerce;

/** Adapter contract. A retry with the same operation key must return its recorded result. */
public interface PaymentGateway {
    enum Outcome { ACCEPTED, DECLINED, UNKNOWN }

    Outcome charge(String orderId, Commerce.Market market, Commerce.Method method, long amount);

    Outcome refund(String orderId, String operationId, long amount);
}

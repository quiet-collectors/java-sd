package delivery.commerce;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static delivery.commerce.Commerce.*;
import static org.junit.jupiter.api.Assertions.*;

class CommerceTest {
    private final SimulatedPayments psp = new SimulatedPayments();
    private final Clock clock = Clock.fixed(Instant.parse("2025-04-12T12:00:00Z"), ZoneOffset.UTC);
    private final Commerce shop = new Commerce(psp, clock);
    private static final List<Item> BASKET = List.of(new Item("rice", 10000, 2), new Item("fruit", 2500, 2));
    private static final Map<String, Integer> ALL = Map.of("rice", 2, "fruit", 2);
    private static final Map<String, Integer> SOME = Map.of("rice", 1, "fruit", 2);

    private Checkout basket(String buyer, String promo, boolean partial) {
        return new Checkout(buyer, "restaurant", Market.RU, Method.CARD, BASKET, 1500, 500, promo, partial);
    }

    private Order handOver(String id) {
        shop.startCooking(id, "cook");
        shop.ready(id, "ready");
        shop.pickUp(id, "pickup", "courier");
        return shop.deliver(id, "delivered");
    }

    @Test
    void percentagePartialOrderRepricesRefundsTipsPaysPartnersAndAccruesOnce() {
        shop.refer("buyer", "friend");
        shop.registerPromotion(new Promotion("TEN", Market.RU, Discount.PERCENT, 1000, 1, "buyer"));
        var order = shop.checkout("one", basket("buyer", "TEN", true));
        assertEquals(24500, order.paid());
        var id = order.id();
        var confirmed = shop.confirm(id, "confirm", SOME);
        assertEquals(Map.of("rice", 1, "fruit", 2), confirmed.quantities());
        assertEquals(1500, confirmed.discount());
        assertEquals(15500, confirmed.total());
        assertEquals(9000, psp.refunded(id));
        var delivered = handOver(id);
        assertEquals("courier", delivered.courier());
        assertEquals(15500, delivered.paid() - delivered.refunded());
        assertEquals(1, shop.points("buyer"));
        assertEquals(50, shop.points("friend"));
        assertEquals(delivered, shop.deliver(id, "delivered"));
        var settlement = shop.payout(id, "batch-1").settlement();
        assertEquals(15000, settlement.restaurant());
        assertEquals(2000, settlement.courierTransfer());
        assertTrue(settlement.paidOut());
        assertEquals(delivered.total(), settlement.restaurant() + settlement.courierTransfer() - settlement.platformSubsidy());
        assertEquals(settlement, shop.payout(id, "batch-1").settlement());
        assertThrows(IllegalStateException.class, () -> shop.payout(id, "batch-2"));
        var history = shop.get(id).history();
        assertEquals(List.of(Status.PAYMENT_PENDING, Status.PLACED, Status.CONFIRMED, Status.COOKING,
                Status.READY, Status.IN_TRANSIT, Status.DELIVERED, Status.DELIVERED),
                history.stream().map(Event::status).toList());
        for (int i = 0; i < history.size(); i++) {
            assertEquals(i + 1L, history.get(i).version());
            assertEquals(clock.instant(), history.get(i).time());
        }
        var refunded = shop.refundDelivered(id, "complaint", "damaged");
        assertEquals(Status.REFUNDED, refunded.status());
        assertEquals(order.paid(), psp.refunded(id));
        assertEquals(0, shop.points("buyer"));
        assertEquals(0, shop.points("friend"));
        assertEquals(settlement, refunded.settlement());
        assertEquals(refunded, shop.refundDelivered(id, "complaint", "damaged"));
    }

    @Test
    void previewShowsFinalPriceWithoutReservingTheLastCoupon() {
        shop.registerPromotion(new Promotion("LAST", Market.RU, Discount.PERCENT, 1250, 1, null));
        var first = basket("a", "LAST", true);
        var second = basket("b", "LAST", true);
        var quote = shop.preview(first);
        assertEquals(new Total(25000, 3125, 23875), quote);
        assertEquals(quote, shop.preview(second));
        var charged = shop.checkout("pay", second);
        assertEquals(quote.total(), charged.total());
        assertEquals(quote.discount(), charged.discount());
        assertThrows(IllegalStateException.class, () -> shop.checkout("pay", first));
        assertTrue(shop.findCheckout("a", "pay").isEmpty());
    }

    @Test
    void checkoutLookupDistinguishesValidationFailureFromRecordedUncertainPayment() {
        var invalid = basket("a", "unknown", false);
        assertThrows(IllegalArgumentException.class, () -> shop.checkout("key", invalid));
        assertTrue(shop.findCheckout("a", "key").isEmpty());
        psp.nextCharge(SimulatedPayments.Reply.LOSE_AFTER_ACCEPT);
        var request = basket("a", null, false);
        var pending = shop.checkout("key", request);
        assertEquals(pending, shop.findCheckout("a", "key").orElseThrow());
        assertTrue(shop.findCheckout("b", "key").isEmpty());
        var placed = shop.checkout("key", request);
        assertEquals(placed, shop.findCheckout("a", "key").orElseThrow());
    }

    @Test
    void freeDeliveryOfFullyDiscountedGoodsPreservesReferralUntilFirstPaidHandover() {
        shop.refer("a", "friend");
        shop.registerPromotion(new Promotion("GIFT", Market.RU, Discount.PERCENT, 10000, 1, "a"));
        var free = shop.checkout("gift", new Checkout("a", "r", Market.RU, Method.CARD, BASKET, 0, 0, "GIFT", false));
        assertEquals(0, free.paid());
        shop.confirm(free.id(), "confirm", ALL);
        handOver(free.id());
        assertEquals(0, shop.points("friend"));
        var firstPaid = shop.checkout("sale-1", basket("a", null, false));
        shop.confirm(firstPaid.id(), "confirm", ALL);
        handOver(firstPaid.id());
        assertEquals(50, shop.points("friend"));
        shop.refundDelivered(firstPaid.id(), "refund", "quality");
        assertEquals(0, shop.points("friend"));
        var nextPaid = shop.checkout("sale-2", basket("a", null, false));
        shop.confirm(nextPaid.id(), "confirm", ALL);
        handOver(nextPaid.id());
        assertEquals(0, shop.points("friend"));
    }

    @Test
    void unknownChargeKeepsPromotionReservedAndRetryReconcilesSameDebit() {
        shop.registerPromotion(new Promotion("RATE", Market.RU, Discount.FIXED, 3000, 1, null));
        var request = basket("a", "RATE", true);
        psp.nextCharge(SimulatedPayments.Reply.LOSE_AFTER_ACCEPT);
        var uncertain = shop.checkout("pay", request);
        assertEquals(Status.PAYMENT_PENDING, uncertain.status());
        assertEquals(0, uncertain.paid());
        assertEquals(24000, psp.charged(uncertain.id()));
        assertThrows(IllegalStateException.class, () -> shop.confirm(uncertain.id(), "restaurant", ALL));
        assertThrows(IllegalStateException.class, () -> shop.checkout("pay", basket("b", "RATE", true)));
        assertThrows(IllegalArgumentException.class, () -> shop.checkout("pay", basket("a", null, true)));
        var recovered = shop.checkout("pay", request);
        assertEquals(uncertain.id(), recovered.id());
        assertEquals(Status.PLACED, recovered.status());
        assertEquals(24000, recovered.paid());
        assertEquals(recovered, shop.checkout("pay", request));
        assertEquals(24000, psp.charged(recovered.id()));
    }

    @Test
    void declineReleasesScarcePromotionAndDoesNotReviveAReplayedOrder() {
        shop.registerPromotion(new Promotion("ONLY", Market.RU, Discount.FREE_DELIVERY, 0, 1, null));
        var request = basket("x", "ONLY", false);
        psp.nextCharge(SimulatedPayments.Reply.DECLINE);
        var failed = shop.checkout("old", request);
        assertEquals(Status.PAYMENT_DECLINED, failed.status());
        assertEquals(0, psp.charged(failed.id()));
        var accepted = shop.checkout("new", request);
        assertEquals(Status.PLACED, accepted.status());
        assertEquals(25500, accepted.total());
        assertEquals(failed, shop.checkout("old", request));
        assertThrows(IllegalStateException.class, () -> shop.checkout("third", request));
    }

    @Test
    void lostPartialRefundBlocksConflictingChangesUntilResolution() {
        String id = shop.checkout("key", basket("a", null, true)).id();
        psp.nextRefund(SimulatedPayments.Reply.LOSE_AFTER_ACCEPT);
        assertThrows(PaymentUncertainException.class, () -> shop.confirm(id, "stock", SOME));
        assertEquals(10000, psp.refunded(id));
        assertEquals("stock", shop.get(id).pendingCommand());
        assertEquals(Status.PLACED, shop.get(id).status());
        assertThrows(IllegalStateException.class, () -> shop.cancel(id, "cancel", Actor.SUPPORT));
        assertThrows(IllegalArgumentException.class, () -> shop.confirm(id, "stock", ALL));
        var confirmed = shop.confirm(id, "stock", SOME);
        assertNull(confirmed.pendingCommand());
        assertEquals(17000, confirmed.total());
        assertEquals(10000, confirmed.refunded());
        assertEquals(confirmed, shop.confirm(id, "stock", SOME));
        var cancelled = shop.cancel(id, "cancel", Actor.CUSTOMER);
        assertEquals(Status.CANCELLED, cancelled.status());
        assertEquals(27000, psp.refunded(id));
    }

    @Test
    void declinedRefundAllowsAnExplicitNewAttemptAndFencesRejectedKey() {
        String id = shop.checkout("key", basket("a", null, true)).id();
        psp.nextRefund(SimulatedPayments.Reply.DECLINE);
        assertThrows(IllegalStateException.class, () -> shop.confirm(id, "stock", SOME));
        assertEquals(0, psp.refunded(id));
        assertEquals(Status.PLACED, shop.get(id).status());
        assertThrows(IllegalStateException.class, () -> shop.confirm(id, "stock", SOME));
        assertThrows(IllegalArgumentException.class, () -> shop.cancel(id, "stock", Actor.SUPPORT));
        assertEquals(Status.CANCELLED, shop.cancel(id, "support", Actor.SUPPORT).status());
        assertEquals(27000, psp.refunded(id));
    }

    @Test
    void noPartialConsentOrEmptyBasketCancelsAndRestoresPromotionCapacity() {
        shop.registerPromotion(new Promotion("FIX", Market.RU, Discount.FIXED, 99999, 1, null));
        var first = shop.checkout("one", basket("a", "FIX", false));
        assertEquals(2000, first.total());
        var cancelled = shop.confirm(first.id(), "stock", SOME);
        assertEquals(Status.CANCELLED, cancelled.status());
        assertEquals(2000, psp.refunded(first.id()));
        var second = shop.checkout("two", basket("b", "FIX", true));
        assertEquals(Status.CANCELLED, shop.confirm(second.id(), "stock", Map.of()).status());
    }

    @Test
    void validatesQuantityAndActorAtEachTransitionAndRejectsConflictingReplay() {
        String id = shop.checkout("key", basket("a", null, true)).id();
        assertThrows(IllegalArgumentException.class, () -> shop.confirm(id, "confirm", Map.of("other", 1)));
        assertThrows(IllegalArgumentException.class, () -> shop.confirm(id, "confirm", Map.of("rice", 3)));
        assertThrows(IllegalStateException.class, () -> shop.pickUp(id, "pickup", "courier"));
        shop.confirm(id, "confirm", ALL);
        shop.startCooking(id, "cook");
        assertThrows(IllegalStateException.class, () -> shop.cancel(id, "self", Actor.CUSTOMER));
        shop.ready(id, "ready");
        shop.pickUp(id, "pickup", "courier");
        assertThrows(IllegalArgumentException.class, () -> shop.pickUp(id, "pickup", "impostor"));
        assertThrows(IllegalStateException.class, () -> shop.cancel(id, "restaurant", Actor.RESTAURANT));
        var lost = shop.cancel(id, "stop", Actor.SUPPORT);
        assertEquals(Status.CANCELLED, lost.status());
        assertEquals(lost.paid(), lost.refunded());
        assertThrows(IllegalStateException.class, () -> shop.deliver(id, "complete"));
    }

    @ParameterizedTest
    @CsvSource({"RU,CARD,RUB","KZ,GOOGLE_PAY,KZT","UAE,APPLE_PAY,AED","TZ,MPESA,TZS","LAMBARI,MPESA,LMB","RU,SBP,RUB"})
    void routesDigitalPaymentInOrderCurrency(Market market, Method method, String currency) {
        var request = new Checkout("a", "r", market, method, BASKET, 17, 1, null, false);
        var order = shop.checkout("international", request);
        assertEquals(currency, order.currency());
        assertEquals(25018, psp.charged(order.id()));
    }

    @Test
    void cashIsCollectedAtHandoverAndOffsetsCourierSettlement() {
        var cash = new Checkout("a", "r", Market.TZ, Method.CASH, BASKET, 1500, 500, null, true);
        var first = shop.checkout("one", cash);
        assertEquals(0, first.paid());
        assertEquals(0, shop.cancel(first.id(), "cancel", Actor.CUSTOMER).refunded());
        var order = shop.checkout("two", cash);
        shop.confirm(order.id(), "stock", SOME);
        var delivered = handOver(order.id());
        assertEquals(17000, delivered.paid());
        assertEquals(0, psp.charged(order.id()));
        var settlement = shop.payout(order.id(), "payout").settlement();
        assertEquals(17000, settlement.cashHeldByCourier());
        assertEquals(-15000, settlement.courierTransfer());
        assertEquals(15000, settlement.restaurant());
        var refund = shop.refundDelivered(order.id(), "cash-voucher", "support reimbursement handed over");
        assertEquals(17000, refund.refunded());
        assertEquals(0, psp.refunded(order.id()));
    }

    @Test
    void rejectsInvalidMarketSpoofedPersonalOfferReferralCycleAndMoneyOverflow() {
        assertThrows(IllegalArgumentException.class,
                () -> new Checkout("a", "r", Market.UAE, Method.MPESA, BASKET, 0, 0, null, false));
        shop.registerPromotion(new Promotion("ML", Market.RU, Discount.PERCENT, 3333, 2, "a"));
        assertThrows(IllegalArgumentException.class, () -> shop.checkout("x", basket("b", "ML", true)));
        shop.refer("a", "b");
        assertThrows(IllegalArgumentException.class, () -> shop.refer("b", "a"));
        assertThrows(IllegalArgumentException.class, () -> shop.refer("c", "c"));
        var excessive = new Checkout("a", "r", Market.RU, Method.CARD, List.of(new Item("x", Long.MAX_VALUE, 1)),
                1, 0, "ML", false);
        assertThrows(ArithmeticException.class, () -> shop.checkout("x", excessive));
        var order = shop.checkout("x", basket("a", "ML", true));
        assertEquals(8332, order.discount());
    }

    @Test
    void racingRetriesShareOneOrderAndOneCharge() throws Exception {
        var request = basket("buyer", null, false);
        var start = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(4);
        try {
            List<Future<Order>> attempts = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                attempts.add(executor.submit(() -> {
                    if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
                    return shop.checkout("mobile-retry", request);
                }));
            }
            start.countDown();
            var order = attempts.get(0).get(5, TimeUnit.SECONDS);
            for (var attempt : attempts) assertEquals(order, attempt.get(5, TimeUnit.SECONDS));
            assertEquals(2, order.history().size());
            assertEquals(27000, psp.charged(order.id()));
        } finally {
            executor.shutdownNow();
        }
    }
}

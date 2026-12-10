package delivery.app;

import delivery.catalog.Catalog;
import delivery.catalog.Catalog.Dish;
import delivery.catalog.Catalog.Selection;
import delivery.commerce.Commerce;
import delivery.commerce.Commerce.Market;
import delivery.commerce.Commerce.Method;
import delivery.commerce.Commerce.Status;
import delivery.commerce.SimulatedPayments;
import delivery.dispatch.DispatchService;
import delivery.dispatch.DispatchService.Condition;
import delivery.dispatch.DispatchService.Courier;
import delivery.dispatch.DispatchService.Point;
import delivery.dispatch.DispatchService.Transport;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DeliveryPlatformTest {
    private static final Point KITCHEN = new Point(-6.8, 39.28);
    private static final Point DESTINATION = new Point(-6.81, 39.29);
    private static final class ManualClock extends Clock {
        Instant now = Instant.parse("2026-01-10T09:30:00Z");
        public Instant instant() { return now; }
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        void advance(Duration duration) { now = now.plus(duration); }
    }
    private final ManualClock clock = new ManualClock();
    private final Catalog catalog = new Catalog();
    private final DispatchService dispatch = new DispatchService(clock);
    private final SimulatedPayments psp = new SimulatedPayments();
    private final Commerce shop = new Commerce(psp, clock);
    private final DeliveryPlatform platform = new DeliveryPlatform(catalog, shop, dispatch, clock);

    @BeforeEach
    void configure() {
        catalog.register(new Catalog.Restaurant("kitchen", "Dar", Market.TZ, "Swahili", 4.8, 22, 60));
        publish("soup", 50_000, true, 1);
        publish("side", 10_000, true, 1);
        platform.updateArea("kitchen", KITCHEN, 20_000, 15, 10);
        dispatch.register(new Courier("rider", "Dar", Transport.MOTORBIKE, 4.8, 1));
        dispatch.locate("rider", KITCHEN, clock.instant());
    }

    private void publish(String id, long price, boolean available, long version) {
        catalog.publish("kitchen", new Dish(id, id, "Dish", "/photo", Set.of(), price, available, version));
    }

    private DeliveryPlatform.Proposal proposal(boolean allowPartial) {
        var cart = List.of(new Selection("soup", 2, 50_000), new Selection("side", 1, 10_000));
        return platform.propose(new DeliveryPlatform.Basket("buyer", "kitchen", cart,
                Method.MPESA, 1_000, null, allowPartial, DESTINATION));
    }

    @Test
    void fromMenuToSettledDeliveryWithOneAuthorizedRiderAndConsistentBalances() {
        var proposal = proposal(false);
        assertEquals(30_000, proposal.deliveryFee());
        platform.updateArea("kitchen", KITCHEN, 20_000, 80, 10);
        assertEquals(40_000, proposal(false).deliveryFee());
        var created = platform.checkout("buyer", "mobile-key", proposal.id());
        assertEquals(141_000, created.paid());
        assertEquals(proposal.breakdown().total(), created.paid());
        var id = created.id();
        assertThrows(IllegalStateException.class, () -> platform.match(id, Condition.NORMAL));
        shop.confirm(id, "confirmed", created.quantities());
        var offer = platform.match(id, Condition.NORMAL).orElseThrow();
        assertTrue(dispatch.accept(offer.id(), "rider"));
        assertThrows(IllegalStateException.class, () -> platform.pickUp(id, "rider"));
        shop.startCooking(id, "cook");
        shop.ready(id, "ready");
        assertThrows(IllegalStateException.class, () -> platform.pickUp(id, "other-rider"));
        assertEquals(Status.READY, shop.get(id).status());
        platform.pickUp(id, "rider");
        assertThrows(IllegalStateException.class, () -> platform.deliver(id, "other-rider"));
        assertTrue(dispatch.track(id, "buyer").isPresent());
        assertTrue(dispatch.track(id, "another-buyer").isEmpty());
        var delivered = platform.deliver(id, "rider");
        assertEquals(delivered, platform.deliver(id, "rider"));
        var settled = shop.payout(id, "pay-partners").settlement();
        assertEquals(110_000, settled.restaurant());
        assertEquals(31_000, settled.courierEarnings());
        assertEquals(created.paid(), settled.restaurant() + settled.courierEarnings());
        assertTrue(dispatch.track(id, "buyer").isEmpty());
        assertEquals(Status.DELIVERED, platform.pickUp(id, "rider").status());
        shop.refundDelivered(id, "goodwill", "Damaged package");
        assertEquals(Status.REFUNDED, platform.deliver(id, "rider").status());
        assertTrue(dispatch.track(id, "buyer").isEmpty());
    }

    @Test
    void aLostPaymentReplyCanBeRecoveredAfterMenuChangeAndQuoteExpiration() {
        var offer = proposal(false);
        psp.nextCharge(SimulatedPayments.Reply.LOSE_AFTER_ACCEPT);
        var pending = platform.checkout("buyer", "key", offer.id());
        assertEquals(Status.PAYMENT_PENDING, pending.status());
        assertEquals(141_000, psp.charged(pending.id()));
        publish("soup", 60_000, false, 2);
        clock.advance(Duration.ofMinutes(3));
        var placed = platform.checkout("buyer", "key", offer.id());
        assertEquals(pending.id(), placed.id());
        assertEquals(Status.PLACED, placed.status());
        assertEquals(141_000, placed.paid());
        assertThrows(IllegalStateException.class, () -> platform.checkout("buyer", "new-key", offer.id()));
        assertEquals(Status.CANCELLED, shop.confirm(placed.id(), "stock", Map.of("side", 1)).status());
        assertEquals(141_000, psp.refunded(placed.id()));
    }

    @Test
    void checksOwnerCurrentPricesAndExpiryBeforeAnyPayment() {
        var offer = proposal(false);
        assertThrows(IllegalArgumentException.class, () -> platform.checkout("stranger", "key", offer.id()));
        publish("side", 17_000, true, 2);
        assertThrows(IllegalStateException.class, () -> platform.checkout("buyer", "key", offer.id()));
        publish("side", 10_000, true, 3);
        clock.advance(Duration.ofMinutes(2));
        assertThrows(IllegalStateException.class, () -> platform.checkout("buyer", "key", offer.id()));
    }

    @Test
    void partialOrderNeverAddsAPreviouslyOmittedDishBackAfterItReturns() {
        publish("side", 10_000, false, 2);
        var offer = proposal(true);
        assertEquals(List.of("side"), offer.menu().omitted());
        publish("side", 10_000, true, 3);
        var order = platform.checkout("buyer", "key", offer.id());
        assertEquals(Map.of("soup", 2), order.quantities());
        assertEquals(131_000, order.paid());
        var partial = shop.confirm(order.id(), "partial", Map.of("soup", 1));
        assertEquals(50_000, partial.refunded());
        assertEquals(81_000, partial.total());
    }

    @Test
    void changedAllergensRequireConsentEvenWhenThePriceStaysTheSame() {
        var offer = proposal(true);
        catalog.publish("kitchen", new Dish("soup", "soup", "Dish", "/photo", Set.of("peanuts"), 50_000, true, 2));
        assertThrows(IllegalStateException.class, () -> platform.checkout("buyer", "key", offer.id()));
        assertTrue(shop.findCheckout("buyer", "key").isEmpty());
        var accepted = proposal(true);
        assertEquals(Status.PLACED, platform.checkout("buyer", "key", accepted.id()).status());
    }

    @Test
    void aPrePaymentValidationFailureDoesNotAuthorizeFutureUseOfAnExpiredQuote() {
        shop.registerPromotion(new Commerce.Promotion("LATER", Market.TZ, Commerce.Discount.FIXED, 1_000, 1, null));
        var basket = new DeliveryPlatform.Basket("buyer", "kitchen", List.of(new Selection("soup", 1, 50_000)),
                Method.MPESA, 0, "LATER", false, DESTINATION);
        var offer = platform.propose(basket);
        var winner = platform.propose(new DeliveryPlatform.Basket("another", "kitchen", basket.items(),
                Method.MPESA, 0, "LATER", false, DESTINATION));
        var competingOrder = platform.checkout("another", "key", winner.id());
        assertThrows(IllegalStateException.class, () -> platform.checkout("buyer", "key", offer.id()));
        platform.cancel(competingOrder.id(), "cancel", Commerce.Actor.CUSTOMER);
        clock.advance(Duration.ofMinutes(3));
        assertThrows(IllegalStateException.class, () -> platform.checkout("buyer", "key", offer.id()));
        assertTrue(shop.findCheckout("buyer", "key").isEmpty());
        assertEquals(79_000, platform.checkout("buyer", "key", platform.propose(basket).id()).paid());
    }

    @Test
    void pendingRefundAtKitchenCannotLeaveDispatchThinkingThePackageWasCollected() {
        var order = platform.checkout("buyer", "order", proposal(false).id());
        String id = order.id();
        shop.confirm(id, "confirm", order.quantities());
        var offer = platform.match(id, Condition.NORMAL).orElseThrow();
        assertTrue(dispatch.accept(offer.id(), "rider"));
        shop.startCooking(id, "cook");
        shop.ready(id, "ready");
        psp.nextRefund(SimulatedPayments.Reply.LOSE_AFTER_ACCEPT);
        assertThrows(Commerce.PaymentUncertainException.class, () -> platform.cancel(id, "stop", Commerce.Actor.SUPPORT));
        assertThrows(IllegalStateException.class, () -> platform.pickUp(id, "rider"));
        assertNull(shop.get(id).courier());
        assertTrue(dispatch.release(id, "rider"));
        assertEquals(Status.CANCELLED, platform.cancel(id, "stop", Commerce.Actor.SUPPORT).status());
        assertEquals(order.total(), psp.refunded(id));
    }

    @Test
    void supportCancellationInTransitReturnsMoneyClosesMapAndReleasesOnlySlot() {
        var order = platform.checkout("buyer", "key", proposal(false).id());
        String id = order.id();
        shop.confirm(id, "confirm", order.quantities());
        var offer = platform.match(id, Condition.NORMAL).orElseThrow();
        assertTrue(dispatch.accept(offer.id(), "rider"));
        shop.startCooking(id, "cook");
        shop.ready(id, "ready");
        platform.pickUp(id, "rider");
        assertThrows(IllegalStateException.class, () -> platform.cancel(id, "cancel", Commerce.Actor.CUSTOMER));
        psp.nextRefund(SimulatedPayments.Reply.LOSE_AFTER_ACCEPT);
        assertThrows(Commerce.PaymentUncertainException.class, () -> platform.cancel(id, "support", Commerce.Actor.SUPPORT));
        assertTrue(dispatch.track(id, "buyer").isPresent());
        assertEquals(Status.CANCELLED, platform.cancel(id, "support", Commerce.Actor.SUPPORT).status());
        assertEquals(order.total(), psp.refunded(id));
        assertTrue(dispatch.track(id, "buyer").isEmpty());
        var next = platform.checkout("buyer", "second", proposal(false).id());
        shop.confirm(next.id(), "confirm", next.quantities());
        assertEquals("rider", platform.match(next.id(), Condition.NORMAL).orElseThrow().courierId());
    }
}

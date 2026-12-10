package delivery.dispatch;

import static delivery.dispatch.DispatchService.Condition.*;
import static delivery.dispatch.DispatchService.Transport.*;
import static org.junit.jupiter.api.Assertions.*;

import delivery.dispatch.DispatchService.Condition;
import delivery.dispatch.DispatchService.Courier;
import delivery.dispatch.DispatchService.Job;
import delivery.dispatch.DispatchService.Offer;
import delivery.dispatch.DispatchService.Point;
import delivery.dispatch.DispatchService.Track;
import delivery.dispatch.DispatchService.Transport;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class DispatchServiceTest {
    private static final Point KITCHEN = new Point(-6.81, 39.28);
    private static final Point HOME = new Point(-6.82, 39.29);
    private static final String CITY = "dar";
    private final TestClock clock = new TestClock();
    private final DispatchService dispatch = new DispatchService(clock);

    @Test
    void hotWeatherRequiresCoolingAndOnlyFreshNearbyLocalCouriersQualify() {
        driver("bike", MOTORBIKE, 5, 3, KITCHEN);
        driver("ordinary-car", CAR, 5, 2, KITCHEN);
        driver("remote", AC_CAR, 5, 2, new Point(-7.81, 39.28));
        dispatch.register(new Courier("wrong-city", "dubai", AC_CAR, 5, 3));
        dispatch.locate("wrong-city", KITCHEN, clock.instant());
        dispatch.register(new Courier("offline", CITY, AC_CAR, 5, 3));
        dispatch.locate("offline", KITCHEN, clock.instant().minus(DispatchService.POSITION_TTL));
        Job hot = job("hot", EXTREME_HEAT, KITCHEN, HOME);
        assertTrue(dispatch.offer(hot).isEmpty());
        driver("cooled", AC_CAR, 4, 2, new Point(-6.814, 39.28));
        assertEquals("cooled", dispatch.offer(hot).orElseThrow().courierId());
    }

    @Test
    void weatherUpdateRevokesOldInvitationAndRouteCanReopen() {
        driver("motorbike", MOTORBIKE, 5, 2, KITCHEN);
        driver("car", CAR, 4, 3, KITCHEN);
        Offer dry = offer("storm");
        assertEquals("motorbike", dry.courierId());
        assertTrue(dispatch.offer(job("storm", SANDSTORM, KITCHEN, HOME)).isEmpty());
        assertFalse(dispatch.accept(dry.id(), "motorbike"));
        Offer rain = dispatch.offer(job("storm", HEAVY_RAIN, KITCHEN, HOME)).orElseThrow();
        assertEquals("car", rain.courierId());
        assertTrue(dispatch.accept(rain.id(), "car"));
    }

    @Test
    void travelTimeRatingAndLoadInfluenceRank() {
        driver("pedestrian", FOOT, 5, 2, new Point(-6.83, 39.28));
        driver("nearby-bike", BICYCLE, 4, 2, new Point(-6.811, 39.28));
        driver("rated-bike", BICYCLE, 5, 2, new Point(-6.812, 39.28));
        Offer first = offer("one");
        assertEquals("rated-bike", first.courierId());
        assertTrue(dispatch.accept(first.id(), first.courierId()));
        assertEquals("nearby-bike", offer("two").courierId());
    }

    @Test
    void batchReservationsEnforceCapacityPickupDropoffAndPickupState() {
        driver("batch", MOTORBIKE, 5, 3, KITCHEN);
        Offer first = offer("one");
        assertTrue(dispatch.offer(job("far-pick", NORMAL, new Point(-6.825, 39.28), HOME)).isEmpty());
        assertTrue(dispatch.offer(job("far-drop", NORMAL, KITCHEN, new Point(-6.91, 39.29))).isEmpty());
        Offer second = offer("two");
        Offer third = offer("three");
        assertTrue(dispatch.offer(job("four", NORMAL, KITCHEN, HOME)).isEmpty());
        assertTrue(dispatch.decline(third.id(), "batch"));
        assertEquals("batch", offer("four").courierId());
        assertTrue(dispatch.cancel("four"));
        assertTrue(dispatch.accept(first.id(), "batch"));
        assertTrue(dispatch.accept(second.id(), "batch"));
        assertTrue(dispatch.pickedUp("one", "batch"));
        assertTrue(dispatch.offer(job("five", NORMAL, KITCHEN, HOME)).isEmpty());
        assertTrue(dispatch.complete("one", "batch"));
        assertEquals("batch", offer("five").courierId());
    }

    @Test
    void declineAndTimeoutReassignWithoutAcceptingOldInvitations() {
        for (String id : List.of("a", "b", "c")) driver(id, CAR, 5, 2, KITCHEN);
        Offer first = offer("retry");
        assertEquals(first, offer("retry"));
        assertFalse(dispatch.decline(first.id(), "c"));
        assertTrue(dispatch.decline(first.id(), "a"));
        Offer second = offer("retry");
        assertEquals("b", second.courierId());
        clock.advance(DispatchService.OFFER_TTL);
        assertFalse(dispatch.accept(second.id(), "b"));
        Offer third = offer("retry");
        assertEquals("c", third.courierId());
        assertFalse(dispatch.accept(first.id(), "a"));
        assertFalse(dispatch.accept(third.id(), "a"));
        assertTrue(dispatch.accept(third.id(), "c"));
        assertTrue(dispatch.accept(third.id(), "c"));
        clock.advance(DispatchService.OFFER_TTL);
        assertTrue(dispatch.offer(job("retry", NORMAL, KITCHEN, HOME)).isEmpty());
        assertTrue(dispatch.pickedUp("retry", "c"));
    }

    @Test
    void exhaustedCandidatesReturnAfterCooldownOnlyWithFreshPosition() {
        driver("only", FOOT, 5, 1, KITCHEN);
        Offer first = offer("retry");
        assertTrue(dispatch.decline(first.id(), "only"));
        assertTrue(dispatch.offer(job("retry", NORMAL, KITCHEN, HOME)).isEmpty());
        clock.advance(DispatchService.RETRY_COOLDOWN);
        assertTrue(dispatch.offer(job("retry", NORMAL, KITCHEN, HOME)).isEmpty());
        assertTrue(dispatch.locate("only", KITCHEN, clock.instant()));
        assertNotEquals(first.id(), offer("retry").id());
    }

    @Test
    void refusalAfterAssignmentBeforePickupReleasesCapacityAndAccess() {
        driver("a", CAR, 5, 1, KITCHEN);
        driver("b", CAR, 5, 1, KITCHEN);
        Offer first = offer("breakdown");
        assertTrue(dispatch.accept(first.id(), "a"));
        assertFalse(dispatch.complete("breakdown", "a"));
        assertFalse(dispatch.release("breakdown", "b"));
        assertTrue(dispatch.release("breakdown", "a"));
        assertTrue(dispatch.track("breakdown", "user").isEmpty());
        Offer next = offer("breakdown");
        assertEquals("b", next.courierId());
        assertTrue(dispatch.accept(next.id(), "b"));
        assertFalse(dispatch.pickedUp("breakdown", "a"));
        assertTrue(dispatch.pickedUp("breakdown", "b"));
        assertFalse(dispatch.release("breakdown", "b"));
        assertFalse(dispatch.complete("breakdown", "a"));
    }

    @Test
    void trustedCancellationInTransitClosesTrackingAndReleasesTheSlot() {
        driver("sole", MOTORBIKE, 5, 1, KITCHEN);
        Offer offer = offer("incident");
        assertTrue(dispatch.accept(offer.id(), "sole"));
        assertTrue(dispatch.pickedUp("incident", "sole"));
        assertTrue(dispatch.track("incident", "user").isPresent());
        assertTrue(dispatch.cancel("incident"));
        assertTrue(dispatch.cancel("incident"));
        assertTrue(dispatch.track("incident", "user").isEmpty());
        assertFalse(dispatch.complete("incident", "sole"));
        assertTrue(dispatch.offer(job("incident", NORMAL, KITCHEN, HOME)).isEmpty());
        assertEquals("sole", offer("replacement").courierId());
    }

    @Test
    void rejectedPickupKeepsAssignmentAndSuccessfulRetryWritesOnce() {
        driver("rider", MOTORBIKE, 5, 1, KITCHEN);
        Offer offer = offer("record");
        assertTrue(dispatch.accept(offer.id(), "rider"));
        assertFalse(dispatch.pickedUp("record", "other", () -> fail("Wrong courier")));
        assertThrows(IllegalStateException.class, () -> dispatch.pickedUp("record", "rider",
                () -> { throw new IllegalStateException("Kitchen is still cooking"); }));
        assertFalse(dispatch.complete("record", "rider", () -> fail("Pickup was rejected")));
        AtomicInteger writes = new AtomicInteger();
        assertTrue(dispatch.pickedUp("record", "rider", writes::incrementAndGet));
        assertTrue(dispatch.pickedUp("record", "rider", writes::incrementAndGet));
        assertEquals(1, writes.get());
    }

    @Test
    void rejectedHandoverKeepsTrackingAndSlotUntilOneSuccessfulDelivery() {
        driver("rider", MOTORBIKE, 5, 1, KITCHEN);
        Offer offer = offer("handover");
        assertTrue(dispatch.accept(offer.id(), "rider"));
        assertTrue(dispatch.pickedUp("handover", "rider"));
        assertFalse(dispatch.complete("handover", "other", () -> fail("Wrong courier")));
        assertThrows(IllegalStateException.class, () -> dispatch.complete("handover", "rider",
                () -> { throw new IllegalStateException("Handover not confirmed"); }));
        assertTrue(dispatch.track("handover", "user").isPresent());
        assertTrue(dispatch.offer(job("next", NORMAL, KITCHEN, HOME)).isEmpty());
        AtomicInteger writes = new AtomicInteger();
        assertTrue(dispatch.complete("handover", "rider", writes::incrementAndGet));
        assertTrue(dispatch.complete("handover", "rider", writes::incrementAndGet));
        assertEquals(1, writes.get());
        assertTrue(dispatch.track("handover", "user").isEmpty());
        assertEquals("rider", offer("next").courierId());
    }

    @Test
    void reconnectingCourierCannotRewindTheMapOrRefreshAnOldFix() {
        Point start = new Point(-6.80, 39.28);
        driver("rider", MOTORBIKE, 5, 2, start);
        Offer invitation = offer("track");
        assertTrue(dispatch.track("track", "user").isEmpty());
        assertTrue(dispatch.accept(invitation.id(), "rider"));
        assertTrue(dispatch.track("track", "other-user").isEmpty());
        Track beforePickup = dispatch.track("track", "user").orElseThrow();
        assertTrue(dispatch.pickedUp("track", "rider"));
        clock.advance(Duration.ofSeconds(5));
        Instant t = clock.instant();
        Point halfway = new Point(-6.815, 39.285);
        assertTrue(dispatch.locate("rider", halfway, t));
        assertFalse(dispatch.locate("rider", start, t.minusSeconds(1)));
        assertFalse(dispatch.locate("rider", KITCHEN, t));
        assertFalse(dispatch.locate("rider", HOME, t.plusSeconds(3600)));
        Track live = dispatch.track("track", "user").orElseThrow();
        assertEquals(halfway, live.point());
        assertEquals(t, live.measuredAt());
        assertTrue(live.eta().isBefore(beforePickup.eta()));
        assertFalse(live.stale());
        clock.advance(DispatchService.POSITION_TTL);
        Track stale = dispatch.track("track", "user").orElseThrow();
        assertTrue(stale.stale());
        assertEquals(live.eta(), stale.eta());
        assertEquals(halfway, stale.point());
        assertTrue(dispatch.complete("track", "rider"));
        assertTrue(dispatch.complete("track", "rider"));
        assertTrue(dispatch.track("track", "user").isEmpty());
    }

    @Test
    void concurrentOffersForLastSlotProduceOnlyOneAcceptedOrder() throws Exception {
        driver("sole", MOTORBIKE, 5, 1, KITCHEN);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<Optional<Offer>>> requests = new ArrayList<>();
            for (int i = 0; i < 24; i++) {
                Job job = job("race-" + i, NORMAL, KITCHEN, HOME);
                requests.add(pool.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    return dispatch.offer(job).filter(o -> dispatch.accept(o.id(), "sole"));
                }));
            }
            start.countDown();
            int accepted = 0;
            for (Future<Optional<Offer>> request : requests) {
                if (request.get(5, TimeUnit.SECONDS).isPresent()) accepted++;
            }
            assertEquals(1, accepted);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void cancellationInvalidatesLiveOfferAndOrderIdCannotBeHijacked() {
        driver("only", BICYCLE, 5, 1, KITCHEN);
        Offer old = offer("cancel");
        assertThrows(IllegalArgumentException.class, () -> dispatch.offer(
                new Job("cancel", "stranger", CITY, KITCHEN, HOME, NORMAL)));
        assertFalse(dispatch.accept(old.id(), "stranger"));
        assertTrue(dispatch.cancel("cancel"));
        assertTrue(dispatch.cancel("cancel"));
        assertFalse(dispatch.accept(old.id(), "only"));
        assertTrue(dispatch.offer(job("cancel", NORMAL, KITCHEN, HOME)).isEmpty());
        assertEquals("only", offer("next").courierId());
    }

    @Test
    void coordinatesAndCourierProfilesHaveFiniteGeographicBounds() {
        assertThrows(IllegalArgumentException.class, () -> new Point(Double.NaN, 0));
        assertThrows(IllegalArgumentException.class, () -> new Point(0, 181));
        assertThrows(IllegalArgumentException.class, () -> new Courier("x", CITY, FOOT, Double.NaN, 1));
        assertThrows(IllegalArgumentException.class, () -> new Courier("x", CITY, FOOT, 5, 4));
        assertEquals(22.24, new Point(0, 179.9).kmTo(new Point(0, -179.9)), 0.02);
    }

    private void driver(String id, Transport transport, double rating, int capacity, Point point) {
        dispatch.register(new Courier(id, CITY, transport, rating, capacity));
        dispatch.locate(id, point, clock.instant());
    }

    private Job job(String id, Condition condition, Point pickup, Point dropoff) {
        return new Job(id, "user", CITY, pickup, dropoff, condition);
    }

    private Offer offer(String orderId) {
        return dispatch.offer(job(orderId, NORMAL, KITCHEN, HOME)).orElseThrow();
    }

    private static final class TestClock extends Clock {
        private Instant now = Instant.parse("2026-01-01T12:00:00Z");
        void advance(Duration duration) { now = now.plus(duration); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }
}

package delivery.dispatch;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;

/** Executable model of one dispatch cell. Actor IDs come from the authenticated application. */
public final class DispatchService {
    public static final Duration OFFER_TTL = Duration.ofSeconds(8);
    public static final Duration POSITION_TTL = Duration.ofSeconds(15);
    public static final Duration RETRY_COOLDOWN = Duration.ofSeconds(90);
    private static final double MAX_PICKUP_KM = 10;
    private static final double BATCH_PICKUP_KM = 0.5;
    private static final double BATCH_DROPOFF_KM = 1.5;

    public enum Transport {
        FOOT(4), BICYCLE(15), MOTORBIKE(25), CAR(28), AC_CAR(28);

        private final double kmPerHour;
        Transport(double kmPerHour) { this.kmPerHour = kmPerHour; }
    }

    public enum Condition {
        NORMAL, EXTREME_HEAT, SANDSTORM, HEAVY_RAIN, SEVERE_COLD
    }

    public record Point(double lat, double lon) {
        public Point {
            if (!Double.isFinite(lat) || !Double.isFinite(lon)
                    || Math.abs(lat) > 90 || Math.abs(lon) > 180) {
                throw new IllegalArgumentException("Invalid WGS84 coordinates");
            }
        }

        public double kmTo(Point other) {
            double deltaLat = Math.toRadians(other.lat - lat);
            double deltaLon = Math.toRadians(other.lon - lon);
            double a = Math.pow(Math.sin(deltaLat / 2), 2)
                    + Math.cos(Math.toRadians(lat)) * Math.cos(Math.toRadians(other.lat))
                    * Math.pow(Math.sin(deltaLon / 2), 2);
            return 12_742 * Math.asin(Math.sqrt(Math.min(1, a)));
        }
    }

    public record Courier(String id, String city, Transport transport, double rating, int capacity) {
        public Courier {
            requireText(id);
            requireText(city);
            Objects.requireNonNull(transport);
            if (!Double.isFinite(rating) || rating < 0 || rating > 5 || capacity < 1 || capacity > 3) {
                throw new IllegalArgumentException("Rating must be 0..5 and capacity must be 1..3");
            }
        }
    }

    public record Job(String orderId, String customerId, String city, Point pickup, Point dropoff,
                      Condition condition) {
        public Job {
            requireText(orderId);
            requireText(customerId);
            requireText(city);
            Objects.requireNonNull(pickup);
            Objects.requireNonNull(dropoff);
            Objects.requireNonNull(condition);
        }
    }

    public record Offer(String id, String orderId, String courierId, Instant expiresAt) {}

    /** eta is an arrival timestamp based on the indicated fix; stale timestamps stay frozen. */
    public record Track(Point point, Instant measuredAt, Instant eta, boolean stale) {}

    private record Fix(Point point, Instant time) {}
    private enum Stage { WAITING, OFFERED, ASSIGNED, PICKED_UP, COMPLETED, CANCELLED }

    private static final class Driver {
        final Courier profile;
        final Set<String> stops = new LinkedHashSet<>();
        Fix lastFix;
        Driver(Courier profile) { this.profile = profile; }
    }

    private static final class Delivery {
        Job job;
        final Map<String, Instant> skipUntil = new HashMap<>();
        Stage stage = Stage.WAITING;
        Driver driver;
        Offer offer;
        Delivery(Job job) { this.job = job; }
    }

    private final Clock clock;
    private final Map<String, Driver> drivers = new HashMap<>();
    private final Map<String, List<Driver>> byCity = new HashMap<>();
    private final Map<String, Delivery> orders = new HashMap<>();
    private final Map<String, Delivery> byOffer = new HashMap<>();
    private final PriorityQueue<Offer> deadlines = new PriorityQueue<>(Comparator.comparing(Offer::expiresAt));
    private long nextId;

    public DispatchService(Clock clock) { this.clock = Objects.requireNonNull(clock); }

    public synchronized void register(Courier courier) {
        Driver driver = new Driver(courier);
        Driver existing = drivers.putIfAbsent(courier.id, driver);
        if (existing == null) {
            byCity.computeIfAbsent(courier.city, k -> new ArrayList<>()).add(driver);
        } else if (!existing.profile.equals(courier)) {
            throw new IllegalArgumentException("Conflicting courier registration");
        }
    }

    /** Drops offline replays arriving behind the last accepted timestamp, and future-dated fixes. */
    public synchronized boolean locate(String courierId, Point point, Instant measuredAt) {
        Driver driver = Objects.requireNonNull(drivers.get(courierId), "Unknown courier");
        Objects.requireNonNull(point);
        Objects.requireNonNull(measuredAt);
        if (measuredAt.isAfter(clock.instant())
                || driver.lastFix != null && !measuredAt.isAfter(driver.lastFix.time)) {
            return false;
        }
        driver.lastFix = new Fix(point, measuredAt);
        return true;
    }

    /** A repeated request returns the live offer. Reservations consume capacity immediately. */
    public synchronized Optional<Offer> offer(Job job) {
        Instant now = clock.instant();
        expire(now);
        Delivery order = orders.computeIfAbsent(job.orderId, id -> new Delivery(job));
        if (!order.job.equals(job)) {
            Job old = order.job;
            if (!old.customerId.equals(job.customerId) || !old.city.equals(job.city)
                    || !old.pickup.equals(job.pickup) || !old.dropoff.equals(job.dropoff)) {
                throw new IllegalArgumentException("Order already registered with different terms");
            }
            // A fresh weather report can invalidate a pending invitation or reopen a paused route.
            if (order.stage == Stage.OFFERED) {
                clearSlot(order);
                order.driver = null;
                order.stage = Stage.WAITING;
            }
            if (order.stage == Stage.WAITING) order.job = job;
        }
        if (order.stage != Stage.WAITING) {
            return order.stage == Stage.OFFERED ? Optional.of(order.offer) : Optional.empty();
        }
        Driver best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        for (Driver driver : byCity.getOrDefault(job.city, List.of())) {
            if (!available(driver, order, now)) continue;
            double distance = driver.lastFix.point.kmTo(job.pickup);
            if (distance > MAX_PICKUP_KM) continue;
            // Minutes to pickup, plus handling time per existing stop and a reliability penalty.
            double score = 60 * distance / speed(driver, job.condition)
                    + 4 * driver.stops.size() + 2 * (5 - driver.profile.rating);
            if (score < bestScore || score == bestScore && driver.profile.id.compareTo(best.profile.id) < 0) {
                best = driver;
                bestScore = score;
            }
        }
        if (best == null) return Optional.empty();
        Offer created = new Offer(Long.toString(++nextId), job.orderId, best.profile.id, now.plus(OFFER_TTL));
        order.stage = Stage.OFFERED;
        order.driver = best;
        order.offer = created;
        best.stops.add(job.orderId);
        byOffer.put(created.id, order);
        deadlines.add(created);
        return Optional.of(created);
    }

    private boolean available(Driver driver, Delivery delivery, Instant now) {
        Courier courier = driver.profile;
        Job job = delivery.job;
        if (driver.lastFix == null || !driver.lastFix.time.plus(POSITION_TTL).isAfter(now)
                || driver.stops.size() >= courier.capacity
                || delivery.skipUntil.getOrDefault(courier.id, Instant.MIN).isAfter(now)
                || !suitable(courier.transport, job.condition)) {
            return false;
        }
        for (String stopId : driver.stops) {
            Delivery stop = orders.get(stopId);
            if (stop.stage == Stage.PICKED_UP || stop.job.pickup.kmTo(job.pickup) > BATCH_PICKUP_KM
                    || stop.job.dropoff.kmTo(job.dropoff) > BATCH_DROPOFF_KM) {
                return false;
            }
        }
        return true;
    }

    private static boolean suitable(Transport transport, Condition condition) {
        return switch (condition) {
            case NORMAL -> true;
            case EXTREME_HEAT -> transport == Transport.AC_CAR;
            case HEAVY_RAIN, SEVERE_COLD -> transport == Transport.CAR || transport == Transport.AC_CAR;
            case SANDSTORM -> false; // Pause dispatch until roads reopen.
        };
    }

    private static double speed(Driver driver, Condition condition) {
        double speed = driver.profile.transport.kmPerHour;
        return switch (condition) {
            case HEAVY_RAIN, SEVERE_COLD -> speed * 0.65;
            default -> speed;
        };
    }

    public synchronized boolean accept(String offerId, String courierId) {
        expire(clock.instant());
        Delivery order = byOffer.get(offerId);
        if (order == null || !order.driver.profile.id.equals(courierId)) return false;
        if (order.stage == Stage.OFFERED) order.stage = Stage.ASSIGNED;
        return order.stage == Stage.ASSIGNED || order.stage == Stage.PICKED_UP;
    }

    public synchronized boolean decline(String offerId, String courierId) {
        Instant now = clock.instant();
        expire(now);
        Delivery order = byOffer.get(offerId);
        if (order == null || order.stage != Stage.OFFERED || !order.driver.profile.id.equals(courierId)) {
            return false;
        }
        requeue(order, now);
        return true;
    }

    /** A breakdown before pickup returns an accepted job to the dispatch loop. */
    public synchronized boolean release(String orderId, String courierId) {
        Delivery order = orders.get(orderId);
        if (!belongsTo(order, courierId) || order.stage != Stage.ASSIGNED) return false;
        requeue(order, clock.instant());
        return true;
    }

    public boolean pickedUp(String orderId, String courierId) {
        return pickedUp(orderId, courierId, () -> {});
    }

    /** Record the order transition while the assignment is locked, before changing its stage. */
    public synchronized boolean pickedUp(String orderId, String courierId, Runnable recordPickup) {
        Objects.requireNonNull(recordPickup);
        Delivery order = orders.get(orderId);
        if (!belongsTo(order, courierId)) return false;
        if (order.stage == Stage.ASSIGNED) {
            recordPickup.run();
            order.stage = Stage.PICKED_UP;
        }
        return order.stage == Stage.PICKED_UP;
    }

    public boolean complete(String orderId, String courierId) {
        return complete(orderId, courierId, () -> {});
    }

    /** A rejected handover keeps tracking active and capacity reserved for this order. */
    public synchronized boolean complete(String orderId, String courierId, Runnable recordDelivery) {
        Objects.requireNonNull(recordDelivery);
        Delivery order = orders.get(orderId);
        if (!belongsTo(order, courierId)) return false;
        if (order.stage == Stage.PICKED_UP) {
            recordDelivery.run();
            order.stage = Stage.COMPLETED;
            clearSlot(order);
        }
        return order.stage == Stage.COMPLETED;
    }

    /** Trusted order-service command after an authorized cancellation, even after pickup. */
    public synchronized boolean cancel(String orderId) {
        Delivery order = orders.get(orderId);
        if (order == null || order.stage == Stage.COMPLETED) return false;
        if (order.driver != null) clearSlot(order);
        order.driver = null;
        order.stage = Stage.CANCELLED;
        return true;
    }

    public synchronized Optional<Track> track(String orderId, String customerId) {
        Delivery order = orders.get(orderId);
        if (order == null || !order.job.customerId.equals(customerId)
                || order.stage != Stage.ASSIGNED && order.stage != Stage.PICKED_UP) {
            return Optional.empty();
        }
        Driver driver = order.driver;
        Fix fix = driver.lastFix;
        Point previous = fix.point;
        double km = 0;
        // Local planning policy: collect the accepted batch, then visit dropoffs in reservation order.
        int remainingPickups = 0;
        for (String stopId : driver.stops) {
            Delivery stop = orders.get(stopId);
            if (stop.stage == Stage.ASSIGNED) {
                km += previous.kmTo(stop.job.pickup);
                previous = stop.job.pickup;
                remainingPickups++;
            }
        }
        for (String stopId : driver.stops) {
            Delivery stop = orders.get(stopId);
            if (stop.stage == Stage.OFFERED) continue;
            km += previous.kmTo(stop.job.dropoff);
            previous = stop.job.dropoff;
            if (stopId.equals(orderId)) break;
        }
        long seconds = Math.round(km * 3600 / speed(driver, order.job.condition)) + remainingPickups * 120L;
        return Optional.of(new Track(fix.point, fix.time, fix.time.plusSeconds(seconds),
                !fix.time.plus(POSITION_TTL).isAfter(clock.instant())));
    }

    private void expire(Instant now) {
        while (!deadlines.isEmpty() && !deadlines.peek().expiresAt.isAfter(now)) {
            Offer offer = deadlines.remove();
            Delivery order = byOffer.get(offer.id);
            if (order != null && order.stage == Stage.OFFERED) requeue(order, offer.expiresAt);
        }
    }

    private void requeue(Delivery order, Instant at) {
        order.skipUntil.put(order.driver.profile.id, at.plus(RETRY_COOLDOWN));
        clearSlot(order);
        order.driver = null;
        order.stage = Stage.WAITING;
    }

    private void clearSlot(Delivery order) {
        byOffer.remove(order.offer.id);
        order.driver.stops.remove(order.job.orderId);
        order.offer = null;
    }

    private static boolean belongsTo(Delivery order, String courierId) {
        return order != null && order.driver != null && order.driver.profile.id.equals(courierId);
    }

    private static void requireText(String text) {
        if (text == null || text.isBlank()) throw new IllegalArgumentException("Missing identifier");
    }
}

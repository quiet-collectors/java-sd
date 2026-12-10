package delivery.app;

import delivery.catalog.Catalog;
import delivery.catalog.Catalog.Quote;
import delivery.catalog.Catalog.Selection;
import delivery.commerce.Commerce;
import delivery.commerce.Commerce.Actor;
import delivery.commerce.Commerce.Method;
import delivery.commerce.Commerce.Order;
import delivery.commerce.Commerce.Status;
import delivery.dispatch.DispatchService;
import delivery.dispatch.DispatchService.Condition;
import delivery.dispatch.DispatchService.Job;
import delivery.dispatch.DispatchService.Offer;
import delivery.dispatch.DispatchService.Point;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** In-process application boundary. Caller identities are supplied by the trusted app adapter. */
public final class DeliveryPlatform {
    public record Basket(String customer, String restaurant, List<Selection> items, Method method, long tip,
                         String promotion, boolean allowPartial, Point destination) {
        public Basket {
            if (customer == null || customer.isBlank() || tip < 0) throw new IllegalArgumentException("Invalid basket");
            items = List.copyOf(items);
            Objects.requireNonNull(method);
            Objects.requireNonNull(destination);
        }
    }

    public record Proposal(String id, Quote menu, long deliveryFee, Commerce.Total breakdown, Instant expiresAt) {}
    private record Terms(Basket basket, Proposal proposal, Point pickup) {}
    private record Attempt(String proposalId, Commerce.Checkout request) {}
    private record BuyerKey(String buyer, String key) {}
    private record Area(Point pickup, long fee) {}
    private static final Duration QUOTE_TTL = Duration.ofMinutes(2);

    private final Catalog catalog;
    private final Commerce commerce;
    private final DispatchService dispatch;
    private final Clock clock;
    private final Map<String, Area> areas = new HashMap<>();
    private final Map<String, Terms> proposals = new HashMap<>();
    private final Map<BuyerKey, Attempt> attempts = new HashMap<>();
    private final Map<String, BuyerKey> claimedProposals = new HashMap<>();
    private final Map<String, Terms> journeys = new HashMap<>();

    public DeliveryPlatform(Catalog catalog, Commerce commerce, DispatchService dispatch, Clock clock) {
        this.catalog = Objects.requireNonNull(catalog);
        this.commerce = Objects.requireNonNull(commerce);
        this.dispatch = Objects.requireNonNull(dispatch);
        this.clock = Objects.requireNonNull(clock);
    }

    /** Local tariff policy: one base fare up to capacity, proportional surcharge capped at 2x. */
    public synchronized void updateArea(String restaurant, Point pickup, long baseFee, int demand, int capacity) {
        Objects.requireNonNull(pickup);
        if (demand < 0 || capacity <= 0 || baseFee < 0) throw new IllegalArgumentException("Invalid tariff inputs");
        long numerator = Math.min(2L * capacity, Math.max(demand, capacity));
        long fee = Math.multiplyExact(baseFee, numerator) / capacity;
        areas.put(restaurant, new Area(pickup, fee));
    }

    public synchronized Proposal propose(Basket basket) {
        Area area = areas.get(basket.restaurant());
        if (area == null) throw new IllegalStateException("Restaurant outside delivery area");
        Quote quote = catalog.quote(basket.restaurant(), basket.items(), basket.allowPartial());
        if (!quote.restaurant().market().accepts(basket.method())) throw new IllegalArgumentException("Unsupported method");
        var breakdown = commerce.preview(requestFor(basket, quote, area.fee()));
        Proposal proposal = new Proposal(UUID.randomUUID().toString(), quote, area.fee(), breakdown,
                clock.instant().plus(QUOTE_TTL));
        proposals.put(proposal.id(), new Terms(basket, proposal, area.pickup()));
        return proposal;
    }

    /** A retry of an initiated checkout resolves the first payment, even after menu or price changes. */
    public synchronized Order checkout(String buyer, String key, String proposalId) {
        if (key == null || key.isBlank()) throw new IllegalArgumentException("Missing checkout key");
        Terms terms = proposals.get(proposalId);
        if (terms == null || !terms.basket().customer().equals(buyer)) throw new IllegalArgumentException("Unknown proposal");
        BuyerKey buyerKey = new BuyerKey(buyer, key);
        Attempt attempt = attempts.get(buyerKey);
        if (attempt == null) {
            if (claimedProposals.containsKey(proposalId)) throw new IllegalStateException("Proposal already used");
            if (!clock.instant().isBefore(terms.proposal().expiresAt())) throw new IllegalStateException("Proposal expired");
            Basket basket = terms.basket();
            // Only the lines actually shown in the accepted proposal may enter this order.
            var accepted = terms.proposal().menu().lines().stream()
                    .map(l -> new Selection(l.dish().id(), l.quantity(), l.dish().priceMinor())).toList();
            var checked = catalog.quote(basket.restaurant(), accepted, basket.allowPartial());
            var shown = new HashMap<String, Catalog.Dish>();
            terms.proposal().menu().lines().forEach(l -> shown.put(l.dish().id(), l.dish()));
            for (var line : checked.lines()) {
                var current = line.dish();
                var original = shown.get(current.id());
                if (!current.allergens().equals(original.allergens()) || !current.description().equals(original.description())
                        || !current.name().equals(original.name())) {
                    throw new IllegalStateException("New recipe requires customer confirmation: " + current.id());
                }
            }
            attempt = new Attempt(proposalId, requestFor(basket, checked, terms.proposal().deliveryFee()));
            attempts.put(buyerKey, attempt);
            claimedProposals.put(proposalId, buyerKey);
        } else if (!attempt.proposalId().equals(proposalId)) {
            throw new IllegalArgumentException("Checkout key already used with different proposal");
        }
        try {
            Order order = commerce.checkout(key, attempt.request());
            journeys.putIfAbsent(order.id(), terms);
            return order;
        } catch (RuntimeException failure) {
            // Only an initiated payment may outlive the accepted proposal on a retry.
            if (commerce.findCheckout(buyer, key).isEmpty()) {
                attempts.remove(buyerKey);
                claimedProposals.remove(proposalId);
            }
            throw failure;
        }
    }

    private static Commerce.Checkout requestFor(Basket basket, Quote quote, long fee) {
        var items = quote.lines().stream()
                .map(line -> new Commerce.Item(line.dish().id(), line.dish().priceMinor(), line.quantity())).toList();
        return new Commerce.Checkout(basket.customer(), basket.restaurant(), quote.restaurant().market(),
                basket.method(), items, fee, basket.tip(), basket.promotion(), basket.allowPartial());
    }

    public synchronized Optional<Offer> match(String orderId, Condition condition) {
        var status = commerce.get(orderId).status();
        if (status != Status.CONFIRMED && status != Status.COOKING && status != Status.READY) {
            throw new IllegalStateException("Restaurant confirmation required before assignment");
        }
        var terms = journeys.get(orderId);
        return dispatch.offer(new Job(orderId, terms.basket().customer(), terms.proposal().menu().restaurant().city(),
                terms.pickup(), terms.basket().destination(), condition));
    }

    public synchronized Order pickUp(String orderId, String courier) {
        Order order = commerce.get(orderId);
        if (courier.equals(order.courier())) return order;
        if (order.status() != Status.READY) throw new IllegalStateException("Order is not ready");
        boolean accepted = dispatch.pickedUp(orderId, courier,
                () -> commerce.pickUp(orderId, "handover:pickup", courier));
        if (!accepted) throw new IllegalStateException("Only assigned courier can pick up");
        return commerce.get(orderId);
    }

    public synchronized Order deliver(String orderId, String courier) {
        Order order = commerce.get(orderId);
        if (!courier.equals(order.courier())) throw new IllegalStateException("Only assigned courier can deliver");
        if (order.status() == Status.DELIVERED || order.status() == Status.REFUNDED) return order;
        if (order.status() != Status.IN_TRANSIT) throw new IllegalStateException("Order is not in transit");
        boolean completed = dispatch.complete(orderId, courier,
                () -> commerce.deliver(orderId, "handover:delivered"));
        if (!completed) throw new IllegalStateException("Dispatch has no matching pickup");
        return commerce.get(orderId);
    }

    public synchronized Order cancel(String orderId, String key, Actor authorizedRole) {
        Order order = commerce.cancel(orderId, key, authorizedRole);
        dispatch.cancel(orderId);
        return order;
    }
}

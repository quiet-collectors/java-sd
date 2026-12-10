package delivery.commerce;

import java.math.BigInteger;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Executable order, payments and loyalty model. All money is in minor units of the order currency. */
public final class Commerce {
    public enum Method { CARD, APPLE_PAY, GOOGLE_PAY, SBP, MPESA, CASH }
    public enum Market {
        RU("RUB", 10000, Method.CARD, Method.APPLE_PAY, Method.GOOGLE_PAY, Method.SBP, Method.CASH),
        KZ("KZT", 50000, Method.CARD, Method.APPLE_PAY, Method.GOOGLE_PAY, Method.CASH),
        UAE("AED", 1000, Method.CARD, Method.APPLE_PAY, Method.CASH),
        TZ("TZS", 100000, Method.MPESA, Method.CASH, Method.CARD),
        LAMBARI("LMB", 10000, Method.MPESA, Method.CASH, Method.CARD);

        private final String currency;
        private final long rewardStep;
        private final Set<Method> methods;
        Market(String currency, long rewardStep, Method... methods) {
            this.currency = currency;
            this.rewardStep = rewardStep;
            this.methods = Set.of(methods);
        }
        public String currency() { return currency; }
        public boolean accepts(Method method) { return methods.contains(method); }
    }

    public enum Status { PAYMENT_PENDING, PAYMENT_DECLINED, PLACED, CONFIRMED, COOKING, READY, IN_TRANSIT, DELIVERED, CANCELLED, REFUNDED }
    public enum Actor { CUSTOMER, RESTAURANT, SUPPORT }
    public enum Discount { FIXED, PERCENT, FREE_DELIVERY }

    /** A server-side quote line, priced in the market's currency. */
    public record Item(String sku, long unitPrice, int quantity) {
        public Item {
            required(sku, "sku");
            if (unitPrice < 0 || quantity <= 0) throw new IllegalArgumentException("Invalid line");
            Math.multiplyExact(unitPrice, quantity);
        }
    }

    public record Checkout(String customer, String restaurant, Market market, Method method,
                           List<Item> items, long deliveryFee, long tip, String promo, boolean allowPartial) {
        public Checkout {
            required(customer, "customer");
            required(restaurant, "restaurant");
            Objects.requireNonNull(market);
            Objects.requireNonNull(method);
            items = List.copyOf(items);
            if (items.isEmpty() || deliveryFee < 0 || tip < 0 || !market.accepts(method)) {
                throw new IllegalArgumentException("Invalid order or unsupported payment method");
            }
            var skus = new HashSet<String>();
            for (var item : items) {
                if (!skus.add(item.sku())) throw new IllegalArgumentException("Duplicate SKU");
            }
        }
    }

    /** Percent values use basis points. A customer binding represents an issued personal offer. */
    public record Promotion(String code, Market market, Discount kind, long value, int limit, String customer) {
        public Promotion {
            required(code, "code");
            Objects.requireNonNull(market);
            Objects.requireNonNull(kind);
            if (limit < 1 || value < 0 || (kind == Discount.PERCENT && value > 10000)
                    || (kind == Discount.FREE_DELIVERY && value != 0)) throw new IllegalArgumentException("Invalid promotion");
            if (customer != null) required(customer, "promotion customer");
        }
        long discount(long subtotal, long delivery) {
            return switch (kind) {
                case FIXED -> Math.min(value, subtotal);
                case PERCENT -> BigInteger.valueOf(subtotal).multiply(BigInteger.valueOf(value))
                        .divide(BigInteger.valueOf(10000)).longValueExact();
                case FREE_DELIVERY -> delivery;
            };
        }
    }

    public record Event(long version, Instant time, Status status, String action) {}

    /** Cash collected by the courier is offset against courier earnings during settlement. */
    public record Settlement(long restaurant, long courierEarnings, long cashHeldByCourier, long platformSubsidy,
                             boolean paidOut) {
        public long courierTransfer() { return courierEarnings - cashHeldByCourier; }
    }

    public record Order(String id, Status status, String currency, Map<String, Integer> quantities,
                        long total, long discount, long paid, long refunded, String courier,
                        String pendingCommand, Settlement settlement, List<Event> history) {}

    public static final class PaymentUncertainException extends IllegalStateException {
        private static final long serialVersionUID = 1L;
        public PaymentUncertainException(String message) { super(message); }
    }

    private record ClientKey(String customer, String key) {}
    private record Command(String action, Object details) {}
    public record Total(long subtotal, long discount, long total) {}

    private static final class State {
        final String id = UUID.randomUUID().toString();
        final Checkout request;
        final Promotion promotion;
        final Map<String, Command> commands = new HashMap<>();
        final Map<String, Command> declinedRefunds = new HashMap<>();
        final List<Event> events = new ArrayList<>();
        Map<String, Integer> quantities;
        Total price;
        Status status = Status.PAYMENT_PENDING;
        String pendingKey;
        Command pending;
        String courier;
        long paid;
        long refunded;
        long earned;
        String rewardedReferrer;
        Settlement settlement;

        State(Checkout request, Promotion promotion) {
            this.request = request;
            this.promotion = promotion;
            quantities = requestedQuantities(request);
            price = quote(request, promotion, quantities);
        }

        Order snapshot() {
            return new Order(id, status, request.market.currency, quantities, price.total, price.discount,
                    paid, refunded, courier, pendingKey, settlement, List.copyOf(events));
        }
    }

    private final PaymentGateway payments;
    private final Clock clock;
    private final Map<String, State> orders = new HashMap<>();
    private final Map<ClientKey, State> checkouts = new HashMap<>();
    private final Map<String, Promotion> promotions = new HashMap<>();
    private final Map<String, Set<String>> redemptions = new HashMap<>();
    private final Map<String, String> referredBy = new HashMap<>();
    private final Set<String> buyers = new HashSet<>();
    private final Set<String> hasPaidDelivery = new HashSet<>();
    private final Map<String, Long> points = new HashMap<>();
    private static final long REFERRAL_BONUS = 50;

    public Commerce(PaymentGateway payments) { this(payments, Clock.systemUTC()); }
    public Commerce(PaymentGateway payments, Clock clock) {
        this.payments = Objects.requireNonNull(payments);
        this.clock = Objects.requireNonNull(clock);
    }

    public synchronized void registerPromotion(Promotion promo) {
        if (promotions.putIfAbsent(promo.code, promo) != null) throw new IllegalArgumentException("Promotion already registered");
        redemptions.put(promo.code, new HashSet<>());
    }

    /** Bind before the referred customer's first checkout. Only their first paid delivery qualifies. */
    public synchronized void refer(String customer, String referrer) {
        required(customer, "customer");
        required(referrer, "referrer");
        if (buyers.contains(customer) || referredBy.containsKey(customer)) throw new IllegalStateException("Referral closed");
        for (String ancestor = referrer; ancestor != null; ancestor = referredBy.get(ancestor)) {
            if (customer.equals(ancestor)) throw new IllegalArgumentException("Circular referral");
        }
        referredBy.put(customer, referrer);
    }

    public synchronized long points(String customer) { return points.getOrDefault(customer, 0L); }
    public synchronized Order get(String id) { return state(id).snapshot(); }

    /** Includes pending and declined orders, both of which have consumed the checkout key. */
    public synchronized Optional<Order> findCheckout(String buyer, String key) {
        required(buyer, "customer");
        required(key, "checkout key");
        return Optional.ofNullable(checkouts.get(new ClientKey(buyer, key))).map(State::snapshot);
    }

    /** Price an eligible basket without reserving a promotion or creating a checkout. */
    public synchronized Total preview(Checkout request) {
        return quote(request, eligible(request), requestedQuantities(request));
    }

    public synchronized Order checkout(String key, Checkout request) {
        required(key, "checkout key");
        var client = new ClientKey(request.customer, key);
        var order = checkouts.get(client);
        if (order == null) {
            var promotion = eligible(request);
            order = new State(request, promotion);
            if (promotion != null) redemptions.get(promotion.code).add(request.customer);
            orders.put(order.id, order);
            checkouts.put(client, order);
            buyers.add(request.customer);
            event(order, Status.PAYMENT_PENDING, "checkout");
        } else if (!order.request.equals(request)) {
            throw new IllegalArgumentException("Checkout key reused with different order");
        }
        if (order.status != Status.PAYMENT_PENDING) return order.snapshot();
        boolean chargeOnline = request.method != Method.CASH && order.price.total > 0;
        var outcome = chargeOnline ? payments.charge(order.id, request.market, request.method, order.price.total)
                : PaymentGateway.Outcome.ACCEPTED;
        switch (outcome) {
            case ACCEPTED -> {
                if (chargeOnline) order.paid = order.price.total;
                event(order, Status.PLACED, "placed");
            }
            case DECLINED -> {
                releasePromotion(order);
                event(order, Status.PAYMENT_DECLINED, "payment-declined");
            }
            case UNKNOWN -> { /* Reconcile by repeating checkout with the same key. */ }
        }
        return order.snapshot();
    }

    private Promotion eligible(Checkout request) {
        if (request.promo == null) return null;
        var promotion = promotions.get(request.promo);
        if (promotion == null || promotion.market != request.market
                || (promotion.customer != null && !promotion.customer.equals(request.customer))) {
            throw new IllegalArgumentException("Ineligible promotion");
        }
        var redeemed = redemptions.get(promotion.code);
        if (redeemed.size() >= promotion.limit || redeemed.contains(request.customer)) {
            throw new IllegalStateException("Promotion limit reached");
        }
        return promotion;
    }

    private static Map<String, Integer> requestedQuantities(Checkout request) {
        var quantities = new HashMap<String, Integer>();
        request.items.forEach(line -> quantities.put(line.sku, line.quantity));
        return Map.copyOf(quantities);
    }

    private static Total quote(Checkout request, Promotion promotion, Map<String, Integer> quantities) {
        long subtotal = 0;
        for (var line : request.items) {
            subtotal = Math.addExact(subtotal, Math.multiplyExact(line.unitPrice, quantities.getOrDefault(line.sku, 0)));
        }
        long discount = promotion == null ? 0 : promotion.discount(subtotal, request.deliveryFee);
        long gross = Math.addExact(subtotal, Math.addExact(request.deliveryFee, request.tip));
        return new Total(subtotal, discount, gross - discount);
    }

    /** Missing SKUs have zero confirmed quantity. Insufficient stock without consent cancels the order. */
    public synchronized Order confirm(String id, String key, Map<String, Integer> available) {
        var order = state(id);
        var normalized = new HashMap<String, Integer>();
        var original = requestedQuantities(order.request);
        available.forEach((sku, qty) -> {
            if (!original.containsKey(sku) || qty == null || qty < 0 || qty > original.get(sku)) {
                throw new IllegalArgumentException("Unordered SKU or quantity");
            }
            if (qty > 0) normalized.put(sku, qty);
        });
        var confirmed = Map.copyOf(normalized);
        var cmd = new Command("confirm", confirmed);
        if (replay(order, key, cmd)) return order.snapshot();
        requireStatus(order, Status.PLACED);
        if (confirmed.isEmpty() || (!confirmed.equals(original) && !order.request.allowPartial)) {
            cancelAndRefund(order, key, cmd, "insufficient-stock");
        } else {
            var price = quote(order.request, order.promotion, confirmed);
            refund(order, key, cmd, Math.max(0L, order.paid - order.refunded - price.total));
            order.price = price;
            order.quantities = confirmed;
            event(order, Status.CONFIRMED, "restaurant-confirmed");
        }
        return done(order, key, cmd);
    }

    public synchronized Order startCooking(String id, String key) {
        return advance(id, key, "cooking", Status.CONFIRMED, Status.COOKING);
    }
    public synchronized Order ready(String id, String key) {
        return advance(id, key, "ready", Status.COOKING, Status.READY);
    }
    private Order advance(String id, String key, String action, Status from, Status to) {
        var order = state(id);
        var cmd = new Command(action, null);
        if (replay(order, key, cmd)) return order.snapshot();
        requireStatus(order, from);
        event(order, to, action);
        return done(order, key, cmd);
    }

    public synchronized Order pickUp(String id, String key, String courier) {
        required(courier, "courier");
        var order = state(id);
        var cmd = new Command("pickup", courier);
        if (replay(order, key, cmd)) return order.snapshot();
        requireStatus(order, Status.READY);
        order.courier = courier;
        event(order, Status.IN_TRANSIT, "picked-up");
        return done(order, key, cmd);
    }

    /** For cash orders the caller confirms collection of the displayed total at handover. */
    public synchronized Order deliver(String id, String key) {
        var order = state(id);
        var cmd = new Command("deliver", null);
        if (replay(order, key, cmd)) return order.snapshot();
        requireStatus(order, Status.IN_TRANSIT);
        var request = order.request;
        long cash = request.method == Method.CASH ? order.price.total : 0;
        if (request.method == Method.CASH) order.paid = cash;
        order.settlement = new Settlement(order.price.subtotal, Math.addExact(request.deliveryFee, request.tip),
                cash, order.price.discount, false);
        long goodsDiscount = order.promotion != null && order.promotion.kind != Discount.FREE_DELIVERY ? order.price.discount : 0;
        order.earned = (order.price.subtotal - goodsDiscount) / request.market.rewardStep;
        points.merge(request.customer, order.earned, Math::addExact);
        if (order.paid > order.refunded && hasPaidDelivery.add(request.customer)) {
            order.rewardedReferrer = referredBy.get(request.customer);
            if (order.rewardedReferrer != null) points.merge(order.rewardedReferrer, REFERRAL_BONUS, Math::addExact);
        }
        event(order, Status.DELIVERED, "delivered");
        return done(order, key, cmd);
    }

    /** Mark the restaurant/courier settlement booked once, including the courier's cash offset. */
    public synchronized Order payout(String id, String key) {
        var order = state(id);
        var cmd = new Command("payout", null);
        if (replay(order, key, cmd)) return order.snapshot();
        if (order.status != Status.DELIVERED && order.status != Status.REFUNDED) throw new IllegalStateException("No delivery");
        var settlement = order.settlement;
        if (settlement.paidOut) throw new IllegalStateException("Already paid out");
        order.settlement = new Settlement(settlement.restaurant, settlement.courierEarnings,
                settlement.cashHeldByCourier, settlement.platformSubsidy, true);
        event(order, order.status, "settlement-booked");
        return done(order, key, cmd);
    }

    public synchronized Order cancel(String id, String key, Actor actor) {
        Objects.requireNonNull(actor);
        var order = state(id);
        var cmd = new Command("cancel", actor);
        if (replay(order, key, cmd)) return order.snapshot();
        boolean allowed = switch (order.status) {
            case PLACED, CONFIRMED -> true;
            case COOKING, READY -> actor != Actor.CUSTOMER;
            case IN_TRANSIT -> actor == Actor.SUPPORT;
            default -> false;
        };
        if (!allowed) throw new IllegalStateException("Cancellation not allowed at " + order.status);
        cancelAndRefund(order, key, cmd, "cancelled-by-" + actor);
        return done(order, key, cmd);
    }

    private void cancelAndRefund(State order, String key, Command cmd, String action) {
        refund(order, key, cmd, order.paid - order.refunded);
        releasePromotion(order);
        event(order, Status.CANCELLED, action);
    }

    private void releasePromotion(State order) {
        if (order.promotion != null) redemptions.get(order.promotion.code).remove(order.request.customer);
    }

    /** Revoke earned bonuses while keeping referral eligibility consumed. Honor earned partner payouts. */
    public synchronized Order refundDelivered(String id, String key, String reason) {
        required(reason, "reason");
        var order = state(id);
        var cmd = new Command("refund-delivered", reason);
        if (replay(order, key, cmd)) return order.snapshot();
        requireStatus(order, Status.DELIVERED);
        refund(order, key, cmd, order.paid - order.refunded);
        points.merge(order.request.customer, -order.earned, Math::addExact);
        if (order.rewardedReferrer != null) points.merge(order.rewardedReferrer, -REFERRAL_BONUS, Math::addExact);
        event(order, Status.REFUNDED, "goodwill-refund: " + reason);
        return done(order, key, cmd);
    }

    private void refund(State order, String key, Command cmd, long amount) {
        if (amount == 0) return;
        if (order.request.method != Method.CASH) {
            // Fence before contacting the PSP. A transport exception may also hide a committed refund.
            order.pendingKey = key;
            order.pending = cmd;
            var result = payments.refund(order.id, key, amount);
            if (result == PaymentGateway.Outcome.UNKNOWN) throw new PaymentUncertainException("Repeat pending command " + key);
            order.pendingKey = null;
            order.pending = null;
            if (result == PaymentGateway.Outcome.DECLINED) {
                order.declinedRefunds.put(key, cmd);
                throw new IllegalStateException("Refund declined");
            }
        }
        // For cash the support operator records a confirmed cash reimbursement.
        order.refunded = Math.addExact(order.refunded, amount);
    }

    private static boolean replay(State order, String key, Command command) {
        required(key, "command key");
        var declined = order.declinedRefunds.get(key);
        if (declined != null) {
            if (!declined.equals(command)) throw new IllegalArgumentException("Declined refund key reused");
            throw new IllegalStateException("Refund declined");
        }
        var previous = order.commands.get(key);
        if (previous != null) {
            if (!previous.equals(command)) throw new IllegalArgumentException("Command key reused with different terms");
            return true;
        }
        if (order.pendingKey != null) {
            if (!key.equals(order.pendingKey)) throw new IllegalStateException("Another refund awaits reconciliation");
            if (!command.equals(order.pending)) throw new IllegalArgumentException("Pending command terms changed");
        }
        return false;
    }

    private static Order done(State order, String key, Command command) {
        order.commands.put(key, command);
        return order.snapshot();
    }
    private void event(State order, Status status, String action) {
        order.status = status;
        order.events.add(new Event(order.events.size() + 1L, clock.instant(), status, action));
    }
    private static void requireStatus(State order, Status expected) {
        if (order.status != expected) throw new IllegalStateException("Expected " + expected + ", found " + order.status);
    }
    private State state(String id) {
        var order = orders.get(id);
        if (order == null) throw new IllegalArgumentException("Unknown order");
        return order;
    }
    private static void required(String value, String label) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing " + label);
    }
}

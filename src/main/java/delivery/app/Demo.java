package delivery.app;

import delivery.catalog.Catalog;
import delivery.catalog.Catalog.Dish;
import delivery.catalog.Catalog.Filter;
import delivery.catalog.Catalog.Restaurant;
import delivery.catalog.Catalog.Selection;
import delivery.commerce.Commerce;
import delivery.commerce.SimulatedPayments;
import delivery.dispatch.DispatchService;
import delivery.dispatch.DispatchService.Condition;
import delivery.dispatch.DispatchService.Courier;
import delivery.dispatch.DispatchService.Point;
import delivery.dispatch.DispatchService.Transport;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Three reproducible journeys using the same application boundary as the integration tests. */
public final class Demo {
    private Demo() {}

    public static void main(String[] args) {
        String scenario = args.length == 0 ? "delivery" : args[0];
        if (args.length > 1 || !Set.of("delivery", "payment-retry", "reassign").contains(scenario)) {
            System.err.println("Usage: java -jar t-delivery-1.0.0.jar [delivery|payment-retry|reassign]");
            System.exit(2);
        }
        Clock clock = Clock.systemUTC();
        var psp = new SimulatedPayments();
        var shop = new Commerce(psp, clock);
        var catalog = new Catalog();
        var dispatch = new DispatchService(clock);
        var platform = new DeliveryPlatform(catalog, shop, dispatch, clock);
        Point kitchen = new Point(-6.817, 39.285);
        Point customer = new Point(-6.822, 39.28);
        var restaurant = new Restaurant("dar-kitchen", "Dar es Salaam", Commerce.Market.TZ, "Swahili", 4.8, 20, 90);
        catalog.register(restaurant);
        catalog.publish(restaurant.id(), new Dish("pilau", "Pilau", "Spiced rice", "/media/pilau.jpg",
                Set.of(), 600_000, true, 1));
        platform.updateArea(restaurant.id(), kitchen, 120_000, 10, 10);
        shop.registerPromotion(new Commerce.Promotion("KARIBU", Commerce.Market.TZ,
                Commerce.Discount.PERCENT, 1000, 20, null));
        System.out.println("Search: " + catalog.search(new Filter(restaurant.city(), "Swahili", 4.0, 30, 650_000), Map.of())
                .stream().map(Restaurant::id).toList());
        var basket = new DeliveryPlatform.Basket("asha", restaurant.id(), List.of(new Selection("pilau", 2, 600_000)),
                Commerce.Method.MPESA, 50_000, "KARIBU", true, customer);
        var proposal = platform.propose(basket);
        System.out.printf("Offer: food %d, delivery %d, tip %d, discount %d, total %d %s minor units%n",
                proposal.breakdown().subtotal(), proposal.deliveryFee(), basket.tip(), proposal.breakdown().discount(),
                proposal.breakdown().total(), restaurant.market().currency());
        if (scenario.equals("payment-retry")) psp.nextCharge(SimulatedPayments.Reply.LOSE_AFTER_ACCEPT);
        var order = platform.checkout("asha", "checkout-1", proposal.id());
        String id = order.id();
        System.out.printf("Order %s: %s, %d %s minor units%n", id, order.status(), order.total(), order.currency());
        if (scenario.equals("payment-retry")) {
            order = platform.checkout("asha", "checkout-1", proposal.id());
            System.out.printf("Reconciled %s, provider charged %d once%n", order.status(), psp.charged(id));
        }
        int servings = scenario.equals("payment-retry") ? 1 : 2;
        var confirmed = shop.confirm(id, "kitchen-confirm", Map.of("pilau", servings));
        System.out.printf("Kitchen confirmed portions: %d, refunded %d%n", servings, confirmed.refunded());
        shop.startCooking(id, "cooking");
        dispatch.register(new Courier("boda-1", restaurant.city(), Transport.MOTORBIKE, 4.9, 2));
        dispatch.locate("boda-1", kitchen, clock.instant());
        dispatch.register(new Courier("boda-2", restaurant.city(), Transport.MOTORBIKE, 4.8, 2));
        dispatch.locate("boda-2", kitchen, clock.instant());
        var offer = platform.match(id, Condition.NORMAL).orElseThrow();
        if (scenario.equals("reassign")) {
            dispatch.decline(offer.id(), offer.courierId());
            System.out.println("Declined by " + offer.courierId());
            offer = platform.match(id, Condition.NORMAL).orElseThrow();
        }
        String courier = offer.courierId();
        if (!dispatch.accept(offer.id(), courier)) throw new IllegalStateException("Offer expired");
        shop.ready(id, "ready");
        platform.pickUp(id, courier);
        dispatch.locate(courier, new Point(-6.82, 39.282), clock.instant());
        System.out.printf("Assigned %s, customer map %s%n", courier, dispatch.track(id, "asha").orElseThrow());
        platform.deliver(id, courier);
        order = shop.payout(id, "settlement");
        System.out.println("History: " + order.history().stream().map(Commerce.Event::action).toList());
        System.out.printf("%s; net paid %d %s minor units; courier earnings %d; loyalty points %d%n",
                order.status(), order.paid() - order.refunded(), order.currency(),
                order.settlement().courierEarnings(), shop.points("asha"));
    }
}

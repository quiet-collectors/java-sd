package delivery.catalog;

import delivery.commerce.Commerce.Market;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** A city-scoped menu read model and its authoritative checkout view in one process. */
public final class Catalog {
    public record Restaurant(String id, String city, Market market, String cuisine, double rating,
                             int etaMinutes, int recentOrders) {
        public Restaurant {
            requireText(id, city, cuisine);
            Objects.requireNonNull(market);
            if (!Double.isFinite(rating) || rating < 0 || rating > 5 || etaMinutes <= 0 || recentOrders < 0) {
                throw new IllegalArgumentException("Invalid restaurant attributes");
            }
        }
    }

    /** The restaurant publishes complete dish snapshots. A stop-list change has its own new version. */
    public record Dish(String id, String name, String description, String photo, Set<String> allergens,
                       long priceMinor, boolean available, long version) {
        public Dish {
            requireText(id, name, description, photo);
            allergens = Set.copyOf(allergens);
            if (priceMinor <= 0 || version < 1) throw new IllegalArgumentException("Invalid menu price/version");
        }
    }

    /** Price filter is the maximum price of at least one available dish, in local minor units. */
    public record Filter(String city, String cuisine, double minRating, int maxEtaMinutes, long maxPriceMinor) {
        public Filter {
            requireText(city);
            if (!Double.isFinite(minRating) || minRating < 0 || minRating > 5 || maxEtaMinutes <= 0 || maxPriceMinor <= 0) {
                throw new IllegalArgumentException("Invalid search limits");
            }
        }
    }

    public record Selection(String dishId, int quantity, long acceptedUnitPrice) {
        public Selection {
            requireText(dishId);
            if (quantity < 1 || acceptedUnitPrice <= 0) throw new IllegalArgumentException("Invalid cart line");
        }
    }

    public record Line(Dish dish, int quantity) {}
    public record Quote(Restaurant restaurant, List<Line> lines, List<String> omitted) {
        public Quote {
            lines = List.copyOf(lines);
            omitted = List.copyOf(omitted);
        }
    }

    private final Map<String, Restaurant> restaurants = new HashMap<>();
    private final Map<String, Map<String, Dish>> menus = new HashMap<>();

    public synchronized void register(Restaurant restaurant) {
        if (restaurants.putIfAbsent(restaurant.id(), restaurant) != null) {
            throw new IllegalArgumentException("Restaurant already registered");
        }
        menus.put(restaurant.id(), new HashMap<>());
    }

    public synchronized boolean publish(String restaurantId, Dish next) {
        Map<String, Dish> menu = menuOf(restaurantId);
        Dish current = menu.get(next.id());
        if (current != null && next.version() == current.version() && !current.equals(next)) {
            throw new IllegalStateException("Conflicting snapshots at one version");
        }
        if (current != null && next.version() <= current.version()) return false;
        menu.put(next.id(), next);
        return true;
    }

    public synchronized List<Dish> menu(String restaurantId) {
        return menuOf(restaurantId).values().stream().filter(Dish::available)
                .sorted(Comparator.comparing(Dish::name).thenComparing(Dish::id)).toList();
    }

    /**
     * With consent, the caller supplies cuisine counts from this customer's completed orders.
     * An empty history gives the city's popular restaurants, including during recommendation outages.
     */
    public synchronized List<Restaurant> search(Filter filter, Map<String, Integer> cuisineHistory) {
        Comparator<Restaurant> rank = Comparator
                .comparingInt((Restaurant r) -> cuisineHistory.getOrDefault(r.cuisine(), 0)).reversed()
                .thenComparing(Comparator.comparingInt(Restaurant::recentOrders).reversed())
                .thenComparing(Restaurant::id);
        return restaurants.values().stream()
                .filter(r -> r.city().equals(filter.city()))
                .filter(r -> filter.cuisine() == null || r.cuisine().equalsIgnoreCase(filter.cuisine()))
                .filter(r -> r.rating() >= filter.minRating() && r.etaMinutes() <= filter.maxEtaMinutes())
                .filter(r -> menuOf(r.id()).values().stream()
                        .anyMatch(d -> d.available() && d.priceMinor() <= filter.maxPriceMinor()))
                .sorted(rank).toList();
    }

    public synchronized Quote quote(String restaurantId, List<Selection> cart, boolean allowPartial) {
        Map<String, Dish> menu = menuOf(restaurantId);
        List<Line> lines = new ArrayList<>();
        List<String> omitted = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Selection selection : cart) {
            if (!seen.add(selection.dishId())) throw new IllegalArgumentException("Duplicate cart line");
            Dish dish = menu.get(selection.dishId());
            if (dish == null) throw new IllegalArgumentException("Unknown dish: " + selection.dishId());
            if (!dish.available()) {
                if (!allowPartial) throw new IllegalStateException("Sold out: " + dish.id());
                omitted.add(dish.id());
                continue;
            }
            if (dish.priceMinor() != selection.acceptedUnitPrice()) {
                throw new IllegalStateException("New price requires customer confirmation: " + dish.id());
            }
            lines.add(new Line(dish, selection.quantity()));
        }
        if (lines.isEmpty()) throw new IllegalStateException("Cart has no available dishes");
        return new Quote(restaurants.get(restaurantId), lines, omitted);
    }

    private Map<String, Dish> menuOf(String restaurantId) {
        Map<String, Dish> menu = menus.get(restaurantId);
        if (menu == null) throw new IllegalArgumentException("Unknown restaurant: " + restaurantId);
        return menu;
    }

    private static void requireText(String... values) {
        for (String value : values) {
            if (value == null || value.isBlank()) throw new IllegalArgumentException("Expected nonempty text");
        }
    }
}

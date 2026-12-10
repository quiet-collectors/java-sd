package delivery.catalog;

import delivery.catalog.Catalog.Dish;
import delivery.catalog.Catalog.Filter;
import delivery.catalog.Catalog.Restaurant;
import delivery.catalog.Catalog.Selection;
import delivery.commerce.Commerce.Market;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class CatalogTest {
    private final Catalog catalog = new Catalog();

    @BeforeEach
    void setup() {
        add("grill", "Kazan", "grill", 4.8, 21, 50, 700);
        add("soup", "Kazan", "soups", 4.6, 30, 80, 500);
        add("other-city", "Moscow", "soups", 5.0, 15, 300, 400);
    }

    private void add(String id, String city, String cuisine, double stars, int eta, int popular, long price) {
        catalog.register(new Restaurant(id, city, Market.RU, cuisine, stars, eta, popular));
        catalog.publish(id, dish("main", price, true, 1));
    }

    private Dish dish(String id, long price, boolean available, long revision) {
        return new Dish(id, "Lunch", "Noodles and vegetables", "/images/noodles.jpg",
                Set.of("wheat"), price, available, revision);
    }

    @Test
    void searchCombinesFiltersAndDoesNotMixCitiesOrShowRestaurantsWithEmptyMenus() {
        assertEquals(List.of("grill"), ids(new Filter("Kazan", "GRILL", 4.8, 21, 700), Map.of()));
        assertTrue(ids(new Filter("Kazan", "grill", 4.8, 20, 700), Map.of()).isEmpty());
        assertTrue(ids(new Filter("Kazan", "grill", 4.8, 21, 699), Map.of()).isEmpty());
        assertTrue(ids(new Filter("Kazan", "grill", 4.9, 21, 700), Map.of()).isEmpty());
        catalog.publish("grill", dish("main", 700, false, 2));
        assertEquals(List.of("soup"), ids(new Filter("Kazan", null, 0, 40, 900), Map.of()));
    }

    private List<String> ids(Filter filter, Map<String, Integer> history) {
        return catalog.search(filter, history).stream().map(Restaurant::id).toList();
    }

    @Test
    void preferenceChangesRankingAndEmptyHistoryFallsBackToLocalPopularity() {
        var filter = new Filter("Kazan", null, 4.5, 35, 900);
        assertEquals(List.of("soup", "grill"), ids(filter, Map.of()));
        assertEquals(List.of("grill", "soup"), ids(filter, Map.of("grill", 3)));
    }

    @Test
    void staleMenuEventsCannotResurrectSoldOutDish() {
        var soldOut = dish("main", 700, false, 3);
        assertTrue(catalog.publish("grill", soldOut));
        assertFalse(catalog.publish("grill", dish("main", 700, true, 2)));
        assertFalse(catalog.publish("grill", soldOut));
        assertThrows(IllegalStateException.class, () -> catalog.publish("grill", dish("main", 700, true, 3)));
        assertTrue(catalog.menu("grill").isEmpty());
        assertTrue(catalog.publish("grill", dish("main", 700, true, 4)));
        assertEquals(Set.of("wheat"), catalog.menu("grill").get(0).allergens());
    }

    @Test
    void finalQuoteHonorsConsentRequiresAtLeastOneItemAndRechecksPrices() {
        catalog.publish("grill", dish("side", 200, false, 1));
        var cart = List.of(new Selection("main", 2, 700), new Selection("side", 1, 200));
        assertThrows(IllegalStateException.class, () -> catalog.quote("grill", cart, false));
        var quote = catalog.quote("grill", cart, true);
        assertEquals(List.of("side"), quote.omitted());
        assertEquals(2, quote.lines().get(0).quantity());
        assertThrows(IllegalStateException.class, () -> catalog.quote("grill", List.of(cart.get(1)), true));
        catalog.publish("grill", dish("main", 705, true, 2));
        assertThrows(IllegalStateException.class, () -> catalog.quote("grill", cart, true));
        assertEquals(700, quote.lines().get(0).dish().priceMinor());
    }
}

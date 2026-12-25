package dev.difme.offermate.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.difme.offermate.agent.Model.Offer;
import java.util.List;
import org.junit.jupiter.api.Test;

class PricingTest {
    static final Offer HDFC = new Offer("o1", "flipkart", "HDFC Bank", 10, 500_000, 1_500_000);
    static final Offer ICICI = new Offer("o2", "flipkart", "ICICI Bank", 10, 450_000, 1_000_000);

    @Test
    void theOffersDiscountRespectsItsMinimumAndCap() {
        assertEquals(0, Pricing.discount(HDFC, 1_499_999));
        assertEquals(150_000, Pricing.discount(HDFC, 1_500_000));
        assertEquals(500_000, Pricing.discount(HDFC, 9_000_000));
        assertEquals(HDFC, Pricing.best(List.of(ICICI, HDFC), 6_999_900));
        assertEquals(ICICI, Pricing.best(List.of(ICICI, HDFC), 1_200_000));
        assertNull(Pricing.best(List.of(ICICI, HDFC), 900_000));
    }

    @Test
    void theFeeIsATenthOfTheDiscountAndAtLeast49Rupees() {
        assertEquals(4_900, Pricing.fee(10_000));
        assertEquals(49_979, Pricing.fee(499_793));
    }

    /** For every price the shopper pays less than list, keeps at least half of d, and the exchange accepts it. */
    @Test
    void theRouteAlwaysSavesTheShopperMoney() {
        for (long list = 99_900; list <= 20_000_000; list += 7_919) {
            for (Offer o : List.of(HDFC, ICICI, new Offer("m", "meesho", "Axis Bank", 10, 20_000, 99_900))) {
                Pricing.Bounds b = Pricing.bounds(o, list, 0);
                if (b == null) continue;
                long exchanged = Math.round(list * (b.discountBps() / 10_000.0));
                assertEquals(exchanged, b.discountMinor());
                assertTrue(b.discountMinor() <= Pricing.discount(o, list));
                long pool = b.discountMinor() - b.feeMinor();
                assertTrue(b.maxYieldMinor() > 0 && b.maxYieldMinor() <= pool - 1, "within the exchange's Y_max");
                assertTrue(b.saveAtLeastMinor() * 2 >= b.discountMinor(), "keeps half of the discount");
                assertTrue(b.payAtMostMinor() < list);
                assertEquals(list, b.payAtMostMinor() + b.saveAtLeastMinor());
            }
        }
    }

    @Test
    void aDiscountTooSmallToShareIsNoRoute() {
        assertNull(Pricing.bounds(new Offer("x", "s", "B", 1, 4_000, 0), 400_000, 0));
        assertNull(Pricing.bounds(new Offer("x", "s", "B", 1, 9_800, 0), 980_000, 0), "₹98 off: ₹49 fee, ₹49 to the shopper");
    }

    @Test
    void rupeesUseIndianGrouping() {
        assertEquals("₹69,999", Pricing.rupees(6_999_900));
        assertEquals("₹1,23,456.50", Pricing.rupees(12_345_650));
        assertEquals("₹0.05", Pricing.rupees(5));
        assertEquals("₹999", Pricing.rupees(99_900));
        assertEquals("−₹1,000", Pricing.rupees(-100_000));
    }

    @Test
    void theAmountZScoreIsBoundedAndNeedsHistory() {
        assertEquals(0, Risk.z(List.of(100L, 200L), 10_000));
        assertEquals(0, Risk.z(List.of(100L, 100L, 100L), 100));
        assertEquals(10, Risk.z(List.of(100L, 100L, 100L), 101));
        assertEquals(2.0, Risk.z(List.of(100L, 200L, 300L), 400), 1e-9);      // mean 200, sample sd 100
        assertEquals(10, Risk.z(List.of(100L, 200L, 300L), 100_000));
    }

    @Test
    void aCouponCountsFromItsMinimumInItsCategoryAndUpToItsCap() {
        Model.Coupon pct = new Model.Coupon("c", "s", "TEN", 10, 50_000, 100_000, "Audio", true), flat = new Model.Coupon("f", "s", "FLAT", null, 20_000, 0, null, true);
        assertEquals(15_000, Pricing.couponOff(pct, 150_000, "Audio"));
        assertEquals(50_000, Pricing.couponOff(pct, 900_000, "Audio"));
        assertEquals(0, Pricing.couponOff(pct, 99_999, "Audio"));
        assertEquals(0, Pricing.couponOff(pct, 150_000, "Mobiles"));
        assertEquals(20_000, Pricing.couponOff(flat, 150_000, "Mobiles"));
        assertEquals(0, Pricing.couponOff(flat, 20_000, "Mobiles"), "never the whole price");
        assertEquals("only for Audio", Pricing.whyNot(pct, 200_000, "Home"));
        assertEquals("from ₹1,000", Pricing.whyNot(pct, 50_000, "Audio"));
        assertEquals("saves less", Pricing.whyNot(pct, 200_000, "Audio"));
    }

    /** Delivery is paid in full: it never earns a discount, and the shopper saves no more than without it. */
    @Test
    void deliveryIsChargedOnTopOfADiscountWorkedOutOnThePriceAlone() {
        for (long price = 1_500_000; price < 9_000_000; price += 77_777)
            for (long delivery : new long[] {1, 4_900, 99_900}) {
                Pricing.Bounds b = Pricing.bounds(HDFC, price, delivery);
                long d = Pricing.discount(HDFC, price);
                assertTrue(b.discountMinor() <= d && d - b.discountMinor() <= (price + delivery) / 10_000 + 1, "to the exchange's basis point");
                assertEquals(price + delivery, b.payAtMostMinor() + b.saveAtLeastMinor());
                assertEquals(b.discountMinor(), b.saveAtLeastMinor() + b.maxYieldMinor() + b.feeMinor());
            }
    }

    @Test
    void aShoppersLinkGoesWithTheOrderOnlyAsAPlainHttpsPage() {
        assertEquals("https://www.amazon.in/%E0%A4%98/dp/B0X1", Orders.asciiPage("https://www.amazon.in/\u0918/dp/B0X1"));
        for (String bad : new String[] {null, "http://www.amazon.in/dp/B0X1", "https://www.amazon.in/a b", "https://www.amazon.in/" + "x".repeat(2_000)})
            org.junit.jupiter.api.Assertions.assertNull(Orders.asciiPage(bad), bad);
    }
}

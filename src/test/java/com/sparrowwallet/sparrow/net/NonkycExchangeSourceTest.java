package com.sparrowwallet.sparrow.net;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sparrowwallet.tern.http.client.JSONUtils;
import org.apache.commons.lang3.time.DateUtils;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Calendar;
import java.util.Currency;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;

/**
 * NonKYC quotes this chain's coin (as XBT) against USDT and SHA256d BTC only, so USD is the one currency it offers.
 * Responses are parsed with the mapper the HTTP client uses.
 */
public class NonkycExchangeSourceTest {
    private static final Currency USD = Currency.getInstance("USD");
    private static final Currency EUR = Currency.getInstance("EUR");
    private static final ObjectMapper MAPPER = JSONUtils.getInstance().getObjectMapper();

    //From https://api.nonkyc.io/api/v2/market/candles?symbol=XBT%2FUSDT&resolution=1440&to=1796227566&countBack=3
    private static final String CANDLES = "{\"bars\":[" +
            "{\"time\":1795996800000,\"close\":200.25,\"open\":228.72,\"high\":230,\"low\":200,\"volume\":3270.92}," +
            "{\"time\":1796083200000,\"close\":178,\"open\":200,\"high\":200.67,\"low\":156,\"volume\":3531.915}," +
            "{\"time\":1796169600000,\"close\":170.2,\"open\":178,\"high\":178.63,\"low\":162,\"volume\":2401.463}],\"meta\":{\"noData\":false}}";

    @Test
    public void testOnlyUsdIsOffered() {
        Assertions.assertEquals(List.of(USD), ExchangeSource.NONKYC.getSupportedCurrencies());

        //Answered without a request, since there is nothing to ask for
        Assertions.assertNull(ExchangeSource.NONKYC.getExchangeRate(EUR));
        Assertions.assertTrue(ExchangeSource.NONKYC.getHistoricalExchangeRates(EUR, new Date(0), new Date()).isEmpty());
    }

    @Test
    public void testCurrentRateIsTodaysClose() throws Exception {
        ExchangeSource.NonkycCandles candles = MAPPER.readValue(CANDLES, ExchangeSource.NonkycCandles.class);
        Assertions.assertEquals(170.2, ExchangeSource.toCurrentRate(candles, Instant.parse("2026-12-02T16:00:00Z")));
    }

    @Test
    public void testCurrentRateIsRefusedOnceTradingStops() throws Exception {
        //The newest candle opened 2 Dec. Within three days it is used, after that the market is treated as halted
        ExchangeSource.NonkycCandles candles = MAPPER.readValue(CANDLES, ExchangeSource.NonkycCandles.class);
        Assertions.assertEquals(170.2, ExchangeSource.toCurrentRate(candles, Instant.parse("2026-12-05T00:00:00Z")));
        Assertions.assertNull(ExchangeSource.toCurrentRate(candles, Instant.parse("2026-12-05T00:00:01Z")));

        Assertions.assertNull(ExchangeSource.toCurrentRate(MAPPER.readValue("{\"bars\":[],\"meta\":{\"noData\":true}}", ExchangeSource.NonkycCandles.class), Instant.parse("2026-12-02T16:00:00Z")));
        Assertions.assertNull(ExchangeSource.toCurrentRate(MAPPER.readValue("{\"error\":{\"code\":2001,\"message\":\"Market not found\"}}", ExchangeSource.NonkycCandles.class), Instant.parse("2026-12-02T16:00:00Z")));
    }

    @Test
    public void testCandlesUrlNamesNoWalletDate() {
        //Only the day and the count go into the request, never a start time that would reveal the first transaction or a
        //time that would reveal the local clock. Every request on 2 Dec ends at midnight UTC on 3 Dec
        String expected = "https://api.nonkyc.io/api/v2/market/candles?symbol=XBT%2FUSDT&resolution=1440&to=1796256000&countBack=90";
        for(String time : new String[] {"2026-12-02T00:00:00Z", "2026-12-02T12:00:00Z", "2026-12-02T23:59:59Z"}) {
            Instant now = Instant.parse(time);
            Assertions.assertEquals(expected, ExchangeSource.getCandlesUrl(now, ExchangeSource.getCandlesLimit(now)), time);
        }
    }

    @Test
    public void testCandlesParseToDailyCloses() throws Exception {
        ExchangeSource.NonkycCandles candles = MAPPER.readValue(CANDLES, ExchangeSource.NonkycCandles.class);
        Date start = localMidnight(LocalDate.of(2026, 11, 30));
        Date end = localMidnight(LocalDate.of(2026, 12, 2));

        Map<Date, Double> rates = ExchangeSource.toDailyRates(candles, start, end);
        Assertions.assertEquals(3, rates.size());
        Assertions.assertEquals(200.25, rates.get(localMidnight(LocalDate.of(2026, 11, 30))));
        Assertions.assertEquals(170.2, rates.get(localMidnight(LocalDate.of(2026, 12, 2))));

        //Candles outside the requested range are left out
        Assertions.assertEquals(1, ExchangeSource.toDailyRates(candles, end, end).size());
    }

    @Test
    public void testCandlesAreKeyedByTheirUtcDateInEveryZone() throws Exception {
        //A candle opens at UTC midnight. West of UTC that instant falls on the previous local day, and truncating it
        //there would give a transaction on 1 Dec the close of 30 Nov's candle, or none at all
        ExchangeSource.NonkycCandles candles = MAPPER.readValue(CANDLES, ExchangeSource.NonkycCandles.class);
        TimeZone defaultZone = TimeZone.getDefault();
        try {
            for(String zone : new String[] {"America/Los_Angeles", "UTC", "Europe/Madrid", "Pacific/Auckland"}) {
                TimeZone.setDefault(TimeZone.getTimeZone(zone));
                Date txDate = Date.from(LocalDate.of(2026, 12, 1).atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant());
                Map<Date, Double> rates = ExchangeSource.toDailyRates(candles, localMidnight(LocalDate.of(2026, 11, 29)), localMidnight(LocalDate.of(2026, 12, 3)));

                Assertions.assertEquals(178.0, rates.get(DateUtils.truncate(txDate, Calendar.DAY_OF_MONTH)), zone);
            }
        } finally {
            TimeZone.setDefault(defaultZone);
        }
    }

    @Test
    public void testCandlesLimitCoversAllDataAndNothingElse() {
        //The count depends only on today, never on the wallet, so it cannot tell NonKYC when its first transaction was.
        //On 2 Dec 88 whole days have passed since 5 Sep, and 89 candles exist, 5 Sep to 2 Dec
        Assertions.assertEquals(90, ExchangeSource.getCandlesLimit(Instant.parse("2026-12-02T12:00:00Z")));
        Assertions.assertEquals(2, ExchangeSource.getCandlesLimit(Instant.parse("2026-09-05T08:00:00Z")));
    }

    @Test
    public void testOnlyFinitePositivePricesAreUsed() {
        Assertions.assertEquals(170.2, ExchangeSource.toValidRate(170.2));
        Assertions.assertNull(ExchangeSource.toValidRate(null));
        Assertions.assertNull(ExchangeSource.toValidRate(0.0));
        Assertions.assertNull(ExchangeSource.toValidRate(-1.0));
        Assertions.assertNull(ExchangeSource.toValidRate(Double.POSITIVE_INFINITY));
        Assertions.assertNull(ExchangeSource.toValidRate(Double.NaN));
        Assertions.assertNull(ExchangeSource.toValidRate(1.7e308));
        Assertions.assertNull(ExchangeSource.toValidRate(1e9));
    }

    @Test
    public void testInvalidPricesAreLeftOut() throws Exception {
        //1e400 does not fit in a double and parses as Infinity
        String candlesJson = "{\"bars\":[{\"time\":1795996800000,\"close\":1e400},{\"time\":1796083200000,\"close\":0},{\"time\":1796169600000,\"close\":170.2}]}";
        ExchangeSource.NonkycCandles candles = MAPPER.readValue(candlesJson, ExchangeSource.NonkycCandles.class);

        Map<Date, Double> rates = ExchangeSource.toDailyRates(candles, localMidnight(LocalDate.of(2026, 11, 30)), localMidnight(LocalDate.of(2026, 12, 2)));
        Assertions.assertEquals(Map.of(localMidnight(LocalDate.of(2026, 12, 2)), 170.2), rates);

        ExchangeSource.NonkycCandles infinite = MAPPER.readValue("{\"bars\":[{\"time\":1796169600000,\"close\":1e400}]}", ExchangeSource.NonkycCandles.class);
        Assertions.assertNull(ExchangeSource.toCurrentRate(infinite, Instant.parse("2026-12-02T16:00:00Z")));
    }

    private static Date localMidnight(LocalDate date) {
        return Date.from(date.atStartOfDay(ZoneId.systemDefault()).toInstant());
    }
}

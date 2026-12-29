package com.andrewcorp.webwallet.demo;

import static org.assertj.core.api.Assertions.assertThat;

import com.andrewcorp.webwallet.ledger.transaction.TransactionType;
import com.andrewcorp.webwallet.ledger.transaction.dto.TransactionRequest;
import java.io.InputStreamReader;
import java.io.Reader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;

/**
 * The operations of the heavy sandbox for every day it can be opened on. Which account pays a purchase depends on the
 * weekdays of the months filled, and the current month may have just begun: the standard wallet once came out below
 * zero on a few days of the year only, so every day of two years is checked, a leap day among them.
 */
class HeavyDemoLedgerTest {

    /** Two years, and the months around the day the test runs on: the integration tests open sandboxes then. */
    private static List<LocalDate> days() {
        LocalDate now = LocalDate.now();
        return Stream.concat(
                        LocalDate.of(2026, 12, 1).datesUntil(LocalDate.of(2029, 1, 1)),
                        now.minusDays(2).datesUntil(now.plusDays(60)))
                .distinct()
                .toList();
    }

    @Test
    void noAccountIsBelowWhatItMayHoldAtTheEndOfAnyDay() {
        for (LocalDate today : days()) {
            Map<HeavyDemoAccount, BigDecimal> balances = new EnumMap<>(HeavyDemoAccount.class);
            for (HeavyDemoAccount account : HeavyDemoAccount.values()) {
                balances.put(account, account.openingBalance());
            }
            List<TransactionRequest> operations = operations(today);
            for (int i = 0; i < operations.size(); i++) {
                TransactionRequest operation = operations.get(i);
                BigDecimal change = operation.type() == TransactionType.INCOME
                        ? operation.amount()
                        : operation.amount().negate();
                balances.merge(account(operation.accountId()), change, BigDecimal::add);
                if (operation.toAccountId() != null) {
                    balances.merge(account(operation.toAccountId()), operation.toAmount(), BigDecimal::add);
                }
                boolean endOfDay = i == operations.size() - 1
                        || !operations.get(i + 1).date().equals(operation.date());
                if (endOfDay) {
                    for (HeavyDemoAccount account : HeavyDemoAccount.values()) {
                        if (account.lowestBalance() != null) {
                            assertThat(balances.get(account))
                                    .as("%s at the end of %s, opened on %s", account, operation.date(), today)
                                    .isGreaterThanOrEqualTo(account.lowestBalance());
                        }
                    }
                }
            }
            assertThat(balances.get(HeavyDemoAccount.CREDIT))
                    .as("the credit card owes money, opened on %s", today)
                    .isNegative();
            assertThat(balances.get(HeavyDemoAccount.OLD)).isZero();
            // Taras owes 5000 and Olena 1000, Iryna is owed 10000, Marko has settled: a transfer skipped for want of
            // money would turn one of them into another story
            assertThat(balances.get(HeavyDemoAccount.DEBTS))
                    .as("the debts, opened on %s", today)
                    .isEqualByComparingTo("-4000");
        }
    }

    @Test
    void everyDayHasTheVolumeAndTheRangeOfAmounts() {
        for (LocalDate today : days()) {
            List<TransactionRequest> operations = operations(today);

            assertThat(operations).as("opened on %s", today).hasSizeBetween(800, 1300);
            assertThat(operations)
                    .extracting(TransactionRequest::date)
                    .as("the oldest first, opened on %s", today)
                    .isSorted();
            assertThat(operations.get(operations.size() - 1).date())
                    .as("none in the future")
                    .isBeforeOrEqualTo(today);
            assertThat(operations.get(0).date())
                    .as("more than twelve months of history")
                    .isBeforeOrEqualTo(today.minusMonths(13));
            assertThat(operations)
                    .extracting(TransactionRequest::amount)
                    .as("opened on %s", today)
                    .contains(HeavyDemoLedger.SMALLEST, HeavyDemoLedger.LARGEST)
                    .allMatch(amount -> amount.compareTo(HeavyDemoLedger.SMALLEST) >= 0
                            && amount.compareTo(HeavyDemoLedger.LARGEST) <= 0);
            assertThat(operations)
                    .filteredOn(operation -> operation.type() == TransactionType.TRANSFER)
                    .as("transfers between own accounts, opened on %s", today)
                    .hasSizeGreaterThan(100);
        }
    }

    @Test
    void theCurrentMonthHasItsCasesFromItsFirstDay() {
        Keys keys = new Keys();
        for (LocalDate today : days()) {
            LocalDate monthStart = today.withDayOfMonth(1);
            List<TransactionRequest> thisMonth = HeavyDemoLedger.operations(today, keys).stream()
                    .filter(operation -> !operation.date().isBefore(monthStart))
                    .toList();

            assertThat(thisMonth)
                    .filteredOn(operation -> operation.type() == TransactionType.EXPENSE
                            && operation.categoryId() == null
                            && operation.splits() == null
                            && !Boolean.TRUE.equals(operation.adjustment()))
                    .as("expenses without a category, opened on %s", today)
                    .hasSizeGreaterThanOrEqualTo(30)
                    .as("none has a round amount a planned payment could take for its own, opened on %s", today)
                    .allMatch(
                            operation -> operation.amount().stripTrailingZeros().scale() > 0);
            for (String overspent : List.of("clothing", "restaurants", "carService")) {
                assertThat(spent(thisMonth, keys.category(overspent)))
                        .as("%s is over its envelope, opened on %s", overspent, today)
                        .isGreaterThan(BigDecimal.valueOf(HeavyDemoLedger.PLAN.get(overspent)));
            }
            for (String untouched : List.of("repairs", "education", "travel")) {
                assertThat(HeavyDemoLedger.PLAN.get(untouched)).isPositive();
                assertThat(spent(thisMonth, keys.category(untouched)))
                        .as("%s is untouched, opened on %s", untouched, today)
                        .isZero();
            }
        }
    }

    @Test
    void sandboxesOfOneDayAreTheSame() {
        LocalDate today = LocalDate.of(2027, 3, 14);

        assertThat(operations(today)).isEqualTo(operations(today));
        assertThat(operations(today)).isNotEqualTo(operations(today.plusDays(1)));
    }

    /** As long as a row of a list is expected to fit: 35 to 40 characters. */
    @ParameterizedTest
    @ValueSource(strings = {"messages.properties", "messages_uk.properties"})
    void someNamesFillARowInBothLanguages(String file) throws Exception {
        Properties messages = load(file);

        assertThat(Stream.of(HeavyDemoAccount.values()).map(account -> messages.getProperty(account.nameKey())))
                .doesNotContainNull()
                .filteredOn(HeavyDemoLedgerTest::fillsARow)
                .hasSizeGreaterThanOrEqualTo(2);
        assertThat(messages.stringPropertyNames().stream()
                        .filter(key -> key.startsWith("demo.heavy.category."))
                        .map(messages::getProperty))
                .filteredOn(HeavyDemoLedgerTest::fillsARow)
                .hasSizeGreaterThanOrEqualTo(2);
    }

    private static boolean fillsARow(String name) {
        return name.length() >= 35 && name.length() <= 40;
    }

    private static List<TransactionRequest> operations(LocalDate today) {
        return HeavyDemoLedger.operations(today, new Keys());
    }

    private static HeavyDemoAccount account(Long id) {
        return HeavyDemoAccount.values()[id.intValue()];
    }

    /** What the category got in expenses, its parts of split operations included. */
    private static BigDecimal spent(List<TransactionRequest> operations, Long categoryId) {
        BigDecimal whole = operations.stream()
                .filter(operation -> operation.type() == TransactionType.EXPENSE
                        && Objects.equals(operation.categoryId(), categoryId))
                .map(TransactionRequest::amount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal parts = operations.stream()
                .filter(operation -> operation.splits() != null)
                .flatMap(operation -> operation.splits().stream())
                .filter(split -> Objects.equals(split.categoryId(), categoryId))
                .map(TransactionRequest.SplitRequest::amount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        return whole.add(parts);
    }

    private static Properties load(String name) throws Exception {
        Properties properties = new Properties();
        try (Reader reader =
                new InputStreamReader(new ClassPathResource(name).getInputStream(), StandardCharsets.UTF_8)) {
            properties.load(reader);
        }
        return properties;
    }

    /**
     * Ids made up for the keys: an account is its place in the list, a category or a tag gets the next number when it
     * is first asked for. A text must exist in the messages, so that a key mistyped in the ledger fails here.
     */
    private static final class Keys implements HeavyDemoLedger.Catalog {

        private static final Properties MESSAGES;

        static {
            try {
                MESSAGES = load("messages.properties");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        private final Map<String, Long> categories = new HashMap<>();
        private final Map<String, Long> tags = new HashMap<>();

        @Override
        public Long account(HeavyDemoAccount account) {
            return (long) account.ordinal();
        }

        @Override
        public Long category(String key) {
            return categories.computeIfAbsent(key, added -> categories.size() + 1L);
        }

        @Override
        public Long tag(String key) {
            return tags.computeIfAbsent(key, added -> tags.size() + 1L);
        }

        @Override
        public String text(String key) {
            String text = MESSAGES.getProperty(key);
            assertThat(text).as(key).isNotNull();
            return text;
        }
    }
}

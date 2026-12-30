package com.andrewcorp.webwallet.demo;

import static com.andrewcorp.webwallet.demo.HeavyDemoAccount.BENEFITS;
import static com.andrewcorp.webwallet.demo.HeavyDemoAccount.CARD;
import static com.andrewcorp.webwallet.demo.HeavyDemoAccount.CASH;
import static com.andrewcorp.webwallet.demo.HeavyDemoAccount.CASH_EUR;
import static com.andrewcorp.webwallet.demo.HeavyDemoAccount.CASH_USD;
import static com.andrewcorp.webwallet.demo.HeavyDemoAccount.CREDIT;
import static com.andrewcorp.webwallet.demo.HeavyDemoAccount.DEBTS;
import static com.andrewcorp.webwallet.demo.HeavyDemoAccount.DEPOSIT;
import static com.andrewcorp.webwallet.demo.HeavyDemoAccount.DEPOSIT_USD;
import static com.andrewcorp.webwallet.demo.HeavyDemoAccount.DEPOSIT_WINTER;
import static com.andrewcorp.webwallet.demo.HeavyDemoAccount.EUR;
import static com.andrewcorp.webwallet.demo.HeavyDemoAccount.FOP;
import static com.andrewcorp.webwallet.demo.HeavyDemoAccount.INSTALMENT;
import static com.andrewcorp.webwallet.demo.HeavyDemoAccount.JAR_ITALY;
import static com.andrewcorp.webwallet.demo.HeavyDemoAccount.JAR_KITCHEN;
import static com.andrewcorp.webwallet.demo.HeavyDemoAccount.JAR_VACATION;
import static com.andrewcorp.webwallet.demo.HeavyDemoAccount.LOAN;
import static com.andrewcorp.webwallet.demo.HeavyDemoAccount.OLD;
import static com.andrewcorp.webwallet.demo.HeavyDemoAccount.USD;
import static com.andrewcorp.webwallet.demo.HeavyDemoAccount.WHITE;

import com.andrewcorp.webwallet.ledger.transaction.TransactionType;
import com.andrewcorp.webwallet.ledger.transaction.dto.TransactionRequest;
import com.andrewcorp.webwallet.ledger.transaction.dto.TransactionRequest.SplitRequest;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

/**
 * The operations of the heavy demo sandbox: thirteen months and the current one, about a thousand of them.
 *
 * <p>Dates are relative to today and amounts come from a seeded random, so every sandbox opened on the same day is the
 * same. The operations are made day by day in order and an account pays only what it holds (see {@link #payer}), so
 * no account with the user's own money is below zero at the end of any day of the history, whatever the day the
 * sandbox is opened on. Nothing here touches the database: the accounts, categories and tags are named by their keys
 * and the {@link Catalog} of the sandbox being filled turns them into ids.
 */
final class HeavyDemoLedger {

    /** The largest and the smallest amount a screen has to fit. */
    static final BigDecimal LARGEST = new BigDecimal("1234567.89");

    static final BigDecimal SMALLEST = new BigDecimal("0.01");

    /** Operations of the current month left without a category, as after an import nobody has sorted yet. */
    static final int UNCATEGORISED = 34;

    /**
     * The plan of the month by category key, in hryvnias. Clothing, restaurants and car service are overspent by the
     * operations of the first day of the month; repairs, education and travel have no operations in the current month
     * and stay untouched. Salary and business income are the income expected.
     */
    static final Map<String, Integer> PLAN = Map.ofEntries(
            Map.entry("groceries", 14000),
            Map.entry("restaurants", 1500),
            Map.entry("rent", 18000),
            Map.entry("utilities", 4500),
            Map.entry("repairs", 5000),
            Map.entry("publicTransport", 300),
            Map.entry("taxi", 1500),
            Map.entry("fuel", 2500),
            Map.entry("health", 2500),
            Map.entry("clothing", 2000),
            Map.entry("household", 3000),
            Map.entry("entertainment", 1200),
            Map.entry("subscriptions", 800),
            Map.entry("education", 2400),
            Map.entry("pets", 900),
            Map.entry("donations", 1000),
            Map.entry("fees", 2000),
            Map.entry("kindergarten", 6500),
            Map.entry("toys", 1000),
            Map.entry("carService", 1000),
            Map.entry("parking", 600),
            Map.entry("travel", 10000),
            Map.entry("business", 1500),
            Map.entry("salary", 64000),
            Map.entry("businessIncome", 55000));

    private static final int MONTHS_BACK = 13;
    private static final long SEED = 20261229L;
    private static final BigDecimal SALARY = new BigDecimal("32000");

    /** Payees as a bank statement names them: nothing the user would recognise at once. */
    private static final List<String> STATEMENT_PAYEES = List.of(
            "LIQPAY*INTERNET SHOP",
            "Apple.com/bill",
            "Google *Services",
            "Нова пошта",
            "Glovo",
            "EasyPay",
            "OLX",
            "Prom.ua",
            "IKEA",
            "АЗС",
            "Bolt");

    /** What the operations refer to by key: the sandbox being filled knows the ids and the language. */
    interface Catalog {

        Long account(HeavyDemoAccount account);

        /** @param key of a default category, as after {@code category.default.}, or of one the sandbox adds */
        Long category(String key);

        Long tag(String key);

        /** A text of the messages in the language of the sandbox. */
        String text(String key);
    }

    private final LocalDate today;
    private final LocalDate thisMonth;
    private final Catalog catalog;
    private final Random random = new Random(SEED);
    private final List<TransactionRequest> operations = new ArrayList<>();
    /** What every account holds after the operations made so far, in its currency. */
    private final Map<HeavyDemoAccount, BigDecimal> balances = new EnumMap<>(HeavyDemoAccount.class);

    private HeavyDemoLedger(LocalDate today, Catalog catalog) {
        this.today = today;
        this.thisMonth = today.withDayOfMonth(1);
        this.catalog = catalog;
        for (HeavyDemoAccount account : HeavyDemoAccount.values()) {
            balances.put(account, account.openingBalance());
        }
    }

    /** The operations of a sandbox opened today, the oldest first. */
    static List<TransactionRequest> operations(LocalDate today, Catalog catalog) {
        HeavyDemoLedger ledger = new HeavyDemoLedger(today, catalog);
        LocalDate start = today.minusMonths(MONTHS_BACK).withDayOfMonth(1);
        // The salary came to another card once
        ledger.income(start, OLD, new BigDecimal("21300"), "salary", ledger.payee("employer"), null);
        ledger.transfer(start, OLD, CARD, new BigDecimal("21300"), null, null, null);
        for (LocalDate day = start; !day.isAfter(today); day = day.plusDays(1)) {
            ledger.regularPayments(day);
            ledger.everydaySpending(day);
            ledger.occasions(day);
            if (!day.isBefore(ledger.thisMonth)) {
                ledger.currentMonth(day);
            }
        }
        return ledger.operations;
    }

    /** What comes and goes on the same day of every month. */
    private void regularPayments(LocalDate day) {
        int month = day.getMonthValue();
        String bank = payee("bank");
        switch (day.getDayOfMonth()) {
            case 1 -> {
                income(day, BENEFITS, money(860), "otherIncome", payee("benefit"), null);
                expense(day, CARD, money(18000), "rent", payee("landlord"));
                transfer(day, CARD, WHITE, money(4500), null, null, null);
            }
            case 2 -> expense(day, CARD, money(6500), "kindergarten", payee("kindergarten"), null, "family");
            case 3 -> transfer(day, CARD, CASH, money(3000), null, null, null);
            case 4 -> {
                expense(day, CARD, money(1100), "health", payee("gym"));
                // The course is paid once a quarter and never this month: its envelope stays untouched
                if (month % 3 == 1 && day.isBefore(thisMonth)) {
                    expense(day, CARD, money(4800), "education", payee("school"));
                }
            }
            case 5, 20 -> income(day, CARD, SALARY, "salary", payee("employer"), null, "work");
            case 6 -> transfer(day, CARD, DEPOSIT, money(15000), null, null, null);
            case 7 -> {
                transfer(day, CARD, JAR_VACATION, money(3000), null, null, null);
                transfer(day, CARD, JAR_KITCHEN, money(4000), null, null, null);
            }
            case 8 -> expense(day, WHITE, whole(350, 900), "pets", "Zoo Market");
            case 9 -> {
                transfer(day, CARD, LOAN, money(9500), null, bank, null);
                expense(day, CARD, whole(1700, 1900), "fees", bank);
            }
            case 10 -> {
                expense(day, CARD, cents(1800, 3200), "utilities", "ДТЕК");
                expense(day, CARD, cents(180, 290), "utilities", "Київводоканал");
                expense(day, WHITE, money(249), "subscriptions", "Netflix", null, "online");
                expense(day, WHITE, money(169), "subscriptions", "Spotify", null, "online");
                expense(day, WHITE, money(149), "subscriptions", "YouTube Premium", null, "online");
            }
            case 11 -> income(day, FOP, money(45000), "businessIncome", payee("clientAlpha"), null, "work");
            case 12 -> {
                expense(day, CARD, money(350), "utilities", "Київстар");
                expense(day, CARD, money(300), "utilities", "Воля");
            }
            case 13 -> weeklyShop(day);
            case 14 -> expense(day, FOP, money(1500), "business", payee("bookkeeper"), null, "work");
            case 15 -> {
                transfer(day, FOP, CARD, money(45000), null, null, null);
                expense(day, CARD, cents(1500, 2500), "fuel", "WOG");
            }
            case 16 -> expense(day, CARD, whole(250, 600), "parking", payee("carWash"));
            case 17 -> expense(day, WHITE, whole(300, 1500), "toys", payee("toys"), null, "family");
            case 18 -> {
                if (month % 2 == 0) {
                    expense(day, CREDIT, whole(1200, 3500), "clothing", "Puma");
                }
            }
            case 19 -> {
                transfer(day, EUR, JAR_ITALY, money(75), null, null, null);
                if (month % 3 == 1) {
                    expense(day, FOP, money(7800), "fees", payee("tax"), null, "work");
                }
            }
            case 21 -> buyCurrency(day, month);
            case 22 -> expense(day, BENEFITS, cents(300, 900), "health", payee("pharmacy"));
            case 23 -> {
                BigDecimal invoice = money(8000 + 500 * random.nextInt(25));
                income(day, FOP, invoice, "businessIncome", payee("clientBeta"), null, "work");
            }
            case 24 -> repay(day, INSTALMENT, 2500);
            case 25 -> repay(day, CREDIT, 4500);
            case 26 -> {
                income(day, DEPOSIT, cents(12300, 12600), "interest", bank, null);
                income(day, DEPOSIT_USD, new BigDecimal("12.50"), "interest", bank, null);
            }
            case 27 -> income(day, CARD, cents(85, 240), "cashback", bank, null);
            case 28 -> expense(day, CARD, money(500), "donations", payee("charity"));
            default -> {}
        }
    }

    /** Groceries, coffee, lunches, transport and the rest of an ordinary week. */
    private void everydaySpending(LocalDate day) {
        DayOfWeek dow = day.getDayOfWeek();
        boolean weekday = dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY;
        if (dow == DayOfWeek.MONDAY
                || dow == DayOfWeek.SATURDAY
                || (dow == DayOfWeek.WEDNESDAY && random.nextBoolean())) {
            groceries(day, dow);
        }
        if (weekday && random.nextInt(4) == 0) {
            expense(day, WHITE, money(65 + 5 * random.nextInt(15)), "restaurants", payee("coffee"));
        }
        if (dow == DayOfWeek.FRIDAY) {
            String place = pick("Milk Bar", "Пузата хата", "Mafia");
            String comment = random.nextInt(3) == 0 ? catalog.text("demo.comment.lunch") : null;
            expense(day, CARD, cents(400, 1400), "restaurants", place, comment);
        }
        if (weekday && random.nextInt(5) == 0) {
            expense(day, CARD, money(8), "publicTransport", "Київ Цифровий");
        }
        if (random.nextInt(10) == 0) {
            String[] forWork = random.nextInt(4) == 0 ? new String[] {"work", "reimbursed"} : new String[0];
            expense(day, CREDIT, whole(150, 450), "taxi", pick("Uber", "Bolt"), null, forWork);
        }
        if (random.nextInt(12) == 0) {
            expense(day, CREDIT, cents(200, 2800), "household", "Rozetka", null, "online");
        }
        if (dow == DayOfWeek.SUNDAY && random.nextInt(3) == 0) {
            expense(day, CARD, whole(300, 700), "entertainment", "Multiplex", null, "family");
        }
        if (random.nextInt(20) == 0) {
            BigDecimal price = new BigDecimal(pick("4.99", "9.99", "14.99", "59.99"));
            expense(day, USD, price, "subscriptions", pick("Steam", "App Store", "Patreon"), null, "online");
        }
        if (random.nextInt(30) == 0) {
            // Priced in dollars, charged in hryvnias
            BigDecimal price = new BigDecimal("20.99");
            BigDecimal charged = price.multiply(cents(41, 43)).setScale(2, RoundingMode.HALF_UP);
            spend(
                    day,
                    CARD,
                    charged,
                    operation -> operation
                            .original(price, "USD")
                            .category(catalog.category("subscriptions"))
                            .payeeName("Adobe")
                            .tags(tags("online", "work")));
        }
    }

    private void groceries(LocalDate day, DayOfWeek dow) {
        BigDecimal sum = cents(250, 1600);
        if (dow == DayOfWeek.SATURDAY && random.nextBoolean()) {
            expense(day, CASH, sum, "groceries", payee("market"));
            return;
        }
        HeavyDemoAccount account = switch (random.nextInt(4)) {
            case 0 -> CASH;
            case 1 -> WHITE;
            default -> CARD;
        };
        expense(day, account, sum, "groceries", pick("Сільпо", "АТБ", "Novus", "Фора"));
    }

    /** One receipt over two categories. */
    private void weeklyShop(LocalDate day) {
        BigDecimal food = cents(1200, 2600);
        BigDecimal home = cents(300, 900);
        BigDecimal total = food.add(home);
        HeavyDemoAccount payer = payer(CARD, total);
        if (payer == null) {
            return;
        }
        balances.merge(payer, total.negate(), BigDecimal::add);
        operations.add(new TransactionRequest(
                TransactionType.EXPENSE,
                day,
                catalog.account(payer),
                total,
                null,
                null,
                null,
                null,
                null,
                List.of(
                        new SplitRequest(catalog.category("groceries"), food, null),
                        new SplitRequest(catalog.category("household"), home, heavy("comment.cleaning"))),
                null,
                "Ашан",
                heavy("comment.weeklyShop"),
                tags("family"),
                null));
    }

    /** Dollars every month and euros once a quarter, at the rate of the day. */
    private void buyCurrency(LocalDate day, int month) {
        String comment = heavy("comment.currency");
        BigDecimal dollars = money(200);
        transfer(day, CARD, USD, dollars.multiply(cents(41, 43)), dollars, null, comment);
        if (month % 3 == 0) {
            BigDecimal euros = money(150);
            transfer(day, CARD, EUR, euros.multiply(cents(44, 47)), euros, null, comment);
        }
    }

    /** Pays off a part of what a credit card owes. */
    private void repay(LocalDate day, HeavyDemoAccount creditCard, int most) {
        BigDecimal payment = balances.get(creditCard).negate().min(money(most));
        if (payment.signum() > 0) {
            transfer(day, CARD, creditCard, payment, null, payee("bank"), null);
        }
    }

    /**
     * What happened once: debts, a trip, a renovation, the two amounts at the ends of the range. They are counted back
     * from today, so the largest and the smallest amount are in the last two days, on the first page of the feed.
     */
    private void occasions(LocalDate day) {
        int ago = (int) ChronoUnit.DAYS.between(day, today);
        String olena = catalog.text("demo.person");
        String taras = heavy("person.taras");
        String iryna = heavy("person.iryna");
        String marko = heavy("person.marko");
        String builder = payee("builder");
        switch (ago) {
            case 300 -> {
                BigDecimal refund = new BigDecimal("12345.67");
                income(day, CARD, refund, "otherIncome", payee("tax"), heavy("comment.taxRefund"));
            }
            case 210 -> {
                BigDecimal fridge = new BigDecimal("29999.00");
                expense(day, INSTALMENT, fridge, "household", "Comfy", heavy("comment.fridge"), "kitchen");
            }
            // Borrowed from Iryna and a part repaid: the user owes her
            case 200 -> transfer(day, DEBTS, CARD, money(15000), null, iryna, null);
            case 120 -> transfer(day, CARD, DEBTS, money(5000), null, iryna, null);
            case 180 -> {
                BigDecimal tiles = new BigDecimal("18500.00");
                expense(day, CARD, tiles, "repairs", builder, heavy("comment.kitchenTiles"), "kitchen");
            }
            case 170 -> expense(day, CARD, new BigDecimal("7260.40"), "repairs", builder, null, "kitchen");
            // A week abroad, paid from the vacation jar and the euro accounts
            case 153 -> transfer(day, JAR_VACATION, CARD, money(12000), null, null, null);
            case 152 -> {
                BigDecimal flights = new BigDecimal("14860.00");
                expense(day, CARD, flights, "travel", payee("airline"), heavy("comment.flights"), "vacation");
            }
            case 150 -> {
                BigDecimal hotel = new BigDecimal("630.00");
                expense(day, EUR, hotel, "travel", payee("hotel"), heavy("comment.hotel"), "vacation");
            }
            case 144, 145, 146, 147, 148, 149 -> {
                expense(day, EUR, cents(25, 80), "restaurants", payee("trattoria"), null, "vacation");
                if (ago % 2 == 0) {
                    expense(day, CASH_EUR, whole(12, 30), "entertainment", payee("museum"), null, "vacation");
                }
            }
            case 100 -> expense(day, CARD, new BigDecimal("9870.45"), "carService", payee("insurer"));
            // Lent to Taras and not returned yet: he owes the user
            case 95 -> transfer(day, CARD, DEBTS, money(5000), null, taras, null);
            case 90 ->
                spend(
                        day,
                        CASH,
                        new BigDecimal("37.50"),
                        operation -> operation.adjustment(true).comment(heavy("comment.adjustment")));
            case 85 -> transfer(day, CASH_USD, CASH, money(300), new BigDecimal("12450"), null, null);
            case 75 -> income(day, CASH, money(5000), "gifts", null, null, "gifts");
            // Lent to Marko and returned in full: a settled debt
            case 60 -> transfer(day, CARD, DEBTS, money(3000), null, marko, null);
            case 45 -> transfer(day, DEBTS, CARD, money(3000), null, marko, null);
            case 50 -> income(day, CREDIT, new BigDecimal("1299.00"), "clothing", "Puma", heavy("comment.refund"));
            // Lent to Olena from the wallet, half of it returned
            case 40 -> transfer(day, payer(CASH, money(2000)), DEBTS, money(2000), null, olena, null);
            case 12 -> transfer(day, DEBTS, CASH, money(1000), null, olena, null);
            case 33 -> expense(day, CARD, money(1500), "donations", null, catalog.text("demo.comment.gift"), "gifts");
            case 20 -> expense(day, USD, new BigDecimal("49.99"), "subscriptions", "Steam", null, "online");
            case 2 -> transfer(day, DEPOSIT, DEPOSIT_WINTER, LARGEST, null, payee("bank"), heavy("comment.rollover"));
            case 1 -> income(day, CARD, SMALLEST, "interest", payee("bank"), heavy("comment.interest"));
            default -> {}
        }
    }

    /**
     * What the current month needs whatever the day the sandbox is opened on: three envelopes overspent on its first
     * day, and the operations without a category spread over the days that have passed, none in the future.
     */
    private void currentMonth(LocalDate day) {
        if (day.equals(thisMonth)) {
            expense(day, CREDIT, new BigDecimal("4799.00"), "clothing", "Intertop");
            BigDecimal dinner = new BigDecimal("1890.50");
            expense(day, CARD, dinner, "restaurants", "Mafia", heavy("comment.birthday"), "family");
            expense(day, CARD, new BigDecimal("3450.00"), "carService", payee("garage"));
        }
        for (int i = 0; i < UNCATEGORISED; i++) {
            if (thisMonth.plusDays(i % today.getDayOfMonth()).equals(day)) {
                uncategorised(day, i);
            }
        }
    }

    private void uncategorised(LocalDate day, int index) {
        List<String> names = Stream.concat(
                        STATEMENT_PAYEES.stream(),
                        Stream.of("terminal", "shop24", "parkingMeter", "cardTransfer")
                                .map(this::payee))
                .toList();
        // Every seventh has no payee either, every fifth a comment that does not help
        String payee = index % 7 == 6 ? null : names.get(index % names.size());
        String comment = index % 5 == 4 ? heavy("comment.unknown") : null;
        if (index % 12 == 11) {
            income(day, CARD, whole(200, 5000), null, payee("cardTopUp"), comment);
        } else {
            // Never a round amount: a planned payment of a round amount would take such an operation for its own
            BigDecimal amount = whole(15, 899).add(BigDecimal.valueOf(1 + random.nextInt(99), 2));
            expense(day, index % 3 == 0 ? WHITE : CARD, amount, null, payee, comment);
        }
    }

    private void expense(LocalDate date, HeavyDemoAccount account, BigDecimal amount, String category, String payee) {
        expense(date, account, amount, category, payee, null);
    }

    /** @param category the key of the category; none leaves the operation without one */
    private void expense(
            LocalDate date,
            HeavyDemoAccount account,
            BigDecimal amount,
            String category,
            String payee,
            String comment,
            String... tagKeys) {
        spend(
                date,
                account,
                amount,
                operation -> operation
                        .category(category == null ? null : catalog.category(category))
                        .payeeName(payee)
                        .comment(comment)
                        .tags(tags(tagKeys)));
    }

    /** An expense of the account, or of the account that can pay it, see {@link #payer}; skipped when none can. */
    private void spend(
            LocalDate date,
            HeavyDemoAccount account,
            BigDecimal amount,
            UnaryOperator<TransactionRequest.Builder> details) {
        HeavyDemoAccount payer = payer(account, amount);
        if (payer == null) {
            return;
        }
        balances.merge(payer, amount.negate(), BigDecimal::add);
        operations.add(
                details.apply(TransactionRequest.of(TransactionType.EXPENSE, date, catalog.account(payer), amount))
                        .build());
    }

    private void income(
            LocalDate date,
            HeavyDemoAccount account,
            BigDecimal amount,
            String category,
            String payee,
            String comment,
            String... tagKeys) {
        balances.merge(account, amount, BigDecimal::add);
        operations.add(TransactionRequest.of(TransactionType.INCOME, date, catalog.account(account), amount)
                .category(category == null ? null : catalog.category(category))
                .payeeName(payee)
                .comment(comment)
                .tags(tags(tagKeys))
                .build());
    }

    /**
     * A transfer, skipped when the account it comes from does not hold the amount.
     *
     * @param from     none skips the transfer too
     * @param toAmount what arrives, in the currency of the receiving account; none within one currency
     * @param payee    the person of a debt, or the bank of a loan
     */
    private void transfer(
            LocalDate date,
            HeavyDemoAccount from,
            HeavyDemoAccount to,
            BigDecimal amount,
            BigDecimal toAmount,
            String payee,
            String comment) {
        if (from == null || !covers(from, amount)) {
            return;
        }
        BigDecimal sent = amount.setScale(2, RoundingMode.HALF_UP);
        BigDecimal received = toAmount == null ? sent : toAmount;
        balances.merge(from, sent.negate(), BigDecimal::add);
        balances.merge(to, received, BigDecimal::add);
        operations.add(TransactionRequest.of(TransactionType.TRANSFER, date, catalog.account(from), sent)
                .to(catalog.account(to), received)
                .payeeName(payee)
                .comment(comment)
                .build());
    }

    /**
     * The account that pays the amount: the one asked when it holds the money (or, a credit card, has the limit for
     * it), otherwise the main card for a purchase in hryvnias, otherwise none. Which purchases fall on which account
     * depends on the weekdays of the months filled, so a fixed opening balance cannot promise that an account is never
     * below zero; this does.
     */
    private HeavyDemoAccount payer(HeavyDemoAccount account, BigDecimal amount) {
        if (covers(account, amount)) {
            return account;
        }
        return account.currency().equals(CARD.currency()) && covers(CARD, amount) ? CARD : null;
    }

    private boolean covers(HeavyDemoAccount account, BigDecimal amount) {
        BigDecimal lowest = account.lowestBalance();
        return lowest == null || balances.get(account).subtract(amount).compareTo(lowest) >= 0;
    }

    private List<Long> tags(String... keys) {
        return keys.length == 0 ? null : Stream.of(keys).map(catalog::tag).toList();
    }

    private String pick(String... options) {
        return options[random.nextInt(options.length)];
    }

    /** A whole amount between the bounds. */
    private BigDecimal whole(int min, int max) {
        return money(min + random.nextInt(max - min + 1));
    }

    /** An amount with kopecks between the bounds. */
    private BigDecimal cents(int min, int max) {
        return BigDecimal.valueOf(min * 100L + random.nextInt((max - min) * 100 + 1), 2);
    }

    private String heavy(String key) {
        return catalog.text("demo.heavy." + key);
    }

    private String payee(String key) {
        return heavy("payee." + key);
    }

    /** A whole amount, in the currency of the account it is for. */
    private static BigDecimal money(int amount) {
        return BigDecimal.valueOf(amount);
    }
}

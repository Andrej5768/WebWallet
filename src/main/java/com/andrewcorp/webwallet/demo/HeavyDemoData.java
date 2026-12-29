package com.andrewcorp.webwallet.demo;

import static com.andrewcorp.webwallet.demo.HeavyDemoAccount.CARD;
import static com.andrewcorp.webwallet.demo.HeavyDemoAccount.CASH;
import static com.andrewcorp.webwallet.demo.HeavyDemoAccount.DEPOSIT;
import static com.andrewcorp.webwallet.demo.HeavyDemoAccount.FOP;
import static com.andrewcorp.webwallet.demo.HeavyDemoAccount.JAR_ITALY;
import static com.andrewcorp.webwallet.demo.HeavyDemoAccount.JAR_KITCHEN;
import static com.andrewcorp.webwallet.demo.HeavyDemoAccount.JAR_VACATION;
import static com.andrewcorp.webwallet.demo.HeavyDemoAccount.LOAN;
import static com.andrewcorp.webwallet.demo.HeavyDemoAccount.WHITE;

import com.andrewcorp.webwallet.budget.BudgetDtos.PlanEntry;
import com.andrewcorp.webwallet.budget.BudgetService;
import com.andrewcorp.webwallet.common.util.Zones;
import com.andrewcorp.webwallet.goal.GoalDtos.GoalRequest;
import com.andrewcorp.webwallet.goal.GoalService;
import com.andrewcorp.webwallet.ledger.PaletteColor;
import com.andrewcorp.webwallet.ledger.account.AccountService;
import com.andrewcorp.webwallet.ledger.account.dto.AccountRequest;
import com.andrewcorp.webwallet.ledger.category.Category;
import com.andrewcorp.webwallet.ledger.category.CategoryKind;
import com.andrewcorp.webwallet.ledger.category.CategoryRepository;
import com.andrewcorp.webwallet.ledger.category.CategoryService;
import com.andrewcorp.webwallet.ledger.category.Necessity;
import com.andrewcorp.webwallet.ledger.category.dto.CategoryRequest;
import com.andrewcorp.webwallet.ledger.tag.TagRequest;
import com.andrewcorp.webwallet.ledger.tag.TagService;
import com.andrewcorp.webwallet.ledger.transaction.Transaction;
import com.andrewcorp.webwallet.ledger.transaction.TransactionService;
import com.andrewcorp.webwallet.ledger.transaction.TransactionType;
import com.andrewcorp.webwallet.ledger.transaction.dto.TransactionRequest;
import com.andrewcorp.webwallet.ledger.transaction.dto.TransactionResponse;
import com.andrewcorp.webwallet.planning.Frequency;
import com.andrewcorp.webwallet.planning.RecurringDtos.RecurringRequest;
import com.andrewcorp.webwallet.planning.RecurringService;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.context.MessageSource;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * The example data of the heavy demo profile: what the screens are checked on before a release. Where
 * {@link DemoData} shows the product at its tidiest, this is a wallet after years of use: twenty accounts in three
 * currencies ({@link HeavyDemoAccount}), names that barely fit a row, more than a year of operations with amounts
 * from a kopeck to seven digits and a month nobody has sorted yet ({@link HeavyDemoLedger}), debts both ways, planned
 * payments, envelopes overspent and untouched, goals from empty to overdue. Like the standard data it goes through the
 * services the clients use, so balances, payees and budgets come out as they would for a real user.
 */
@Component
public class HeavyDemoData {

    private static final int BATCH = 100;

    /** The default categories the operations and the plan use, by the end of their message keys. */
    private static final List<String> DEFAULT_CATEGORIES = List.of(
            "groceries",
            "restaurants",
            "rent",
            "utilities",
            "repairs",
            "publicTransport",
            "taxi",
            "fuel",
            "health",
            "clothing",
            "household",
            "entertainment",
            "subscriptions",
            "education",
            "pets",
            "donations",
            "fees",
            "salary",
            "gifts",
            "interest",
            "otherIncome");

    private final AccountService accounts;
    private final TransactionService transactions;
    private final CategoryService categoryService;
    private final CategoryRepository categories;
    private final TagService tags;
    private final RecurringService recurring;
    private final BudgetService budget;
    private final GoalService goals;
    private final MessageSource messages;
    private final EntityManager entityManager;
    private final Clock clock;

    public HeavyDemoData(
            AccountService accounts,
            TransactionService transactions,
            CategoryService categoryService,
            CategoryRepository categories,
            TagService tags,
            RecurringService recurring,
            BudgetService budget,
            GoalService goals,
            MessageSource messages,
            EntityManager entityManager,
            Clock clock) {
        this.accounts = accounts;
        this.transactions = transactions;
        this.categoryService = categoryService;
        this.categories = categories;
        this.tags = tags;
        this.recurring = recurring;
        this.budget = budget;
        this.goals = goals;
        this.messages = messages;
        this.entityManager = entityManager;
        this.clock = clock;
    }

    /** Fills the account of a user who already has the default categories. */
    @Transactional
    public void fill(Long userId, Locale locale) {
        LocalDate today = LocalDate.now(clock.withZone(Zones.KYIV));
        Sandbox sandbox = new Sandbox(userId, locale, today);
        sandbox.openAccounts();
        sandbox.addCategories();
        sandbox.addTags();
        List<TransactionRequest> operations = HeavyDemoLedger.operations(today, sandbox);
        for (int from = 0; from < operations.size(); from += BATCH) {
            List<TransactionResponse> created =
                    transactions.createAll(userId, operations.subList(from, Math.min(from + BATCH, operations.size())));
            // Every query flushes first, and a flush checks everything the persistence context holds, so a thousand
            // operations left in it slow down each of the queries that follow. They are written and let go by batch.
            entityManager.flush();
            created.forEach(
                    operation -> entityManager.detach(entityManager.getReference(Transaction.class, operation.id())));
        }
        sandbox.plannedPayments();
        sandbox.budget();
        sandbox.goals();
    }

    /** One sandbox being filled: what it has by now, by the keys the data is described with. */
    private final class Sandbox implements HeavyDemoLedger.Catalog {

        private final Long userId;
        private final Locale locale;
        private final LocalDate today;
        private final Map<HeavyDemoAccount, Long> accountIds = new EnumMap<>(HeavyDemoAccount.class);
        private final Map<String, Long> categoryIds = new HashMap<>();
        private final Map<String, Long> tagIds = new HashMap<>();
        private int goalCount;

        private Sandbox(Long userId, Locale locale, LocalDate today) {
            this.userId = userId;
            this.locale = locale;
            this.today = today;
        }

        @Override
        public Long account(HeavyDemoAccount account) {
            return accountIds.get(account);
        }

        @Override
        public Long category(String key) {
            Long id = categoryIds.get(key);
            if (id == null) {
                throw new IllegalStateException("No demo category " + key);
            }
            return id;
        }

        @Override
        public Long tag(String key) {
            return tagIds.get(key);
        }

        @Override
        public String text(String key) {
            return messages.getMessage(key, null, locale);
        }

        private String heavy(String key) {
            return text("demo.heavy." + key);
        }

        private String payee(String key) {
            return heavy("payee." + key);
        }

        private void openAccounts() {
            for (HeavyDemoAccount account : HeavyDemoAccount.values()) {
                AccountRequest request = new AccountRequest(
                        text(account.nameKey()),
                        account.type(),
                        account.currency(),
                        account.type().inBudgetByDefault(),
                        account.archived(),
                        account.openingBalance(),
                        account.creditLimit(),
                        account.interestRate(),
                        null);
                accountIds.put(account, accounts.create(userId, request).id());
            }
        }

        /**
         * The default categories by their keys, and the user's own ones on top, some with names that fill a row. The
         * icons, like those of the goals, are of the set the clients draw: another name shows as a placeholder.
         */
        private void addCategories() {
            Map<String, Long> byName = new HashMap<>();
            for (Category category : categories.findByUserIdOrderBySortOrderAscNameAsc(userId)) {
                byName.putIfAbsent(category.getName(), category.getId());
            }
            for (String key : DEFAULT_CATEGORIES) {
                categoryIds.put(key, byName.get(text("category.default." + key)));
            }
            add("children", CategoryKind.EXPENSE, null, "baby", PaletteColor.PINK, Necessity.NEEDS);
            add("kindergarten", CategoryKind.EXPENSE, "children", "graduation-cap", PaletteColor.PINK, null);
            add("toys", CategoryKind.EXPENSE, "children", "gamepad-2", PaletteColor.PINK, Necessity.WANTS);
            add("car", CategoryKind.EXPENSE, null, "car", PaletteColor.SLATE, Necessity.NEEDS);
            add("carService", CategoryKind.EXPENSE, "car", "wrench", PaletteColor.SLATE, null);
            add("parking", CategoryKind.EXPENSE, "car", "square-parking", PaletteColor.SLATE, null);
            add("travel", CategoryKind.EXPENSE, null, "plane", PaletteColor.CYAN, Necessity.WANTS);
            add("business", CategoryKind.EXPENSE, null, "briefcase", PaletteColor.LIME, Necessity.NEEDS);
            add("businessIncome", CategoryKind.INCOME, null, "landmark", PaletteColor.GREEN, null);
            add("cashback", CategoryKind.INCOME, null, "percent", PaletteColor.GREEN, null);
        }

        private void add(
                String key, CategoryKind kind, String parent, String icon, PaletteColor color, Necessity necessity) {
            CategoryRequest request = new CategoryRequest();
            request.setName(heavy("category." + key));
            request.setKind(kind);
            request.setParentId(parent == null ? null : category(parent));
            // After the default categories, in the order they are added here
            request.setSortOrder(100 + categoryIds.size());
            request.setIcon(icon);
            request.setColor(color);
            request.setNecessity(necessity);
            categoryIds.put(key, categoryService.create(userId, request).id());
        }

        private void addTags() {
            tag("vacation", PaletteColor.TEAL);
            tag("work", PaletteColor.BLUE);
            tag("family", PaletteColor.PINK);
            tag("online", PaletteColor.VIOLET);
            tag("reimbursed", PaletteColor.AMBER);
            tag("gifts", PaletteColor.RED);
            tag("kitchen", PaletteColor.GREEN);
        }

        private void tag(String key, PaletteColor color) {
            TagRequest request = new TagRequest();
            request.setName(heavy("tag." + key));
            request.setColor(color);
            tagIds.put(key, tags.create(userId, request).getId());
        }

        /**
         * All in the future, so that nothing is overdue on the first open: the pool is tomorrow and every week after,
         * the monthly ones on the day of the month the history has them on, the first after today.
         *
         * <p>None of them may look paid either. A planned payment takes an operation of its account for its own when
         * the amount is within the tolerance, the date is a few days away and the payee or the category is not
         * another one, and an operation nobody has sorted has no category to tell it apart. So the fixed amounts are
         * matched exactly (the unsorted operations of the ledger are never round), and the pool is paid in cash,
         * where the ledger has nothing unsorted.
         */
        private void plannedPayments() {
            LocalDate tax = next(19);
            while (tax.getMonthValue() % 3 != 1) {
                tax = tax.plusMonths(1);
            }
            String employer = payee("employer");
            planned(heavy("recurring.pool"), TransactionType.EXPENSE, CASH, "450", "health", payee("gym"))
                    .every(Frequency.WEEKLY, 1)
                    .from(today.plusDays(1))
                    .until(today.plusMonths(3))
                    .create();
            planned(text("demo.recurring.rent"), TransactionType.EXPENSE, CARD, "18000", "rent", payee("landlord"))
                    .from(next(1))
                    .create();
            String kindergarten = payee("kindergarten");
            planned(
                            heavy("recurring.kindergarten"),
                            TransactionType.EXPENSE,
                            CARD,
                            "6500",
                            "kindergarten",
                            kindergarten)
                    .from(next(2))
                    .create();
            planned(heavy("recurring.advance"), TransactionType.INCOME, CARD, "32000", "salary", employer)
                    .from(next(5))
                    .create();
            planned(heavy("recurring.deposit"), TransactionType.TRANSFER, CARD, "15000", null, null)
                    .to(DEPOSIT)
                    .from(next(6))
                    .automatic()
                    .create();
            planned(heavy("recurring.loan"), TransactionType.TRANSFER, CARD, "9500", null, payee("bank"))
                    .to(LOAN)
                    .from(next(9))
                    .create();
            planned(text("demo.recurring.utilities"), TransactionType.EXPENSE, CARD, "2500", "utilities", "ДТЕК")
                    .from(next(10))
                    .variable()
                    .create();
            planned("Netflix", TransactionType.EXPENSE, WHITE, "249", "subscriptions", "Netflix")
                    .from(next(10))
                    .automatic()
                    .create();
            planned("Spotify", TransactionType.EXPENSE, WHITE, "169", "subscriptions", "Spotify")
                    .from(next(10))
                    .automatic()
                    .create();
            planned(heavy("recurring.mobile"), TransactionType.EXPENSE, CARD, "350", "utilities", "Київстар")
                    .from(next(12))
                    .create();
            planned(heavy("recurring.internet"), TransactionType.EXPENSE, CARD, "300", "utilities", "Воля")
                    .from(next(12))
                    .create();
            planned(text("demo.recurring.salary"), TransactionType.INCOME, CARD, "32000", "salary", employer)
                    .from(next(20))
                    .create();
            planned(heavy("recurring.tax"), TransactionType.EXPENSE, FOP, "7800", "fees", payee("tax"))
                    .every(Frequency.MONTHLY, 3)
                    .from(tax)
                    .create();
            // A year after the insurance of the history
            planned(
                            heavy("recurring.insurance"),
                            TransactionType.EXPENSE,
                            CARD,
                            "9870.45",
                            "carService",
                            payee("insurer"))
                    .every(Frequency.YEARLY, 1)
                    .from(today.minusDays(100).plusYears(1))
                    .create();
        }

        /** The day of the month, the first after today. */
        private LocalDate next(int dayOfMonth) {
            LocalDate date = today.withDayOfMonth(dayOfMonth);
            return date.isAfter(today) ? date : date.plusMonths(1);
        }

        private Planned planned(
                String name,
                TransactionType type,
                HeavyDemoAccount account,
                String amount,
                String category,
                String payee) {
            Long categoryId = category == null ? null : category(category);
            return new Planned(name, type, account, new BigDecimal(amount), categoryId, payee);
        }

        /** The month before has the same plan, so that the budget has a month to compare with. */
        private void budget() {
            // In the order of the keys: the map itself has a different order on every start of the server
            List<PlanEntry> plans = HeavyDemoLedger.PLAN.entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .map(plan -> new PlanEntry(category(plan.getKey()), BigDecimal.valueOf(plan.getValue())))
                    .toList();
            YearMonth month = YearMonth.from(today);
            budget.assignMany(userId, month.minusMonths(1), plans);
            budget.assignMany(userId, month, plans);
        }

        /**
         * Goals kept in a jar or by hand: empty, on the way, reached, over the target, past its date. None is behind
         * its schedule: a goal counts from the day and the amount it is created with.
         */
        private void goals() {
            goal(text("demo.goal.vacation"), "60000", today.plusMonths(5), JAR_VACATION, null, "plane", false);
            goal(heavy("goal.kitchen"), "250000", today.plusMonths(18), JAR_KITCHEN, null, "utensils", false);
            goal(heavy("goal.italy"), "3000", today.plusMonths(9), JAR_ITALY, null, "wine", false);
            goal(text("demo.goal.cushion"), "300000", null, null, "300000", "shield", true);
            goal(heavy("goal.laptop"), "75000", today.plusMonths(3), null, "0", "laptop", false);
            goal(heavy("goal.flat"), HeavyDemoLedger.LARGEST.toPlainString(), null, null, "412000", "house", false);
            goal(heavy("goal.presents"), "5000", today.plusMonths(2), null, "6200", "gift", false);
            goal(heavy("goal.driving"), "12000", today.minusMonths(1), null, "9000", "car", false);
        }

        /** @param jar the account that holds the money; without it the progress is {@code saved} */
        private void goal(
                String name,
                String target,
                LocalDate date,
                HeavyDemoAccount jar,
                String saved,
                String icon,
                boolean achieved) {
            int order = goalCount++;
            PaletteColor color = PaletteColor.values()[order % PaletteColor.values().length];
            goals.create(
                    userId,
                    new GoalRequest(
                            name,
                            new BigDecimal(target),
                            null,
                            date,
                            jar == null ? null : account(jar),
                            saved == null ? null : new BigDecimal(saved),
                            icon,
                            color,
                            achieved ? true : null,
                            order));
        }

        /**
         * A planned payment being described: monthly, confirmed by hand and of a fixed amount unless told otherwise. A
         * fixed amount is matched exactly, a variable one with the tolerance the service gives it.
         */
        private final class Planned {

            private final String name;
            private final TransactionType type;
            private final HeavyDemoAccount account;
            private final BigDecimal amount;
            private final Long category;
            private final String payee;
            private HeavyDemoAccount toAccount;
            private Frequency frequency = Frequency.MONTHLY;
            private int interval = 1;
            private LocalDate start;
            private LocalDate end;
            private boolean automatic;
            private boolean variable;

            private Planned(
                    String name,
                    TransactionType type,
                    HeavyDemoAccount account,
                    BigDecimal amount,
                    Long category,
                    String payee) {
                this.name = name;
                this.type = type;
                this.account = account;
                this.amount = amount;
                this.category = category;
                this.payee = payee;
            }

            private Planned to(HeavyDemoAccount toAccount) {
                this.toAccount = toAccount;
                return this;
            }

            private Planned every(Frequency frequency, int interval) {
                this.frequency = frequency;
                this.interval = interval;
                return this;
            }

            private Planned from(LocalDate start) {
                this.start = start;
                return this;
            }

            private Planned until(LocalDate end) {
                this.end = end;
                return this;
            }

            private Planned automatic() {
                this.automatic = true;
                return this;
            }

            private Planned variable() {
                this.variable = true;
                return this;
            }

            private void create() {
                recurring.create(
                        userId,
                        new RecurringRequest(
                                name,
                                type,
                                Sandbox.this.account(account),
                                amount,
                                toAccount == null ? null : Sandbox.this.account(toAccount),
                                null,
                                category,
                                null,
                                payee,
                                null,
                                frequency,
                                interval,
                                start,
                                end,
                                automatic,
                                variable,
                                variable ? null : 0));
            }
        }
    }
}

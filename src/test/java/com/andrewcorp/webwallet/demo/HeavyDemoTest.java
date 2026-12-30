package com.andrewcorp.webwallet.demo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.andrewcorp.webwallet.AbstractIntegrationTest;
import com.andrewcorp.webwallet.TestClock;
import com.andrewcorp.webwallet.budget.BudgetDtos.CategoryRow;
import com.andrewcorp.webwallet.budget.BudgetService;
import com.andrewcorp.webwallet.common.util.Zones;
import com.andrewcorp.webwallet.user.User;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** The sandbox of the heavy profile: the volume the screens are checked on, and the same rules as the standard one. */
@TestPropertySource(properties = "app.demo.profile=heavy")
class HeavyDemoTest extends AbstractIntegrationTest {

    private static final Set<String> OWN_MONEY = Set.of("CASH", "CARD", "DEPOSIT", "SAVINGS", "FOP");

    @Autowired
    private DemoService demoService;

    @Autowired
    private BudgetService budgetService;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void theSandboxHasTheVolumeTheScreensAreCheckedOn() throws Exception {
        LocalDate today = LocalDate.now(Zones.KYIV);
        String authorization = startDemo("uk");

        List<Map<String, Object>> accounts = list(get("/api/v1/accounts"), authorization);
        assertThat(accounts).hasSizeGreaterThanOrEqualTo(15);
        assertThat(accounts).extracting(account -> account.get("currency")).contains("UAH", "USD", "EUR");
        assertThat(accounts)
                .extracting(account -> account.get("type"))
                .contains("CASH", "CARD", "CREDIT_CARD", "DEPOSIT", "SAVINGS", "FOP", "LOAN", "DEBT");
        assertThat(accounts)
                .anySatisfy(account -> assertThat(account.get("archived")).isEqualTo(true));
        assertThat(namesThatFillARow(accounts)).hasSizeGreaterThanOrEqualTo(2);
        assertThat(accounts)
                .filteredOn(account -> "CREDIT_CARD".equals(account.get("type")))
                .as("a credit card owes money and stays within its limit")
                .isNotEmpty()
                .allSatisfy(account -> {
                    assertThat(number(account.get("balance"))).isNegative();
                    assertThat(number(account.get("availableCredit"))).isPositive();
                });

        List<Map<String, Object>> categories = list(get("/api/v1/categories"), authorization);
        assertThat(namesThatFillARow(flat(categories))).hasSizeGreaterThanOrEqualTo(2);
        assertThat(list(get("/api/v1/tags"), authorization)).hasSizeGreaterThanOrEqualTo(5);
        assertThat(list(get("/api/v1/payees"), authorization)).hasSizeGreaterThanOrEqualTo(30);

        Map<String, Object> page =
                json(authorized(get("/api/v1/transactions").param("size", "50"), authorization), 200);
        assertThat(number(page.get("totalItems"))).isGreaterThan(600);
        Map<String, Object> transfers = json(
                authorized(get("/api/v1/transactions").param("type", "TRANSFER").param("size", "1"), authorization),
                200);
        assertThat(number(transfers.get("totalItems"))).isGreaterThan(100);
        Map<String, Object> firstYear = json(
                authorized(
                        get("/api/v1/transactions")
                                .param("to", today.minusMonths(12).toString())
                                .param("size", "1"),
                        authorization),
                200);
        assertThat(number(firstYear.get("totalItems")))
                .as("operations older than twelve months")
                .isGreaterThan(20);
        assertThat(jdbc.queryForObject("select min(amount) from transactions", BigDecimal.class))
                .isEqualByComparingTo(HeavyDemoLedger.SMALLEST);
        assertThat(jdbc.queryForObject("select max(amount) from transactions", BigDecimal.class))
                .isEqualByComparingTo(HeavyDemoLedger.LARGEST);
        assertThat(uncategorised(today.withDayOfMonth(1))).isGreaterThanOrEqualTo(30);

        List<Map<String, Object>> planned = list(get("/api/v1/recurring"), authorization);
        assertThat(planned)
                .hasSizeGreaterThanOrEqualTo(10)
                .allSatisfy(payment -> assertThat(LocalDate.parse((String) payment.get("nextDate")))
                        .as("%s is not overdue", payment.get("name"))
                        .isAfter(today));
        assertNoPlannedPaymentLooksPaid();

        Map<String, Object> goals = json(authorized(get("/api/v1/goals"), authorization), 200);
        assertThat(items(goals, "goals"))
                .hasSizeGreaterThanOrEqualTo(6)
                .extracting(goal -> goal.get("status"))
                .contains("ACHIEVED", "NO_DATE", "ON_TRACK", "OVERDUE");
        assertThat(items(goals, "goals"))
                .extracting(goal -> number(goal.get("progress")))
                .as("goals at different progress")
                .contains(0.0, 1.0)
                .anyMatch(progress -> progress > 0.1 && progress < 0.5)
                .anyMatch(progress -> progress > 0.5 && progress < 1);

        Map<String, Object> budget =
                json(authorized(get("/api/v1/budget/" + YearMonth.from(today)), authorization), 200);
        List<Map<String, Object>> envelopes = flat(items(budget, "categories"));
        assertThat(envelopes)
                .filteredOn(envelope -> number(envelope.get("ownAvailable")) < 0)
                .as("overspent envelopes")
                .hasSizeGreaterThanOrEqualTo(3);
        assertThat(envelopes)
                .filteredOn(
                        envelope -> number(envelope.get("ownAssigned")) > 0 && number(envelope.get("ownActivity")) == 0)
                .as("untouched envelopes")
                .hasSizeGreaterThanOrEqualTo(3);

        Map<String, Object> debts = json(authorized(get("/api/v1/debts"), authorization), 200);
        assertThat(items(debts, "people"))
                .extracting(person -> number(person.get("balance")))
                .as("debts owed to the user, owed by the user and settled")
                .anyMatch(balance -> balance > 0)
                .anyMatch(balance -> balance < 0)
                .anyMatch(balance -> balance == 0);

        Map<String, Object> summary = json(authorized(get("/api/v1/accounts/summary"), authorization), 200);
        assertThat(number(summary.get("netWorth"))).isGreaterThan(0);
    }

    /**
     * The ledger is checked for every day in {@link HeavyDemoLedgerTest}; here one awkward day goes through the
     * services and the database: the last day of a month, a year after the oldest operations.
     */
    @Test
    void aSandboxOpenedOnTheLastDayOfAMonthIsWhole() throws Exception {
        String day = "2027-01-31";
        TestClock.INSTANCE.set(Instant.parse(day + "T10:00:00Z"));
        LocalDate today = LocalDate.parse(day);
        mockMvc.perform(demo("uk")).andExpect(status().isOk());
        // Read past the API: an access token issued on a day gone by has expired for the real clock
        Long sandbox =
                users.findAll().stream().map(User::getId).max(Long::compare).orElseThrow();

        assertNoOwnMoneyBelowZeroOnAnyDay(sandbox);
        assertThat(jdbc.queryForObject("select max(date) from transactions", LocalDate.class))
                .as("nothing is dated in the future")
                .isBeforeOrEqualTo(today);
        assertThat(uncategorised(today.withDayOfMonth(1))).isGreaterThanOrEqualTo(30);
        assertThat(jdbc.queryForObject("select min(start_date) from recurring_payments", LocalDate.class))
                .as("nothing planned is overdue")
                .isAfter(today);
        // On this day the pool, the rent, the kindergarten and the advance are all due within the days of matching
        assertNoPlannedPaymentLooksPaid();

        List<CategoryRow> envelopes = budgetService.month(sandbox, YearMonth.from(today)).categories().stream()
                .flatMap(row -> Stream.concat(Stream.of(row), row.children().stream()))
                .toList();
        assertThat(envelopes)
                .filteredOn(envelope -> envelope.ownAvailable().signum() < 0)
                .as("overspent envelopes")
                .hasSizeGreaterThanOrEqualTo(3);
        assertThat(envelopes)
                .filteredOn(envelope -> envelope.ownAssigned().signum() > 0
                        && envelope.ownActivity().signum() == 0)
                .as("untouched envelopes")
                .hasSizeGreaterThanOrEqualTo(3);
    }

    @Test
    void anExpiredSandboxIsDeletedWithEverythingInIt() throws Exception {
        mockMvc.perform(demo("uk")).andExpect(status().isOk());
        User sandbox = users.findAll().get(0);

        sandbox.setDemoExpiresAt(sandbox.getDemoExpiresAt().minus(Duration.ofDays(2)));
        users.save(sandbox);
        assertThat(demoService.deleteExpired()).isEqualTo(1);

        assertThat(List.of(
                        "users",
                        "accounts",
                        "transactions",
                        "transaction_splits",
                        "transaction_tags",
                        "categories",
                        "tags",
                        "payees",
                        "recurring_payments",
                        "budget_assignments",
                        "goals"))
                .allSatisfy(table -> assertThat(jdbc.queryForObject("select count(*) from " + table, Integer.class))
                        .as(table)
                        .isZero());
    }

    /**
     * Replays the operations day by day: at the end of every day an account with the user's own money holds at least
     * nothing, and a credit card owes at most its limit.
     */
    private void assertNoOwnMoneyBelowZeroOnAnyDay(Long userId) {
        Map<Long, BigDecimal> balances = new HashMap<>();
        Map<Long, BigDecimal> lowest = new HashMap<>();
        Map<Long, String> names = new HashMap<>();
        for (Map<String, Object> account : jdbc.queryForList(
                "select id, name, type, opening_balance, credit_limit from accounts where user_id = ?", userId)) {
            Long id = (Long) account.get("id");
            String type = (String) account.get("type");
            balances.put(id, (BigDecimal) account.get("opening_balance"));
            names.put(id, (String) account.get("name"));
            if (OWN_MONEY.contains(type)) {
                lowest.put(id, BigDecimal.ZERO);
            } else if (type.equals("CREDIT_CARD")) {
                lowest.put(id, ((BigDecimal) account.get("credit_limit")).negate());
            }
        }
        assertThat(lowest).hasSizeGreaterThanOrEqualTo(15);
        List<Map<String, Object>> operations = jdbc.queryForList(
                "select date, type, account_id, amount, to_account_id, to_amount from transactions"
                        + " where user_id = ? order by date, id",
                userId);
        for (int i = 0; i < operations.size(); i++) {
            Map<String, Object> operation = operations.get(i);
            Long account = (Long) operation.get("account_id");
            BigDecimal amount = (BigDecimal) operation.get("amount");
            balances.merge(account, "INCOME".equals(operation.get("type")) ? amount : amount.negate(), BigDecimal::add);
            if (operation.get("to_account_id") != null) {
                balances.merge(
                        (Long) operation.get("to_account_id"),
                        (BigDecimal) operation.get("to_amount"),
                        BigDecimal::add);
            }
            Object date = operation.get("date");
            boolean endOfDay = i == operations.size() - 1
                    || !date.equals(operations.get(i + 1).get("date"));
            if (endOfDay) {
                lowest.forEach((id, floor) -> assertThat(balances.get(id))
                        .as("%s at the end of %s", names.get(id), date)
                        .isGreaterThanOrEqualTo(floor));
            }
        }
    }

    /**
     * A planned payment takes an operation of a close amount and date for its own, and an operation without a
     * category cannot be told apart by it: none of the history may be taken so.
     */
    private void assertNoPlannedPaymentLooksPaid() {
        assertThat(jdbc.queryForObject("select count(*) from recurring_occurrences", Integer.class))
                .as("occurrences of planned payments matched with operations")
                .isZero();
    }

    /** Expenses and incomes from the day on that have no category and are not balance corrections. */
    private int uncategorised(LocalDate from) {
        return jdbc.queryForObject(
                "select count(*) from transactions t join transaction_splits s on s.transaction_id = t.id"
                        + " where t.date >= ? and s.category_id is null and t.adjustment = false",
                Integer.class,
                from);
    }

    /** Names of 35 to 40 characters: as long as a row of a list is expected to fit. */
    private static List<String> namesThatFillARow(List<Map<String, Object>> named) {
        return named.stream()
                .map(item -> (String) item.get("name"))
                .filter(name -> name.length() >= 35 && name.length() <= 40)
                .toList();
    }

    /** The rows of a tree and their children in one list. */
    private static List<Map<String, Object>> flat(List<Map<String, Object>> tree) {
        return tree.stream()
                .flatMap(row -> Stream.concat(Stream.of(row), items(row, "children").stream()))
                .toList();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(Map<String, Object> json, String field) {
        return (List<Map<String, Object>>) json.get(field);
    }

    /** Opens a sandbox in the language and returns the Authorization header value. */
    private String startDemo(String language) throws Exception {
        return bearer(tokens(mockMvc.perform(demo(language))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()));
    }

    /** Each start from a client IP of its own, since the service limits starts per IP. */
    private static MockHttpServletRequestBuilder demo(String language) {
        String ip = "10.1." + (int) (Math.random() * 250) + "." + (int) (Math.random() * 250);
        return post("/api/v1/auth/demo").header("Accept-Language", language).with(request -> {
            request.setRemoteAddr(ip);
            return request;
        });
    }

    private static RequestBuilder authorized(MockHttpServletRequestBuilder request, String authorization) {
        return request.header("Authorization", authorization);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> list(MockHttpServletRequestBuilder request, String authorization)
            throws Exception {
        String body = mockMvc.perform(authorized(request, authorization))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        return jsonMapper.readValue(body, List.class);
    }
}

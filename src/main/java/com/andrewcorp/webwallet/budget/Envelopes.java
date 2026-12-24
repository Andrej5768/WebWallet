package com.andrewcorp.webwallet.budget;

import com.andrewcorp.webwallet.budget.BudgetDtos.CategoryRow;
import com.andrewcorp.webwallet.budget.BudgetDtos.MonthResponse;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.stream.Stream;

/** How much of its plan a category of the month has spent, the same for every notification that warns about it. */
public final class Envelopes {

    /** From this percent of the plan a category is almost used up. */
    public static final int WARNING_PERCENT = 80;

    private Envelopes() {}

    /** The categories with a plan of their own, subcategories among them; archived ones are left out. */
    public static List<CategoryRow> planned(MonthResponse month) {
        return flatten(month.categories())
                .filter(row -> !row.archived() && row.ownAssigned().signum() > 0)
                .toList();
    }

    /** Whole percent of the plan spent, rounded down; the category must have a plan. */
    public static int usedPercent(CategoryRow row) {
        return row.ownActivity()
                .negate()
                .multiply(BigDecimal.valueOf(100))
                .divide(row.ownAssigned(), 0, RoundingMode.FLOOR)
                .intValue();
    }

    private static Stream<CategoryRow> flatten(List<CategoryRow> rows) {
        return rows.stream().flatMap(row -> Stream.concat(Stream.of(row), flatten(row.children())));
    }
}

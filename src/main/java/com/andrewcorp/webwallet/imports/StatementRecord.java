package com.andrewcorp.webwallet.imports;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

/** What an operation of any card statement has, enough to check that the statement is complete. */
public interface StatementRecord {

    LocalDate date();

    LocalTime time();

    /** Signed amount in the card currency. */
    BigDecimal cardAmount();

    BigDecimal fee();

    /** Card balance after the operation. */
    BigDecimal balanceAfter();

    /** With records newest first, the balance before each operation is the balance after the next older one. */
    static void checkBalanceChain(List<? extends StatementRecord> records, List<String> warnings) {
        for (int i = 0; i + 1 < records.size(); i++) {
            StatementRecord newer = records.get(i);
            StatementRecord older = records.get(i + 1);
            BigDecimal expected = older.balanceAfter().add(newer.cardAmount());
            boolean matches = expected.compareTo(newer.balanceAfter()) == 0
                    || expected.subtract(newer.fee()).compareTo(newer.balanceAfter()) == 0;
            if (!matches) {
                warnings.add("Balance does not add up between the operations of " + older.date() + " " + older.time()
                        + " and " + newer.date() + " " + newer.time() + ": an operation may be missing");
            }
        }
    }
}

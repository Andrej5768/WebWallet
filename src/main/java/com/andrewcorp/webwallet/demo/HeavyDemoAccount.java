package com.andrewcorp.webwallet.demo;

import com.andrewcorp.webwallet.ledger.account.AccountType;
import java.math.BigDecimal;

/**
 * The accounts of the heavy demo sandbox, in the order they are opened: every type but a brokerage account, three
 * currencies, and four names of 35 to 40 characters, as long as a row of a list is expected to fit.
 */
enum HeavyDemoAccount {
    /** The main card: the salary comes here, and it pays what another account cannot. */
    CARD("demo.account.card", AccountType.CARD, "UAH", "60000", null),
    WHITE("demo.heavy.account.white", AccountType.CARD, "UAH", "3500", null),
    BENEFITS("demo.heavy.account.benefits", AccountType.CARD, "UAH", "1240.50", null),
    CREDIT("demo.account.credit", AccountType.CREDIT_CARD, "UAH", "0", "100000"),
    INSTALMENT("demo.heavy.account.instalment", AccountType.CREDIT_CARD, "UAH", "0", "50000"),
    CASH("demo.account.cash", AccountType.CASH, "UAH", "2500", null),
    CASH_USD("demo.heavy.account.cashUsd", AccountType.CASH, "USD", "1500", null),
    CASH_EUR("demo.heavy.account.cashEur", AccountType.CASH, "EUR", "400", null),
    USD("demo.account.usd", AccountType.CARD, "USD", "800", null),
    EUR("demo.heavy.account.eur", AccountType.CARD, "EUR", "1900", null),
    DEPOSIT("demo.account.deposit", AccountType.DEPOSIT, "UAH", "1250000", "12"),
    DEPOSIT_WINTER("demo.heavy.account.depositWinter", AccountType.DEPOSIT, "UAH", "0", "14.5"),
    DEPOSIT_USD("demo.heavy.account.depositUsd", AccountType.DEPOSIT, "USD", "5000", "3"),
    JAR_VACATION("demo.heavy.account.jarVacation", AccountType.SAVINGS, "UAH", "4000", null),
    JAR_KITCHEN("demo.heavy.account.jarKitchen", AccountType.SAVINGS, "UAH", "10000", null),
    JAR_ITALY("demo.heavy.account.jarItaly", AccountType.SAVINGS, "EUR", "300", null),
    FOP("demo.heavy.account.fop", AccountType.FOP, "UAH", "12000", null),
    LOAN("demo.heavy.account.loan", AccountType.LOAN, "UAH", "-280000", "9.9"),
    DEBTS("demo.account.debts", AccountType.DEBT, "UAH", "0", null),
    /** The salary came here once; empty and archived now. */
    OLD("demo.heavy.account.old", AccountType.CARD, "UAH", "0", null);

    /** How much of the limit of a credit card the sandbox uses at most. */
    private static final BigDecimal CREDIT_USED = new BigDecimal("0.9");

    private final String nameKey;
    private final AccountType type;
    private final String currency;
    private final BigDecimal openingBalance;
    private final BigDecimal terms;

    /** @param terms the limit of a credit card, or the annual rate of a deposit or a loan; none for the rest */
    HeavyDemoAccount(String nameKey, AccountType type, String currency, String openingBalance, String terms) {
        this.nameKey = nameKey;
        this.type = type;
        this.currency = currency;
        this.openingBalance = new BigDecimal(openingBalance);
        this.terms = terms == null ? null : new BigDecimal(terms);
    }

    /** The message key of the name. */
    String nameKey() {
        return nameKey;
    }

    AccountType type() {
        return type;
    }

    String currency() {
        return currency;
    }

    BigDecimal openingBalance() {
        return openingBalance;
    }

    BigDecimal creditLimit() {
        return type == AccountType.CREDIT_CARD ? terms : null;
    }

    BigDecimal interestRate() {
        return type == AccountType.CREDIT_CARD ? null : terms;
    }

    boolean archived() {
        return this == OLD;
    }

    /**
     * The lowest balance the operations of the sandbox leave on the account: nothing for the user's own money, most
     * of the limit for a credit card. None for a loan and the debts, which only record what is owed.
     */
    BigDecimal lowestBalance() {
        return switch (type) {
            case LOAN, DEBT -> null;
            case CREDIT_CARD -> terms.multiply(CREDIT_USED).negate();
            default -> BigDecimal.ZERO;
        };
    }
}

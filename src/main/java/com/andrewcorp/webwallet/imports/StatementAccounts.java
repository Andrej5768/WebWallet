package com.andrewcorp.webwallet.imports;

import com.andrewcorp.webwallet.common.error.ApiException;
import com.andrewcorp.webwallet.ledger.LedgerLookups;
import com.andrewcorp.webwallet.ledger.account.Account;
import com.andrewcorp.webwallet.ledger.account.AccountRepository;
import com.andrewcorp.webwallet.ledger.account.AccountService;
import com.andrewcorp.webwallet.ledger.account.AccountType;
import java.math.BigDecimal;
import java.util.List;
import org.springframework.stereotype.Component;

/** Finds the account a card statement is imported into, the same way for every bank. */
@Component
public class StatementAccounts {

    private final AccountRepository accounts;
    private final AccountService accountService;
    private final LedgerLookups lookups;

    public StatementAccounts(AccountRepository accounts, AccountService accountService, LedgerLookups lookups) {
        this.accounts = accounts;
        this.accountService = accountService;
        this.lookups = lookups;
    }

    /**
     * The chosen account, which must have the currency of the statement; without a choice the account of the card,
     * else a new one named after the bank and the card, a credit card when the statement has a credit limit.
     *
     * @param bank the name of the bank a new account starts with, e.g. "Monobank"
     */
    public Account resolve(
            Long userId,
            Long accountId,
            String bank,
            String currency,
            String cardLast4,
            BigDecimal creditLimit,
            ImportResult.Builder result) {
        if (accountId != null) {
            Account account = lookups.account(userId, accountId, "accountId");
            if (!account.getCurrency().equals(currency)) {
                throw ApiException.invalid("accountId", "error.bank.currency");
            }
            return account;
        }
        return accountService.findByCardNumbers(userId, currency, List.of(cardLast4)).stream()
                .findFirst()
                .orElseGet(() -> {
                    boolean credit = creditLimit != null && creditLimit.signum() > 0;
                    Account account = new Account(
                            userId,
                            bank + " *" + cardLast4,
                            credit ? AccountType.CREDIT_CARD : AccountType.CARD,
                            currency);
                    account.setCardNumbers(List.of(cardLast4));
                    if (credit) {
                        account.setCreditLimit(creditLimit);
                    }
                    result.accountsCreated++;
                    return accounts.save(account);
                });
    }
}

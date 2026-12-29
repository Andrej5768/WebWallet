package com.andrewcorp.webwallet.bank.monobank;

import com.andrewcorp.webwallet.auth.token.TokenHasher;
import com.andrewcorp.webwallet.bank.BankAccountLink;
import com.andrewcorp.webwallet.bank.BankAccountLinkRepository;
import com.andrewcorp.webwallet.bank.BankAuthMode;
import com.andrewcorp.webwallet.bank.BankConnection;
import com.andrewcorp.webwallet.bank.BankConnectionRepository;
import com.andrewcorp.webwallet.bank.BankProvider;
import com.andrewcorp.webwallet.bank.SyncMode;
import com.andrewcorp.webwallet.bank.monobank.MonobankClient.AccessRequest;
import com.andrewcorp.webwallet.bank.monobank.MonobankClient.BankAccount;
import com.andrewcorp.webwallet.bank.monobank.MonobankClient.ClientInfo;
import com.andrewcorp.webwallet.bank.monobank.MonobankClient.Jar;
import com.andrewcorp.webwallet.bank.monobank.MonobankClient.StatementItem;
import com.andrewcorp.webwallet.bank.monobank.dto.MonobankDtos.ConnectRequest;
import com.andrewcorp.webwallet.bank.monobank.dto.MonobankDtos.ConnectionResponse;
import com.andrewcorp.webwallet.bank.monobank.dto.MonobankDtos.LinkResponse;
import com.andrewcorp.webwallet.bank.monobank.dto.MonobankDtos.ProviderAuthResponse;
import com.andrewcorp.webwallet.bank.monobank.dto.MonobankDtos.ProviderAuthStatus;
import com.andrewcorp.webwallet.bank.monobank.dto.MonobankDtos.ProviderConnectRequest;
import com.andrewcorp.webwallet.bank.monobank.dto.MonobankDtos.ScheduleRequest;
import com.andrewcorp.webwallet.common.crypto.SecretCipher;
import com.andrewcorp.webwallet.common.crypto.Secrets;
import com.andrewcorp.webwallet.common.error.ApiException;
import com.andrewcorp.webwallet.common.util.Lists;
import com.andrewcorp.webwallet.common.web.ExternalCalls;
import com.andrewcorp.webwallet.config.AppProperties;
import com.andrewcorp.webwallet.ledger.account.Account;
import com.andrewcorp.webwallet.ledger.account.AccountRepository;
import com.andrewcorp.webwallet.ledger.account.AccountService;
import com.andrewcorp.webwallet.ledger.account.AccountType;
import com.andrewcorp.webwallet.ledger.transaction.TransactionRepository;
import com.andrewcorp.webwallet.ledger.transaction.TransactionSource;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Connects Monobank accounts and imports their operations. Monobank allows one request per minute per token, so the
 * history is loaded step by step in the background: every {@link #syncStep} makes at most one request. A
 * synchronization is due at the {@link BankConnection#getNextSyncAt() next sync time} of the connection, set by its
 * {@link SyncSchedule schedule}; it then requests every linked account once (and the history of new ones in monthly
 * periods) and sets the next time.
 *
 * <p>A connection reaches the bank with the personal token of the user, or, when WebWallet is registered as a
 * service provider, with an access request the user approved in the bank app ({@link #startProviderAuth}).
 */
@Service
public class MonobankService {

    private static final Logger log = LoggerFactory.getLogger(MonobankService.class);

    /** How often the accounts of the bank are read again. */
    private static final Duration INFO_REFRESH = Duration.ofDays(1);

    static final String SOURCE = "MONOBANK";
    /** The longest period of one statement request; the bank allows 31 days and 1 hour. */
    static final Duration MAX_STATEMENT_PERIOD = Duration.ofDays(31);
    /** Every request also covers this much of the past, to see holds that were settled or cancelled since. */
    static final Duration HOLD_WINDOW = Duration.ofDays(7);
    /** Some holds (hotels, car rentals) stay unsettled for weeks; they are followed for at most this long. */
    static final Duration MAX_HOLD_WINDOW = Duration.ofDays(30);
    /** Monobank allows one request a minute per token; one second of margin. */
    static final Duration REQUEST_INTERVAL = Duration.ofSeconds(61);
    /**
     * A request that failed is repeated after a pause that doubles with every failure in a row, up to this: asking a
     * bank that refuses every minute, day and night, helps nobody.
     */
    static final Duration MAX_RETRY_PAUSE = Duration.ofHours(1);

    private static final int DEFAULT_HISTORY_DAYS = 31;
    /** Each month of history takes a request a minute; years of it would block the synchronization for hours. */
    private static final int MAX_HISTORY_YEARS = 3;

    private static final String WEBHOOK_PATH = "/api/v1/banks/monobank/webhook/";
    static final String PROVIDER_WEBHOOK_PATH = "/api/v1/banks/monobank/webhook/provider/";
    static final String AUTH_CALLBACK_PATH = "/api/v1/banks/monobank/auth/callback/";
    /** The bank keeps an access request open for a day. */
    static final Duration ACCESS_REQUEST_TTL = Duration.ofHours(24);
    /** While the app polls, the bank is asked about an access request at most this often. */
    static final Duration ACCESS_CHECK_INTERVAL = Duration.ofSeconds(10);

    private final BankConnectionRepository connections;
    private final BankAccountLinkRepository links;
    private final AccountRepository accounts;
    private final AccountService accountService;
    private final MonobankClient client;
    private final MonobankStatementImporter importer;
    private final SecretCipher cipher;
    private final TransactionRepository transactions;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final String publicUrl;
    private final MonobankSigner signer;
    private final MonobankAuthRequestRepository authRequests;
    private final String providerWebhookSecret;

    public MonobankService(
            BankConnectionRepository connections,
            BankAccountLinkRepository links,
            AccountRepository accounts,
            AccountService accountService,
            MonobankClient client,
            MonobankStatementImporter importer,
            SecretCipher cipher,
            TransactionRepository transactions,
            PlatformTransactionManager transactionManager,
            Clock clock,
            AppProperties properties,
            MonobankSigner signer,
            MonobankAuthRequestRepository authRequests,
            @Value("${app.monobank.provider.webhook-secret:}") String providerWebhookSecret) {
        this.connections = connections;
        this.links = links;
        this.accounts = accounts;
        this.accountService = accountService;
        this.client = client;
        this.importer = importer;
        this.cipher = cipher;
        this.transactions = transactions;
        this.tx = new TransactionTemplate(transactionManager);
        this.clock = clock;
        this.publicUrl = properties.publicUrl();
        this.signer = signer;
        this.authRequests = authRequests;
        this.providerWebhookSecret = providerWebhookSecret == null ? "" : providerWebhookSecret.trim();
    }

    /** Whether Monobank can be connected through the bank app, as a service provider. */
    public boolean providerAvailable() {
        return signer.enabled();
    }

    /** Whether the bank pushes the operations of provider connections: one webhook for the whole service. */
    boolean providerWebhooks() {
        return signer.enabled() && !publicUrl.isEmpty() && !providerWebhookSecret.isEmpty();
    }

    /** The settings a connection is created with, from the token form or from an approved access request. */
    private record Settings(
            LocalDate since, SyncMode syncMode, LocalTime windowStart, LocalTime windowEnd, LocalTime dailyAt) {}

    /**
     * Connects (or reconnects with a new token) and links every card and jar to an account: an existing account
     * with the same card number, or a new one. The bank is asked before the transaction starts, so that a slow
     * response does not hold a database connection.
     */
    public ConnectionResponse connect(Long userId, ConnectRequest request) {
        Settings settings = new Settings(
                request.since(), request.syncMode(), request.windowStart(), request.windowEnd(), request.dailyAt());
        validate(settings, BankAuthMode.TOKEN);
        ClientInfo info = client.clientInfo(request.token());
        return tx.execute(status -> saveConnection(userId, settings, request.token(), BankAuthMode.TOKEN, info));
    }

    /** Checked before the bank is asked, as far as possible without the saved schedule. */
    private void validate(Settings settings, BankAuthMode authMode) {
        checkWebhookMode(settings.syncMode(), authMode);
        if (settings.windowStart() != null
                && settings.windowEnd() != null
                && !minutes(settings.windowStart()).isBefore(minutes(settings.windowEnd()))) {
            throw ApiException.invalid("windowEnd", "error.bank.window");
        }
        if (settings.since() != null
                && settings.since()
                        .isBefore(LocalDate.now(clock.withZone(MonobankStatementImporter.BANK_ZONE))
                                .minusYears(MAX_HISTORY_YEARS))) {
            throw ApiException.invalid("since", "error.bank.since");
        }
    }

    /**
     * Asks the bank for access to the data of the user. The user approves it in the bank app by opening the accept
     * URL or scanning it as a QR code; the connection is then created with the given settings, when the bank calls
     * back or when the app asks for the {@link #providerAuthStatus status}, whichever comes first.
     */
    public ProviderAuthResponse startProviderAuth(Long userId, ProviderConnectRequest request) {
        if (!providerAvailable()) {
            throw ApiException.notFound();
        }
        Settings settings = new Settings(
                request.since(), request.syncMode(), request.windowStart(), request.windowEnd(), request.dailyAt());
        validate(settings, BankAuthMode.PROVIDER);
        String secret = TokenHasher.newToken();
        AccessRequest access =
                client.requestAccess(publicUrl.isEmpty() ? null : publicUrl + AUTH_CALLBACK_PATH + secret);
        Instant now = clock.instant();
        return tx.execute(status -> {
            authRequests.deleteExpired(now);
            MonobankAuthRequest auth = new MonobankAuthRequest(
                    userId,
                    cipher.encrypt(access.tokenRequestId()),
                    TokenHasher.hash(secret),
                    access.acceptUrl(),
                    now,
                    now.plus(ACCESS_REQUEST_TTL));
            auth.setSettings(
                    settings.since(),
                    settings.syncMode(),
                    settings.windowStart(),
                    settings.windowEnd(),
                    settings.dailyAt());
            authRequests.save(auth);
            return authResponse(auth, ProviderAuthStatus.PENDING, null);
        });
    }

    /**
     * Where the access request stands. While it waits, the bank is asked (at most every few seconds), in case its
     * callback does not reach the server; once approved, the connection is created.
     */
    public ProviderAuthResponse providerAuthStatus(Long userId, Long id) {
        Instant now = clock.instant();
        MonobankAuthRequest auth = tx.execute(status -> {
            MonobankAuthRequest found = authRequests
                    .findByIdAndUserId(id, userId)
                    .flatMap(candidate -> authRequests.findLockedById(candidate.getId()))
                    .orElseThrow(ApiException::notFound);
            boolean check = found.getStatus() == MonobankAuthRequest.Status.PENDING
                    && now.isBefore(found.getExpiresAt())
                    && (found.getCheckedAt() == null
                            || !found.getCheckedAt().isAfter(now.minus(ACCESS_CHECK_INTERVAL)));
            if (check) {
                found.setCheckedAt(now);
            }
            return found;
        });
        if (auth.getStatus() == MonobankAuthRequest.Status.APPROVED) {
            return tx.execute(status -> authResponse(auth, ProviderAuthStatus.APPROVED, status(connection(userId))));
        }
        if (!now.isBefore(auth.getExpiresAt())) {
            return authResponse(auth, ProviderAuthStatus.EXPIRED, null);
        }
        if (now.equals(auth.getCheckedAt())) {
            String requestId = cipher.decrypt(auth.getEncryptedRequestId());
            if (client.accessGranted(requestId)) {
                return completeProviderAuth(auth.getId(), requestId);
            }
        }
        return authResponse(auth, ProviderAuthStatus.PENDING, null);
    }

    /**
     * The bank calls back once the user approved the access, with the request id in a header. A callback that does
     * not match its request is ignored.
     */
    public void providerAuthCallback(String secret, String requestId) {
        if (requestId == null || requestId.isBlank()) {
            return;
        }
        Instant now = clock.instant();
        Long authId = tx.execute(status -> authRequests
                .findByCallbackSecret(TokenHasher.hash(secret))
                .filter(auth -> auth.getStatus() == MonobankAuthRequest.Status.PENDING)
                .filter(auth -> now.isBefore(auth.getExpiresAt()))
                .filter(auth -> Secrets.same(cipher.decrypt(auth.getEncryptedRequestId()), requestId))
                .map(MonobankAuthRequest::getId)
                .orElse(null));
        if (authId != null) {
            completeProviderAuth(authId, requestId);
        }
    }

    /** Creates the connection of an approved access request, once, whether the callback or the app comes first. */
    private ProviderAuthResponse completeProviderAuth(Long authId, String requestId) {
        ClientInfo info = client.clientInfoAsProvider(requestId);
        return tx.execute(status -> {
            MonobankAuthRequest auth = authRequests.findLockedById(authId).orElseThrow(ApiException::notFound);
            if (auth.getStatus() == MonobankAuthRequest.Status.PENDING) {
                Settings settings = new Settings(
                        auth.getSince(),
                        auth.getSyncMode(),
                        auth.getWindowStart(),
                        auth.getWindowEnd(),
                        auth.getDailyAt());
                saveConnection(auth.getUserId(), settings, requestId, BankAuthMode.PROVIDER, info);
                auth.setStatus(MonobankAuthRequest.Status.APPROVED);
            }
            return authResponse(auth, ProviderAuthStatus.APPROVED, status(connection(auth.getUserId())));
        });
    }

    private static ProviderAuthResponse authResponse(
            MonobankAuthRequest auth, ProviderAuthStatus status, ConnectionResponse connection) {
        return new ProviderAuthResponse(auth.getId(), status, auth.getAcceptUrl(), auth.getExpiresAt(), connection);
    }

    /**
     * Creates the connection, or replaces the token of the existing one, and links every card and jar to an
     * account: an existing account with the same card number, or a new one.
     *
     * @param secret the personal token, or the id of the approved access request
     */
    private ConnectionResponse saveConnection(
            Long userId, Settings settings, String secret, BankAuthMode authMode, ClientInfo info) {
        Instant now = clock.instant();
        BankConnection connection = connections
                .findByUserIdAndProvider(userId, BankProvider.MONOBANK)
                .orElseGet(() -> new BankConnection(userId, BankProvider.MONOBANK, "", unusedSecret()));
        connection.setEncryptedToken(cipher.encrypt(secret));
        connection.setAuthMode(authMode);
        // A new webhook URL on every connect: the old one stops working
        connection.setWebhookSecret(unusedSecret());
        connection.setClientName(info.name());
        connection.setLastRequestAt(now);
        connection.setInfoRefreshedAt(now);
        connection.requestSucceeded();
        applySchedule(
                connection, settings.syncMode(), settings.windowStart(), settings.windowEnd(), settings.dailyAt());
        if (authMode == BankAuthMode.PROVIDER) {
            // The webhook of the service is set once for all users
            connection.setWebhookRegistered(connection.getSyncMode() == SyncMode.WEBHOOK);
        } else if (connection.getSyncMode() == SyncMode.WEBHOOK) {
            // The webhook is registered again with the new URL; a webhook of another mode is removed
            connection.setWebhookRegistered(false);
        }
        // The history is loaded right away
        connection.setNextSyncAt(now);
        connections.save(connection);

        LocalDate since = settings.since() != null
                ? settings.since()
                : LocalDate.now(clock.withZone(MonobankStatementImporter.BANK_ZONE))
                        .minusDays(DEFAULT_HISTORY_DAYS);
        Instant syncFrom =
                since.atStartOfDay(MonobankStatementImporter.BANK_ZONE).toInstant();
        for (BankAccount bankAccount : Lists.orEmpty(info.accounts())) {
            linkCard(userId, connection, bankAccount, syncFrom);
        }
        for (Jar jar : Lists.orEmpty(info.jars())) {
            linkJar(userId, connection, jar, syncFrom);
        }
        return status(connection);
    }

    @Transactional(readOnly = true)
    public ConnectionResponse status(Long userId) {
        return status(connection(userId));
    }

    /**
     * Changes when the connection is synchronized; omitted times are kept. A synchronization in progress (e.g. the
     * history being loaded) goes on, otherwise the next one follows the new schedule.
     */
    @Transactional
    public ConnectionResponse schedule(Long userId, ScheduleRequest request) {
        BankConnection connection = connection(userId);
        checkWebhookMode(request.syncMode(), connection.getAuthMode());
        applySchedule(connection, request.syncMode(), request.windowStart(), request.windowEnd(), request.dailyAt());
        if (connection.getAuthMode() == BankAuthMode.PROVIDER) {
            connection.setWebhookRegistered(connection.getSyncMode() == SyncMode.WEBHOOK);
        }
        Instant now = clock.instant();
        if (connection.getNextSyncAt() == null || connection.getNextSyncAt().isAfter(now)) {
            connection.setNextSyncAt(SyncSchedule.next(connection, now));
        }
        return status(connection);
    }

    /**
     * Asks for a synchronization now, in any mode. The bank allows one request a minute, so the first request waits
     * for that moment, see {@link ConnectionResponse#nextRequestAt()}.
     */
    @Transactional
    public ConnectionResponse syncNow(Long userId) {
        BankConnection connection = connection(userId);
        Instant now = clock.instant();
        if (connection.getNextSyncAt() == null || connection.getNextSyncAt().isAfter(now)) {
            connection.setNextSyncAt(now);
        }
        connection.forgetFailures();
        return status(connection);
    }

    private void checkWebhookMode(SyncMode mode, BankAuthMode authMode) {
        boolean available = authMode == BankAuthMode.PROVIDER ? providerWebhooks() : !publicUrl.isEmpty();
        if (mode == SyncMode.WEBHOOK && !available) {
            throw ApiException.invalid("syncMode", "error.bank.webhookUnavailable");
        }
    }

    /** Sets the given values of the schedule; null keeps the current one. Times are kept to the minute. */
    private static void applySchedule(
            BankConnection connection, SyncMode mode, LocalTime windowStart, LocalTime windowEnd, LocalTime dailyAt) {
        LocalTime start = windowStart != null ? minutes(windowStart) : connection.getWindowStart();
        LocalTime end = windowEnd != null ? minutes(windowEnd) : connection.getWindowEnd();
        if (!start.isBefore(end)) {
            throw ApiException.invalid("windowEnd", "error.bank.window");
        }
        if (mode != null) {
            connection.setSyncMode(mode);
        }
        connection.setWindowStart(start);
        connection.setWindowEnd(end);
        if (dailyAt != null) {
            connection.setDailyAt(minutes(dailyAt));
        }
    }

    private static LocalTime minutes(LocalTime time) {
        return time.truncatedTo(ChronoUnit.MINUTES);
    }

    /** Links a bank account to another WebWallet account, or stops synchronizing it with a null account. */
    @Transactional
    public ConnectionResponse link(Long userId, Long linkId, Long accountId) {
        BankConnection connection = connection(userId);
        BankAccountLink link = links.findById(linkId)
                .filter(candidate -> candidate.getConnection().getId().equals(connection.getId()))
                .orElseThrow(ApiException::notFound);
        if (accountId == null) {
            link.setAccount(null);
            return status(connection);
        }
        Account account = accounts.findByIdAndUserId(accountId, userId)
                .orElseThrow(() -> ApiException.invalid("accountId", "error.notFound"));
        if (!account.getCurrency().equals(link.getCurrency())) {
            throw ApiException.invalid("accountId", "error.bank.currency");
        }
        boolean usedByAnotherLink = links.findByConnectionOrderByIdAsc(connection).stream()
                .anyMatch(other -> !other.getId().equals(link.getId())
                        && other.getAccount() != null
                        && other.getAccount().getId().equals(accountId));
        if (usedByAnotherLink) {
            throw ApiException.invalid("accountId", "error.bank.accountLinked");
        }
        link.setAccount(account);
        return status(connection);
    }

    /** Removes the connection and the token; imported transactions stay. */
    @Transactional
    public void disconnect(Long userId) {
        connections.delete(connection(userId));
    }

    /**
     * Makes the next request of the connection: registers or removes the webhook if the mode needs it, or, when a
     * synchronization is due, loads the next period of the account that is the most behind. Returns false when there
     * was nothing to do; when a due synchronization is complete, the next one is scheduled. The bank is asked between two
     * short transactions, so that a slow response does not hold a database connection or lock.
     */
    public boolean syncStep(Long connectionId) {
        SyncRequest request = tx.execute(status -> nextRequest(connectionId));
        if (request == null) {
            return false;
        }
        try {
            ask(connectionId, request);
        } catch (ApiException e) {
            // Says which request the bank refused; its answer is logged where the request is made
            log.warn("Monobank request of connection {} failed: {}", connectionId, request.subject());
            throw e;
        }
        return true;
    }

    private void ask(Long connectionId, SyncRequest request) {
        if (request.info()) {
            ClientInfo info = request.provider()
                    ? client.clientInfoAsProvider(request.token())
                    : client.clientInfo(request.token());
            tx.executeWithoutResult(status -> applyInfo(connectionId, info, request.requestedAt()));
            return;
        }
        if (request.webhookUrl() != null) {
            client.setWebhook(request.token(), request.webhookUrl());
            tx.executeWithoutResult(status -> connections.findById(connectionId).ifPresent(connection -> {
                connection.setWebhookRegistered(!request.webhookUrl().isEmpty());
                connection.requestSucceeded();
            }));
            return;
        }
        List<StatementItem> items;
        try {
            items = request.provider()
                    ? client.statementAsProvider(
                            request.token(), request.externalAccountId(), request.from(), request.to())
                    : client.statement(request.token(), request.externalAccountId(), request.from(), request.to());
        } catch (ExternalCalls.Refused e) {
            // Only a whole period of the history is given up: the newest one and a gap are asked for again
            if (request.gapTo() != null || !request.to().isBefore(request.requestedAt())) {
                throw e;
            }
            log.warn(
                    "Monobank refused the {} of connection {}: the period is skipped", request.subject(), connectionId);
            tx.executeWithoutResult(status -> skipPeriod(connectionId, request));
            return;
        }
        tx.executeWithoutResult(status -> applyStatement(connectionId, request, items));
    }

    /**
     * What to ask the bank for: the webhook registration (an empty URL removes the webhook) or a statement period of
     * one account. The token is the id of the access request for a {@link BankAuthMode#PROVIDER provider} connection.
     */
    private record SyncRequest(
            String token,
            boolean provider,
            String webhookUrl,
            Long linkId,
            String externalAccountId,
            Instant from,
            Instant to,
            Instant gapTo,
            Instant syncedUntil,
            Instant requestedAt,
            boolean info) {

        /** For the log: what is asked, without the token and the bank account. */
        String subject() {
            if (info) {
                return "accounts";
            }
            if (webhookUrl != null) {
                return webhookUrl.isEmpty() ? "webhook removal" : "webhook registration";
            }
            return "statement of link " + linkId + " from " + from + " to " + to;
        }
    }

    private SyncRequest nextRequest(Long connectionId) {
        BankConnection connection = connections.findById(connectionId).orElse(null);
        if (connection == null) {
            return null;
        }
        Instant now = clock.instant();
        String token = cipher.decrypt(connection.getEncryptedToken());
        boolean provider = connection.getAuthMode() == BankAuthMode.PROVIDER;
        boolean webhook = connection.getSyncMode() == SyncMode.WEBHOOK && !publicUrl.isEmpty();
        if (provider) {
            // Nothing to register per user: the webhook of the service covers every provider connection
            connection.setWebhookRegistered(connection.getSyncMode() == SyncMode.WEBHOOK && providerWebhooks());
        } else if (webhook != connection.isWebhookRegistered()) {
            connection.setLastRequestAt(now);
            // Only the hash of the secret is kept: the URL is known to Monobank alone
            String secret = TokenHasher.newToken();
            connection.setWebhookSecret(TokenHasher.hash(secret));
            return new SyncRequest(
                    token,
                    false,
                    webhook ? publicUrl + WEBHOOK_PATH + secret : "",
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    now,
                    false);
        }
        Instant due = connection.getNextSyncAt();
        if (due == null || due.isAfter(now)) {
            return null;
        }
        // Once a day the accounts are read again: a raised credit limit changes what the balances mean
        if (connection.getInfoRefreshedAt() == null
                || connection.getInfoRefreshedAt().isBefore(now.minus(INFO_REFRESH))) {
            connection.setLastRequestAt(now);
            return new SyncRequest(token, provider, null, null, null, null, null, null, null, now, true);
        }
        Optional<BankAccountLink> next = links.findByConnectionOrderByIdAsc(connection).stream()
                .filter(link -> link.getAccount() != null)
                .filter(link -> link.getGapTo() != null || link.getSyncedUntil().isBefore(due))
                .min(Comparator.comparing(BankAccountLink::getSyncedUntil));
        if (next.isEmpty()) {
            connection.setNextSyncAt(SyncSchedule.next(connection, now));
            return null;
        }
        BankAccountLink link = next.get();
        Instant from;
        Instant to;
        if (link.getGapTo() != null) {
            from = link.getSyncedUntil();
            to = link.getGapTo();
        } else {
            from = max(holdWindowStart(link), link.getHistoryFrom());
            to = min(from.plus(MAX_STATEMENT_PERIOD), now);
        }
        connection.setLastRequestAt(now);
        return new SyncRequest(
                token,
                provider,
                null,
                link.getId(),
                link.getExternalAccountId(),
                from,
                to,
                link.getGapTo(),
                link.getSyncedUntil(),
                now,
                false);
    }

    /** Takes the credit limits of the accounts as the bank says them now. */
    private void applyInfo(Long connectionId, ClientInfo info, Instant requestedAt) {
        BankConnection connection = connections.findLockedById(connectionId).orElse(null);
        if (connection == null) {
            return;
        }
        connection.setInfoRefreshedAt(requestedAt);
        connection.requestSucceeded();
        for (MonobankClient.BankAccount bankAccount : Lists.orEmpty(info.accounts())) {
            links.findByConnectionAndExternalAccountId(connection, bankAccount.id())
                    .ifPresent(link -> {
                        BigDecimal limit = Currencies.fromMinorUnits(bankAccount.creditLimit(), link.getCurrency());
                        link.setBankCreditLimit(limit);
                    });
        }
    }

    private void applyStatement(Long connectionId, SyncRequest request, List<StatementItem> items) {
        // Disconnected while the bank was asked
        BankConnection connection = connections.findLockedById(connectionId).orElse(null);
        if (connection == null) {
            return;
        }
        connection.requestSucceeded();
        BankAccountLink link = requestedLink(connectionId, request).orElse(null);
        if (link == null) {
            return;
        }
        Instant to = request.to();
        Instant now = request.requestedAt();
        importer.importItems(link.getAccount(), items, request.syncedUntil());

        Instant oldest = items.stream().mapToLong(StatementItem::time).min().stream()
                .mapToObj(Instant::ofEpochSecond)
                .findFirst()
                .orElse(to);
        // A full page that does not reach back to the operations imported before leaves a gap to load next
        if (items.size() >= MonobankClient.MAX_STATEMENT_ITEMS && oldest.isAfter(link.getSyncedUntil())) {
            link.setGap(oldest, link.getGapTarget() != null ? link.getGapTarget() : to);
        } else {
            if (items.size() < MonobankClient.MAX_STATEMENT_ITEMS) {
                importer.removeCancelledHolds(link.getAccount(), request.from(), to, items);
            }
            Instant target = link.getGapTarget() != null ? link.getGapTarget() : to;
            link.setSyncedUntil(target);
            link.setGap(null, null);
            if (!target.isBefore(now)) {
                items.stream()
                        .max(Comparator.comparingLong(StatementItem::time))
                        .ifPresent(newest -> link.setBankBalance(ownFunds(link, newest.balance())));
                alignCreatedAccount(link);
            }
        }
    }

    /**
     * Moves the link past a period of its history the bank will not give: it answered 400 to a month of one account
     * that it gave for the others. Asked again and again, that account stayed the most behind, and since the most
     * behind one is requested first, no other account was synchronized either.
     */
    private void skipPeriod(Long connectionId, SyncRequest request) {
        BankConnection connection = connections.findLockedById(connectionId).orElse(null);
        if (connection == null) {
            return;
        }
        connection.requestSucceeded();
        requestedLink(connectionId, request).ifPresent(link -> link.setSyncedUntil(request.to()));
    }

    /** The link the statement was asked for, unless it was unlinked or synchronized by someone else meanwhile. */
    private Optional<BankAccountLink> requestedLink(Long connectionId, SyncRequest request) {
        return links.findById(request.linkId())
                .filter(link -> link.getConnection().getId().equals(connectionId))
                .filter(link -> link.getAccount() != null
                        && link.getSyncedUntil().equals(request.syncedUntil())
                        && Objects.equals(link.getGapTo(), request.gapTo()));
    }

    /** Imports an operation pushed by Monobank. Unknown secrets and accounts are ignored. */
    @Transactional
    public void handleWebhook(String secret, String externalAccountId, StatementItem item) {
        connections
                .findLockedByProviderAndWebhookSecret(BankProvider.MONOBANK, TokenHasher.hash(secret))
                .flatMap(connection -> links.findByConnectionAndExternalAccountId(connection, externalAccountId))
                .filter(link -> link.getAccount() != null)
                .ifPresent(link -> importPushed(link, item));
    }

    private void importPushed(BankAccountLink link, StatementItem item) {
        importer.importItems(link.getAccount(), List.of(item), null);
        link.setBankBalance(ownFunds(link, item.balance()));
    }

    /**
     * Imports an operation pushed to the webhook of the service, into every provider connection in the webhook mode
     * that synchronizes the account. A wrong secret and unknown accounts are ignored.
     */
    @Transactional
    public void handleProviderWebhook(String secret, String externalAccountId, StatementItem item) {
        if (!providerWebhooks() || !Secrets.same(providerWebhookSecret, secret)) {
            return;
        }
        for (BankAccountLink found :
                links.findByExternalAccountIdAndConnectionAuthMode(externalAccountId, BankAuthMode.PROVIDER)) {
            connections
                    .findLockedById(found.getConnection().getId())
                    .filter(connection -> connection.getSyncMode() == SyncMode.WEBHOOK)
                    .flatMap(connection -> links.findByConnectionAndExternalAccountId(connection, externalAccountId))
                    .filter(link -> link.getAccount() != null)
                    .ifPresent(link -> importPushed(link, item));
        }
    }

    /**
     * Sets the webhook of the service at the bank, when the bank can reach the server; the bank then pushes the
     * operations of every provider connection. Called on start, as the URL depends on the configuration.
     */
    public void registerProviderWebhook() {
        if (!providerWebhooks()) {
            return;
        }
        try {
            client.setProviderWebhook(publicUrl + PROVIDER_WEBHOOK_PATH + providerWebhookSecret);
            log.info("Monobank provider webhook is set");
        } catch (ApiException e) {
            // The daily synchronization still brings the operations
            log.warn("Monobank provider webhook was not set: {}", e.code());
        }
    }

    /**
     * Ids of the connections that have something to do (a due synchronization, the webhook to register or remove)
     * and may make a request now: without exceeding the Monobank limit, and after the pause of the failed requests.
     */
    @Transactional(readOnly = true)
    public List<Long> dueConnections() {
        Instant now = clock.instant();
        return connections
                .findDue(BankProvider.MONOBANK, now, now.minus(REQUEST_INTERVAL), !publicUrl.isEmpty())
                .stream()
                .filter(connection -> !nextRequestAt(connection).isAfter(now))
                .map(BankConnection::getId)
                .toList();
    }

    /** The earliest moment of the next request; a connection that made none may ask at once. */
    private static Instant nextRequestAt(BankConnection connection) {
        if (connection.getLastRequestAt() == null) {
            return Instant.MIN;
        }
        // 61 seconds, then 2, 4, 8, 16 and 32 minutes, then an hour
        Duration pause = REQUEST_INTERVAL.multipliedBy(1L << Math.min(connection.getFailures(), 6));
        return connection.getLastRequestAt().plus(pause.compareTo(MAX_RETRY_PAUSE) > 0 ? MAX_RETRY_PAUSE : pause);
    }

    @Transactional
    public void recordError(Long connectionId, String error) {
        connections.findById(connectionId).ifPresent(connection -> {
            connection.setLastRequestAt(clock.instant());
            connection.requestFailed(error);
        });
    }

    private void linkCard(Long userId, BankConnection connection, BankAccount bankAccount, Instant syncFrom) {
        String currency = Currencies.byNumericCode(bankAccount.currencyCode());
        if (currency == null) {
            return;
        }
        List<String> cardNumbers = Lists.orEmpty(bankAccount.maskedPan()).stream()
                .filter(pan -> pan.length() >= 4)
                .map(pan -> pan.substring(pan.length() - 4))
                .toList();
        String title = "Monobank " + bankAccount.type() + (cardNumbers.isEmpty() ? "" : " *" + cardNumbers.get(0));
        BankAccountLink link = link(connection, bankAccount.id(), title, currency, syncFrom);
        BigDecimal creditLimit = Currencies.fromMinorUnits(bankAccount.creditLimit(), currency);
        if (link.getAccount() == null && link.getId() == null) {
            Account account = createdBefore(userId, bankAccount.id(), link)
                    .or(() -> accountService.findByCardNumbers(userId, currency, cardNumbers).stream()
                            .filter(candidate -> !isLinked(connection, candidate))
                            .findFirst())
                    .orElseGet(() -> {
                        Account created = new Account(
                                userId,
                                title,
                                // Monobank marks the accounts of a sole proprietor as "fop"
                                "fop".equalsIgnoreCase(bankAccount.type())
                                        ? AccountType.FOP
                                        : creditLimit.signum() > 0 ? AccountType.CREDIT_CARD : AccountType.CARD,
                                currency);
                        created.setExternal(SOURCE, bankAccount.id());
                        created.setCardNumbers(cardNumbers.isEmpty() ? null : cardNumbers);
                        if (creditLimit.signum() > 0) {
                            created.setCreditLimit(creditLimit);
                        }
                        return accounts.save(created);
                    });
            link.setAccount(account);
        }
        link.setBankCreditLimit(creditLimit);
        link.setBankBalance(ownFunds(link, bankAccount.balance()));
        links.save(link);
    }

    private void linkJar(Long userId, BankConnection connection, Jar jar, Instant syncFrom) {
        String currency = Currencies.byNumericCode(jar.currencyCode());
        if (currency == null) {
            return;
        }
        BankAccountLink link = link(connection, jar.id(), jar.title(), currency, syncFrom);
        if (link.getAccount() == null && link.getId() == null) {
            link.setAccount(createdBefore(userId, jar.id(), link).orElseGet(() -> {
                Account account = new Account(userId, jar.title(), AccountType.SAVINGS, currency);
                account.setExternal(SOURCE, jar.id());
                return accounts.save(account);
            }));
        }
        link.setBankBalance(Currencies.fromMinorUnits(jar.balance(), currency));
        links.save(link);
    }

    /** The usual window of recent days, reaching back to the oldest hold still open, within limits. */
    private Instant holdWindowStart(BankAccountLink link) {
        Instant start = link.getSyncedUntil().minus(HOLD_WINDOW);
        LocalDate oldestHold = transactions.findOldestHoldDate(link.getAccount(), TransactionSource.MONOBANK);
        if (oldestHold != null) {
            Instant holdStart =
                    oldestHold.atStartOfDay(MonobankStatementImporter.BANK_ZONE).toInstant();
            Instant limit = link.getSyncedUntil().minus(MAX_HOLD_WINDOW);
            start = min(start, max(holdStart, limit));
        }
        return start;
    }

    /**
     * The account created for the bank account by an earlier connection, which was disconnected since. Its opening
     * balance was aligned then and may have been corrected by the user since, so it is not aligned again.
     */
    private Optional<Account> createdBefore(Long userId, String externalId, BankAccountLink link) {
        Optional<Account> account = accounts.findByUserIdAndExternalSourceAndExternalId(userId, SOURCE, externalId);
        account.ifPresent(found -> link.setBalanceAligned(true));
        return account;
    }

    private BankAccountLink link(
            BankConnection connection, String externalId, String title, String currency, Instant syncFrom) {
        BankAccountLink link = links.findByConnectionAndExternalAccountId(connection, externalId)
                .orElseGet(() -> new BankAccountLink(connection, externalId, title, currency, syncFrom));
        link.setTitle(title);
        return link;
    }

    private boolean isLinked(BankConnection connection, Account account) {
        return connection.getId() != null
                && links.findByConnectionOrderByIdAsc(connection).stream()
                        .anyMatch(link -> link.getAccount() != null
                                && link.getAccount().getId().equals(account.getId()));
    }

    /**
     * An account created for the bank account has no history before the first imported operation; once the history
     * is loaded, its opening balance is set so that the balance equals the bank balance. This is done only once, so
     * that later corrections by the user are kept.
     */
    private void alignCreatedAccount(BankAccountLink link) {
        Account account = link.getAccount();
        if (link.isBalanceAligned()
                || link.getBankBalance() == null
                || !SOURCE.equals(account.getExternalSource())
                || !link.getExternalAccountId().equals(account.getExternalId())) {
            return;
        }
        accountService.alignBalance(account, link.getBankBalance());
        link.setBalanceAligned(true);
    }

    private ConnectionResponse status(BankConnection connection) {
        Map<Long, BigDecimal> balances = accountService.ledgerBalances(connection.getUserId());
        List<LinkResponse> linkResponses = links.findByConnectionOrderByIdAsc(connection).stream()
                .map(link -> {
                    BigDecimal balance = link.getAccount() == null
                            ? null
                            : balances.get(link.getAccount().getId());
                    // Shows that operations are missing, e.g. after the user deleted or changed imported ones
                    BigDecimal difference = balance == null || link.getBankBalance() == null
                            ? null
                            : link.getBankBalance().subtract(balance);
                    return new LinkResponse(
                            link.getId(),
                            link.getTitle(),
                            link.getCurrency(),
                            link.getAccount() == null ? null : link.getAccount().getId(),
                            link.getAccount() == null ? null : link.getAccount().getName(),
                            link.getSyncedUntil(),
                            link.getBankBalance(),
                            balance,
                            difference);
                })
                .toList();
        return new ConnectionResponse(
                connection.getClientName(),
                connection.getCreatedAt(),
                connection.getLastRequestAt(),
                connection.getLastError(),
                connection.isWebhookRegistered(),
                connection.getSyncMode(),
                connection.getWindowStart(),
                connection.getWindowEnd(),
                connection.getDailyAt(),
                connection.getNextSyncAt(),
                connection.getLastRequestAt() == null ? null : nextRequestAt(connection),
                linkResponses);
    }

    private BankConnection connection(Long userId) {
        return connections
                .findByUserIdAndProvider(userId, BankProvider.MONOBANK)
                .orElseThrow(ApiException::notFound);
    }

    /** For a credit card the bank balance includes the credit limit; the own funds are without it. */
    private static BigDecimal ownFunds(BankAccountLink link, long balanceMinorUnits) {
        BigDecimal balance = Currencies.fromMinorUnits(balanceMinorUnits, link.getCurrency());
        return link.getBankCreditLimit() == null ? balance : balance.subtract(link.getBankCreditLimit());
    }

    private static Instant min(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }

    private static Instant max(Instant a, Instant b) {
        return a.isAfter(b) ? a : b;
    }

    /** The hash of a secret nobody knows, until the webhook is registered with a new one. */
    private static String unusedSecret() {
        return TokenHasher.hash(TokenHasher.newToken());
    }
}

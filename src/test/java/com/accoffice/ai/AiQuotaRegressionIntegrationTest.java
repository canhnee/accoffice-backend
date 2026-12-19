package com.accoffice.ai;

import com.accoffice.ai.config.AiProperties;
import com.accoffice.ai.gateway.AiGatewayClient;
import com.accoffice.ai.usage.AiCallBudget;
import com.accoffice.ai.usage.AiQuotaPolicyService;
import com.accoffice.ai.usage.AiUsageService;
import com.accoffice.auth.model.User;
import com.accoffice.auth.model.UserRole;
import com.accoffice.auth.repository.UserRepository;
import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties = {
        "spring.datasource.url=${TEST_DB_URL}",
        "spring.flyway.target=${TEST_FLYWAY_TARGET:21}",
        "BOOTSTRAP_ADMIN_PASSWORD=",
        "app.ai.daily-chat-limit=20",
        "app.ai.daily-ocr-limit=10",
        "app.ai.base-url=http://127.0.0.1:1",
        "app.ai.api-key=test-only",
        "app.ai.chat-model=test-only",
        "app.ai.request-timeout-seconds=5",
        "app.ai.max-retries=0"
})
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = "jdbc:postgresql://.+/\\w+_test")
class AiQuotaRegressionIntegrationTest {
    private static final int RACE_PARTICIPANTS = 5;

    @Autowired UserRepository users;
    @Autowired JdbcClient db;
    @Autowired AiQuotaPolicyService quotaPolicy;
    @Autowired AiUsageService usage;

    private final List<Long> userIds = new ArrayList<>();
    private long adminId;
    private AiQuotaPolicyService.Policy originalPolicy;

    @BeforeEach
    void setUp() {
        originalPolicy = quotaPolicy.policy();
        adminId = createUser("ai_quota_regression_admin", UserRole.ADMIN);
    }

    @AfterEach
    void cleanUp() {
        AiQuotaPolicyService.Policy current = quotaPolicy.policy();
        if (current.chatLimit() != originalPolicy.chatLimit()
                || current.ocrLimit() != originalPolicy.ocrLimit()
                || !java.util.Objects.equals(current.tokenLimit(), originalPolicy.tokenLimit())) {
            quotaPolicy.updateDefaults(originalPolicy.chatLimit(), originalPolicy.ocrLimit(),
                    originalPolicy.tokenLimit(), Long.toString(current.version()), adminId);
        }
        for (long userId : userIds) {
            db.sql("DELETE FROM activity_log WHERE user_id=?").param(userId).update();
            db.sql("DELETE FROM users WHERE id=?").param(userId).update();
        }
        if (adminId != 0) {
            db.sql("DELETE FROM activity_log WHERE user_id=?").param(adminId).update();
            db.sql("DELETE FROM users WHERE id=?").param(adminId).update();
        }
        userIds.clear();
        adminId = 0;
    }

    @Test
    void simultaneousDefaultUpdatesUsingOneVersionHaveExactlyOneWinner() throws Exception {
        AiQuotaPolicyService.Policy base = quotaPolicy.policy();
        List<UpdateAttempt> attempts = race(RACE_PARTICIPANTS, index ->
                quotaPolicy.updateDefaults(30 + index, 10 + index, (long) (index + 1),
                        Long.toString(base.version()), adminId));

        assertOneWinner(attempts);
        AiQuotaPolicyService.Policy current = quotaPolicy.policy();
        UpdateAttempt winner = attempts.stream().filter(UpdateAttempt::success).findFirst().orElseThrow();
        assertEquals(30L + winner.index(), current.chatLimit());
        assertEquals(10L + winner.index(), current.ocrLimit());
        assertEquals(1L + winner.index(), current.tokenLimit());
        assertEquals(1, db.sql("SELECT COUNT(*) FROM activity_log WHERE user_id=? AND action='AI_QUOTA_DEFAULTS_UPDATED'")
                .param(adminId).query(Long.class).single());
    }

    @Test
    void simultaneousAccountUpdatesAreAtomicForMissingAndExistingRowsAndStaleDefaults() throws Exception {
        long newAccount = createUser("ai_quota_new_account", UserRole.USER);
        String missingRowVersion = quotaPolicy.effective(newAccount).version();
        List<UpdateAttempt> missingRowAttempts = race(RACE_PARTICIPANTS, index ->
                quotaPolicy.updateUser(newAccount, 30L + index, 10L + index, (long) index, true,
                        missingRowVersion, true, true, true, true, adminId));
        assertOneWinner(missingRowAttempts);
        UpdateAttempt missingRowWinner = missingRowAttempts.stream().filter(UpdateAttempt::success).findFirst().orElseThrow();
        assertEquals(30L + missingRowWinner.index(), quotaPolicy.effective(newAccount).effectiveChatLimit());

        long existingAccount = createUser("ai_quota_existing_account", UserRole.USER);
        AiQuotaPolicyService.Effective initial = quotaPolicy.effective(existingAccount);
        quotaPolicy.updateUser(existingAccount, 40L, null, null, true, initial.version(),
                true, false, false, true, adminId);
        String existingRowVersion = quotaPolicy.effective(existingAccount).version();
        List<UpdateAttempt> existingRowAttempts = race(RACE_PARTICIPANTS, index ->
                quotaPolicy.updateUser(existingAccount, 50L + index, 10L + index, (long) index, true,
                        existingRowVersion, true, true, true, true, adminId));
        assertOneWinner(existingRowAttempts);
        UpdateAttempt existingRowWinner = existingRowAttempts.stream().filter(UpdateAttempt::success).findFirst().orElseThrow();
        assertEquals(50L + existingRowWinner.index(), quotaPolicy.effective(existingAccount).effectiveChatLimit());

        long staleAccount = createUser("ai_quota_stale_defaults", UserRole.USER);
        String openedVersion = quotaPolicy.effective(staleAccount).version();
        AiQuotaPolicyService.Policy policy = quotaPolicy.policy();
        quotaPolicy.updateDefaults(policy.chatLimit() + 1, policy.ocrLimit(), policy.tokenLimit(),
                Long.toString(policy.version()), adminId);
        BusinessException conflict = assertThrows(BusinessException.class, () ->
                quotaPolicy.updateUser(staleAccount, 1L, null, null, true, openedVersion,
                        true, false, false, true, adminId));
        assertEquals("QUOTA_VERSION_CONFLICT", conflict.getErrorCode().name());
        assertFalse(db.sql("SELECT EXISTS(SELECT 1 FROM ai_user_quotas WHERE user_id=?)")
                .param(staleAccount).query(Boolean.class).single());
    }

    @Test
    void concurrentRequestsForTheLastChatTurnWinOnceAndDuplicateRequestIsIdempotent() throws Exception {
        long account = createUser("ai_quota_last_turn", UserRole.USER);
        setChatOverride(account, 1L);
        UUID[] requestIds = {UUID.randomUUID(), UUID.randomUUID()};

        List<UpdateAttempt> attempts = race(2, index ->
                usage.reserve(account, requestIds[index], null, "CHAT"));

        assertEquals(1, attempts.stream().filter(UpdateAttempt::success).count());
        UpdateAttempt rejected = attempts.stream().filter(attempt -> !attempt.success()).findFirst().orElseThrow();
        assertEquals("CHAT_LIMIT_REACHED", rejected.error());
        UUID winnerRequest = requestIds[attempts.stream().filter(UpdateAttempt::success).findFirst().orElseThrow().index()];
        assertTrue(usage.reserve(account, winnerRequest, null, "CHAT").duplicate());
        assertEquals(1L, counter(account, "chat_reserved"));
        assertEquals(LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh")),
                db.sql("SELECT usage_day FROM ai_usage_logs WHERE user_id=? AND request_id=?")
                        .params(account, winnerRequest).query(LocalDate.class).single());
    }

    @Test
    void previewCountsOnlyEffectiveChangesForAccountsAThroughDAndDoesNotWrite() {
        AiQuotaPolicyService.Policy current = quotaPolicy.policy();
        AiQuotaPolicyService.Policy baseline = quotaPolicy.updateDefaults(20, current.ocrLimit(),
                current.tokenLimit(), Long.toString(current.version()), adminId);
        long accountA = createUser("ai_quota_A", UserRole.USER);
        long accountB = createUser("ai_quota_B", UserRole.USER);
        long accountC = createUser("ai_quota_C", UserRole.USER);
        long accountD = createUser("ai_quota_D", UserRole.USER);

        setChatOverride(accountB, 50L);
        setOcrOverride(accountC, 3L);
        setChatOverride(accountD, 0L);
        setChatOverride(adminId,30L);
        long expectedChatChanges=0;
        for(Long id:db.sql("SELECT id FROM users").query(Long.class).list()) {
            AiQuotaPolicyService.Effective effective=quotaPolicy.effective(id);
            long after=effective.chatLimit()==null?30:effective.chatLimit();
            if(!java.util.Objects.equals(effective.effectiveChatLimit(),after))expectedChatChanges++;
        }

        long policyXminBefore = db.sql("SELECT xmin::text::bigint FROM ai_quota_policies WHERE id=1")
                .query(Long.class).single();
        long auditCountBefore = db.sql("SELECT COUNT(*) FROM activity_log WHERE action LIKE 'AI_QUOTA_%'")
                .query(Long.class).single();
        AiQuotaPolicyService.Change affected = quotaPolicy.preview(30, baseline.ocrLimit(),
                baseline.tokenLimit(), Long.toString(baseline.version()));
        long policyXminAfter = db.sql("SELECT xmin::text::bigint FROM ai_quota_policies WHERE id=1")
                .query(Long.class).single();

        assertEquals(new AiQuotaPolicyService.Change(expectedChatChanges, 0, 0), affected);
        assertEquals(20L,quotaPolicy.effective(accountA).effectiveChatLimit());
        assertEquals(50L,quotaPolicy.effective(accountB).effectiveChatLimit());
        assertEquals(20L,quotaPolicy.effective(accountC).effectiveChatLimit());
        assertEquals(0L,quotaPolicy.effective(accountD).effectiveChatLimit());
        assertEquals(baseline.version(), quotaPolicy.policy().version());
        assertEquals(policyXminBefore, policyXminAfter);
        assertEquals(auditCountBefore, db.sql("SELECT COUNT(*) FROM activity_log WHERE action LIKE 'AI_QUOTA_%'")
                .query(Long.class).single());
    }

    @Test
    void recoveryKeepsEveryMissingUsageReservationAndIsIdempotentByAccountAndDay() throws Exception {
        long accountA = createUser("ai_quota_recovery_A", UserRole.USER);
        long accountB = createUser("ai_quota_recovery_B", UserRole.USER);
        UUID a1 = reservePendingTokens(accountA, 216, 1_900);
        UUID a2 = reservePendingTokens(accountA, 223, 1_900);
        UUID aCurrent = reservePendingTokens(accountA, 1, 400);
        UUID b1 = reservePendingTokens(accountB, 0, 900);
        db.sql("""
                UPDATE ai_usage_logs SET created_at=now()-interval '1000 seconds'
                WHERE request_id IN (?,?,?)
                """).params(a1, a2, b1).update();

        recoverConcurrently();
        assertEquals(4_640L, reservedTokens(accountA));
        assertEquals(900L, reservedTokens(accountB));
        assertEquals(1L, counter(accountA, "chat_reserved"));
        assertEquals(0L, counter(accountB, "chat_reserved"));
        assertTrue(pending(accountA));
        assertTrue(pending(accountB));

        db.sql("UPDATE ai_usage_logs SET completed_at=now()-interval '1000 seconds' WHERE request_id IN (?,?,?)")
                .params(a1, a2, b1).update();
        recoverConcurrently();
        assertEquals(4_640L, reservedTokens(accountA));
        assertEquals(900L, reservedTokens(accountB));
        assertEquals(1L, counter(accountA, "chat_reserved"));
        assertEquals(0L, counter(accountB, "chat_reserved"));
        assertTrue(pending(accountA));
        assertTrue(pending(accountB));
        assertEquals("RESERVED", status(accountA, aCurrent));
    }

    @Test
    void everyGatewayFallbackRequiresAnotherTokenReservationBeforeSend() throws Exception {
        long account = createUser("ai_quota_gateway_budget", UserRole.USER);
        AiQuotaPolicyService.Effective current=quotaPolicy.effective(account);
        quotaPolicy.updateUser(account,null,null,400L,true,current.version(),false,false,true,true,adminId);
        UUID requestId=UUID.randomUUID();
        usage.reserve(account,requestId,null,"CHAT");
        HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        java.util.concurrent.atomic.AtomicInteger requests=new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/v1/chat/completions",exchange->{
            requests.incrementAndGet();
            byte[] body="{\"error\":{\"message\":\"model not found\"}}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(404,body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            AiProperties properties=new AiProperties();
            properties.setBaseUrl("http://127.0.0.1:"+server.getAddress().getPort());
            properties.setApiKey("test-only");
            properties.setRequestTimeoutSeconds(5);
            properties.setMaxRetries(0);
            AiGatewayClient gateway=new AiGatewayClient(properties,new ObjectMapper());
            BusinessException blocked=assertThrows(BusinessException.class,()->gateway.complete(
                    List.of("missing","fallback"),List.of(new AiGatewayClient.Message("user","synthetic")),
                    200,0.0,AiCallBudget.forRequest(usage, account,requestId)));
            assertEquals(ErrorCode.CHAT_TOKEN_LIMIT_REACHED,blocked.getErrorCode());
            assertEquals(1,requests.get(),"The fallback must not reach Gateway after its reservation is denied.");
            usage.finish(account,requestId,"FAILED",null,0,0,"CHAT_TOKEN_LIMIT_REACHED");
            assertTrue(usage.usage(account).tokenReconciliationPending());
            assertTrue(usage.usage(account).chatTokensReserved()>0);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void concurrentGatewayCallsCannotReserveTheSameLastTokens() throws Exception {
        long account = createUser("ai_quota_last_tokens", UserRole.USER);
        quotaPolicy.updateUser(account, 10L, null, 2L, true, quotaPolicy.effective(account).version(),
                true, false, true, true, adminId);
        AiCallBudget[] budgets = new AiCallBudget[5];
        for (int i = 0; i < budgets.length; i++) {
            UUID id = UUID.randomUUID();
            usage.reserve(account, id, null, "CHAT");
            budgets[i] = AiCallBudget.forRequest(usage, account, id);
        }
        List<UpdateAttempt> attempts = race(budgets.length, i -> budgets[i].reserve(1, 1));
        assertEquals(1, attempts.stream().filter(UpdateAttempt::success).count());
        assertEquals(4, attempts.stream().filter(a -> "CHAT_TOKEN_LIMIT_REACHED".equals(a.error())).count());
        assertEquals(2L, usage.usage(account).chatTokensReserved());
    }

    @Test
    void overReservationUsageIsRecordedAndBlocksTheNextModelCall() {
        long account=createUser("ai_quota_overage",UserRole.USER);
        AiQuotaPolicyService.Effective current=quotaPolicy.effective(account);
        quotaPolicy.updateUser(account,null,null,2L,true,current.version(),false,false,true,true,adminId);
        UUID requestId=UUID.randomUUID();
        usage.reserve(account,requestId,null,"CHAT");
        AiCallBudget budget=AiCallBudget.forRequest(usage, account,requestId);
        AiCallBudget.Reservation reservation=budget.reserve(1,1);
        budget.reconcile(reservation,5,0,true);
        usage.finish(account,requestId,"SUCCEEDED","mock",5,0,null);

        assertEquals(5L,usage.usage(account).chatTokensUsed());
        assertEquals(0L,usage.usage(account).chatTokensReserved());
        assertEquals(1L,db.sql("SELECT COUNT(*) FROM activity_log WHERE user_id=? AND action='AI_TOKEN_RESERVATION_EXCEEDED' AND detail LIKE ?")
                .params(account,"%overage=3%").query(Long.class).single());
        UUID nextRequest=UUID.randomUUID();
        usage.reserve(account,nextRequest,null,"CHAT");
        BusinessException blocked=assertThrows(BusinessException.class,()->AiCallBudget.forRequest(usage, account,nextRequest).reserve(1,1));
        assertEquals(ErrorCode.CHAT_TOKEN_LIMIT_REACHED,blocked.getErrorCode());
        usage.finish(account,nextRequest,"FAILED",null,0,0,blocked.getErrorCode().name());
    }

    private UUID reservePendingTokens(long userId, int inputCharacters, long outputTokens) {
        UUID requestId = UUID.randomUUID();
        usage.reserve(userId, requestId, null, "CHAT");
        com.accoffice.ai.usage.AiCallBudget.Reservation reservation =
                usage.reserveModelCall(userId, requestId, inputCharacters, outputTokens);
        usage.reconcileModelCall(userId, requestId, reservation, 0, 0, false);
        return requestId;
    }

    private void recoverConcurrently() throws Exception {
        var executor = Executors.newFixedThreadPool(2);
        var barrier = new CyclicBarrier(2);
        try {
            Callable<Void> recover = () -> {
                barrier.await(10, TimeUnit.SECONDS);
                usage.recoverAbandonedReservations();
                return null;
            };
            var first = executor.submit(recover);
            var second = executor.submit(recover);
            first.get(20, TimeUnit.SECONDS);
            second.get(20, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
    }

    private void setChatOverride(long userId, Long chatLimit) {
        AiQuotaPolicyService.Effective current = quotaPolicy.effective(userId);
        quotaPolicy.updateUser(userId, chatLimit, null, null, null, current.version(),
                true, false, false, false, adminId);
    }

    private void setOcrOverride(long userId, Long ocrLimit) {
        AiQuotaPolicyService.Effective current = quotaPolicy.effective(userId);
        quotaPolicy.updateUser(userId, null, ocrLimit, null, null, current.version(),
                false, true, false, false, adminId);
    }

    private List<UpdateAttempt> race(int participants, IndexedUpdate update) throws Exception {
        var executor = Executors.newFixedThreadPool(participants);
        var barrier = new CyclicBarrier(participants);
        try {
            List<java.util.concurrent.Future<UpdateAttempt>> futures = new ArrayList<>();
            for (int i = 0; i < participants; i++) {
                int index = i;
                futures.add(executor.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    try {
                        update.apply(index);
                        return UpdateAttempt.success(index, 30L + index, 10L + index, (long) index);
                    } catch (BusinessException error) {
                        return UpdateAttempt.conflict(index, error.getErrorCode().name());
                    }
                }));
            }
            List<UpdateAttempt> results = new ArrayList<>();
            for (var future : futures) results.add(future.get(20, TimeUnit.SECONDS));
            return results;
        } finally {
            executor.shutdownNow();
        }
    }

    private static void assertOneWinner(List<UpdateAttempt> attempts) {
        assertEquals(RACE_PARTICIPANTS, attempts.size());
        assertEquals(1, attempts.stream().filter(UpdateAttempt::success).count());
        assertEquals(4, attempts.stream().filter(attempt -> !attempt.success()).count());
        assertTrue(attempts.stream().filter(attempt -> !attempt.success())
                .allMatch(attempt -> "QUOTA_VERSION_CONFLICT".equals(attempt.error())));
    }

    private long createUser(String prefix, UserRole role) {
        User user = new User();
        user.setUsername(prefix + "_" + UUID.randomUUID().toString().substring(0, 8));
        user.setEmail(user.getUsername() + "@example.org");
        user.setPasswordHash("test-only-hash");
        user.setRole(role);
        user.setFullName(prefix);
        long id = users.saveAndFlush(user).getId();
        if (role != UserRole.ADMIN) userIds.add(id);
        return id;
    }

    private long reservedTokens(long userId) {
        return db.sql("SELECT chat_tokens_reserved FROM ai_usage_counters WHERE user_id=? AND usage_day=(now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date")
                .param(userId).query(Long.class).single();
    }

    private long counter(long userId, String column) {
        if (!List.of("chat_reserved", "chat_used", "ocr_reserved").contains(column)) throw new IllegalArgumentException(column);
        return db.sql("SELECT " + column + " FROM ai_usage_counters WHERE user_id=? AND usage_day=(now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date")
                .param(userId).query(Long.class).single();
    }

    private boolean pending(long userId) {
        return db.sql("SELECT EXISTS(SELECT 1 FROM ai_usage_logs WHERE user_id=? AND token_reconciliation_pending)")
                .param(userId).query(Boolean.class).single();
    }

    private String status(long userId, UUID requestId) {
        return db.sql("SELECT status FROM ai_usage_logs WHERE user_id=? AND request_id=?")
                .params(userId, requestId).query(String.class).single();
    }

    @FunctionalInterface
    private interface IndexedUpdate {
        void apply(int index);
    }

    private record UpdateAttempt(int index, boolean success, Long chatLimit, Long ocrLimit,
                                 Long tokenLimit, String error) {
        static UpdateAttempt success(int index, Long chat, Long ocr, Long token) {
            return new UpdateAttempt(index, true, chat, ocr, token, null);
        }
        static UpdateAttempt conflict(int index, String error) {
            return new UpdateAttempt(index, false, null, null, null, error);
        }
    }
}

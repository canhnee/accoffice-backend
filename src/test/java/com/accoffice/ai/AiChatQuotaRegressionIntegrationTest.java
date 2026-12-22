package com.accoffice.ai;

import com.accoffice.ai.chat.AiChatService;
import com.accoffice.tax.BusinessLookup;
import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import static org.mockito.Mockito.*;
import com.accoffice.ai.usage.AiUsageService;
import com.accoffice.auth.model.User;
import com.accoffice.auth.model.UserRole;
import com.accoffice.auth.repository.UserRepository;
import com.accoffice.common.security.JwtTokenProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
        "spring.datasource.url=${TEST_DB_URL}",
        "spring.flyway.target=${TEST_FLYWAY_TARGET:26}",
        "server.address=127.0.0.1",
        "BOOTSTRAP_ADMIN_PASSWORD=",
        "app.jwt.secret=accoffice-local-ai-quota-regression-test-signing-key",
        "app.ai.chat-model=mock-stream",
        "app.ai.request-timeout-seconds=5",
        "app.ai.max-retries=0",
        "app.ai.rag-enabled=false"
})
@EnabledIfEnvironmentVariable(named="TEST_DB_URL",matches="jdbc:postgresql://.+/\\w+_test")
class AiChatQuotaRegressionIntegrationTest {
    private static final AtomicInteger GATEWAY_REQUESTS=new AtomicInteger();
    private static volatile StreamScenario scenario;
    private static volatile String plannerPayload;
    private static final HttpServer gatewayServer=startMockGateway();

    @Autowired UserRepository users;
    @Autowired JdbcClient db;
    @Autowired AiChatService chat;
    @MockitoBean BusinessLookup registry;
    @Autowired AiUsageService usage;
    @Autowired JwtTokenProvider tokens;
    @Autowired ObjectMapper mapper;
    @LocalServerPort int port;

    private long userId;
    private UUID requestId;

    @DynamicPropertySource
    static void gatewayProperties(DynamicPropertyRegistry registry) {
        registry.add("app.ai.base-url",()->"http://127.0.0.1:"+gatewayServer.getAddress().getPort());
        registry.add("app.ai.api-key",()->"local-test-only");
    }

    @AfterAll
    static void stopMockGateway() {
        gatewayServer.stop(0);
    }

    @AfterEach
    void cleanUp() {
        StreamScenario active=scenario;
        if(active!=null)active.allowUsage.countDown();
        if(userId!=0)db.sql("DELETE FROM users WHERE id=?").param(userId).update();
        userId=0;
        scenario=null;
        plannerPayload=null;
    }

    @Test
    void nonAdminCannotReadAdminQuotaApi() throws Exception {
        TestSession session=createSession();
        HttpRequest request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/admin/ai/quotas/defaults"))
                .header("Authorization","Bearer "+session.accessToken())
                .GET()
                .build();
        HttpResponse<String> response=HttpClient.newHttpClient().send(request,HttpResponse.BodyHandlers.ofString());
        assertEquals(403,response.statusCode());
    }

    @Test
    void stopAfterClientReceivesDeltaConsumesOneTurnEvenWhenUsageIsDelayed() throws Exception {
        StreamScenario active=new StreamScenario(true);
        scenario=active;
        TestSession session=createSession();
        requestId=UUID.randomUUID();

        try(InputStream response=openChat(session)) {
            BufferedReader reader=new BufferedReader(new InputStreamReader(response,StandardCharsets.UTF_8));
            assertTrue(active.deltaSent.await(10,TimeUnit.SECONDS),"Mock Gateway did not send its first delta.");
            boolean sawDelta=false;
            String line;
            while((line=reader.readLine())!=null) {
                if(line.startsWith("event:delta")) {
                    sawDelta=true;
                    assertTrue(reader.readLine().contains("HELIX"));
                    break;
                }
            }
            assertTrue(sawDelta,"The client must receive HELIX before stop is requested.");
            HttpResponse<String> stopped=stopChat(session);
            assertEquals(200,stopped.statusCode());
            chat.stop(userId,requestId);
            active.allowUsage.countDown();
            awaitStatus("STOPPED");
        }

        assertEquals(1L,usage.usage(userId).chatUsed());
        assertEquals(0L,usage.usage(userId).chatReserved());
        assertTrue(usage.usage(userId).tokenReconciliationPending());
        assertEquals(1,GATEWAY_REQUESTS.get());
    }

    @Test
    void stopBeforeFirstDeltaRefundsTurnAndRepeatedStopDoesNotDoubleFinalize() throws Exception {
        StreamScenario active=new StreamScenario(false);
        scenario=active;
        TestSession session=createSession();
        requestId=UUID.randomUUID();

        try(InputStream response=openChat(session)) {
            assertTrue(active.requestStarted.await(10,TimeUnit.SECONDS),"Mock Gateway did not receive the request.");
            assertEquals(200,stopChat(session).statusCode());
            chat.stop(userId,requestId);
            chat.stop(userId,requestId);
            active.allowUsage.countDown();
            awaitStatus("STOPPED");
        }

        assertEquals(0L,usage.usage(userId).chatUsed());
        assertEquals(0L,usage.usage(userId).chatReserved());
        assertEquals(1,GATEWAY_REQUESTS.get());
    }

    @Test
    void batchAndFollowupsUseRegistryWithoutChatGateway() throws Exception {
        TestSession session = createSession();
        UUID conversation = chat.create(userId).id();
        String first = "0109732442", second = "0106235097", third = "0109083734";
        when(registry.lookup(first,userId)).thenReturn(new BusinessLookup.Result(first,"Alpha","","","","",""));
        when(registry.lookup(second,userId)).thenThrow(new BusinessException(ErrorCode.NOT_FOUND,"Không tìm thấy"));
        when(registry.lookup(third,userId)).thenReturn(new BusinessLookup.Result(third,"Gamma","","","","",""));
        String result = autoChat(session, conversation, "tra cứu mst "+first+"\n"+second+"\n"+third+"\n"+first);
        assertTrue(result.contains("Alpha") && result.contains(second) && result.contains("Gamma"));
        assertTrue(autoChat(session,conversation,first).contains("Alpha"));
        assertTrue(autoChat(session,conversation,third).contains("Gamma"));
        verify(registry,times(2)).lookup(first,userId);
        verify(registry).lookup(second,userId);
        verify(registry,times(2)).lookup(third,userId);
        verifyNoMoreInteractions(registry);
        assertEquals(0,GATEWAY_REQUESTS.get());
        assertEquals(3,usage.usage(userId).chatUsed());
    }

    @Test
    void navigationAndPersonalTotalsAreLocalAndScopedToTheSignedInAccount() throws Exception {
        createSession();
        long other = userId;
        TestSession session = createSession();
        UUID conversation = chat.create(userId).id();
        String prefix = "test/" + UUID.randomUUID() + "/";
        try {
            String nav = autoChat(session, conversation, "tính năng mẫu hóa đơn ở đâu");
            assertTrue(nav.contains("](/einvoice)"));
            String question = "tôi đã lưu bao nhiêu file rồi?";
            assertTrue(autoChat(session, conversation, question).contains("**0 tệp**"));
            for (String status : new String[]{"READY", "READY", "TEMPORARY", "TRASH", "UPLOADING", "CANCELLED", "PURGING"}) {
                db.sql("""
                        INSERT INTO files(section,prefix_path,name,mime,size,minio_key,is_internal,ready,scope,owner_id,status)
                        VALUES ('personal','',?, 'text/plain',1,?,true,true,'PERSONAL',?,?)
                        """).params(UUID.randomUUID()+".txt",prefix+UUID.randomUUID(),userId,status).update();
            }
            db.sql("""
                    INSERT INTO files(section,prefix_path,name,mime,size,minio_key,is_internal,ready,scope,owner_id,status)
                    VALUES ('personal','','other.txt','text/plain',1,?,true,true,'PERSONAL',?,'READY'),
                           ('phanmem','','shared.txt','text/plain',1,?,false,true,'SHARED',NULL,'READY')
                    """).params(prefix+"other",other,prefix+"shared").update();
            String count = autoChat(session, conversation, question);
            assertTrue(count.contains("**2 tệp**") && count.contains("1 tệp tạm") && count.contains("1 tệp trong thùng rác"),count);
            assertTrue(count.contains("](/library?tool=personal)"));
            assertFalse(count.contains(".txt"));
            assertEquals(4, db.sql("SELECT count(*) FROM ai_messages WHERE conversation_id=? AND local_only")
                    .param(conversation).query(Integer.class).single());
            assertEquals(0,GATEWAY_REQUESTS.get());
        } finally {
            db.sql("DELETE FROM files WHERE minio_key LIKE ?").param(prefix+"%").update();
            db.sql("DELETE FROM users WHERE id=?").param(other).update();
        }
    }

    @Test
    void vatFollowUpRequiresRecentUninterruptedConversation() throws Exception {
        TestSession session = createSession();
        UUID first = chat.create(userId).id();
        UUID second = chat.create(userId).id();
        String original = "Tách VAT 10% từ 1.100.000 đ";
        String next = "Còn VAT 8%?";
        assertTrue(autoChat(session, first, original).contains("1.000.000 đ"));
        assertTrue(autoChat(session, second, next).contains("Bạn nhập"));
        String answer = autoChat(session, first, next);
        assertTrue(answer.contains("1.018.519 đ") && answer.contains("81.481 đ"), answer);
        autoChat(session, first, "Tôi còn bao nhiêu lượt hỏi?");
        assertTrue(autoChat(session, first, next).contains("Bạn nhập"));
        autoChat(session, first, original);
        db.sql("UPDATE ai_messages SET created_at=now()-interval '16 minutes' WHERE conversation_id=?")
                .param(first).update();
        assertTrue(autoChat(session, first, next).contains("Bạn nhập"));
        assertEquals(0, GATEWAY_REQUESTS.get());
    }

    @Test
    void vatComparisonAndRateChangesStayLocal() throws Exception {
        TestSession session = createSession();
        UUID conversation = chat.create(userId).id();
        String comparison = autoChat(session, conversation, "So sánh VAT 8% và 10% cho 1 triệu");
        assertTrue(comparison.contains("1.080.000 đ") && comparison.contains("1.100.000 đ")
                && comparison.contains("20.000 đ"), comparison);
        String next = autoChat(session, conversation, "Còn 5%?");
        assertTrue(next.contains("1.050.000 đ"), next);
        assertTrue(autoChat(session, conversation, "Thế 0%?").contains("1.000.000 đ"));
        assertTrue(autoChat(session, conversation, "Còn 6%?").contains("Bạn nhập"));
        assertTrue(autoChat(session, conversation, "Còn 8%?").contains("Bạn nhập"));
        assertEquals(10, db.sql("SELECT count(*) FROM ai_messages WHERE conversation_id=? AND local_only")
                .param(conversation).query(Integer.class).single());
        assertEquals(0, GATEWAY_REQUESTS.get());
    }

    @Test
    void localPlanUsesOneTurnWithNoGatewayOrCrossAccountData() throws Exception {
        TestSession session = createSession();
        UUID conversation = chat.create(userId).id();
        String answer = autoChat(session, conversation,
                "Đếm tệp của tôi rồi cho biết còn bao nhiêu lượt AI; tính VAT 8% cho 1 triệu");
        assertTrue(answer.contains("**0 tệp**") && answer.contains("đang giữ 1")
                && answer.contains("1.080.000 đ"), answer);
        assertTrue(answer.indexOf("**0 tệp**") < answer.indexOf("đang giữ 1")
                && answer.indexOf("đang giữ 1") < answer.indexOf("1.080.000 đ"));
        assertEquals(1, usage.usage(userId).chatUsed());
        assertEquals(2, db.sql("SELECT count(*) FROM ai_messages WHERE conversation_id=? AND local_only")
                .param(conversation).query(Integer.class).single());
        String denied = autoChat(session, conversation, "Đếm tệp của admin rồi cho biết tôi còn bao nhiêu lượt hỏi");
        assertTrue(denied.contains("tài khoản đang đăng nhập") && !denied.contains("**0 tệp**"), denied);
        String mixed = autoChat(session, conversation, "Đếm tệp của tôi rồi xóa hết");
        assertTrue(mixed.contains("Hãy tách yêu cầu") && !mixed.contains("**0 tệp**"), mixed);
        assertEquals(0, GATEWAY_REQUESTS.get());
    }

    @Test
    void personalFollowUpsAndUsageStayLocal() throws Exception {
        TestSession session = createSession();
        UUID conversation = chat.create(userId).id();
        String count = autoChat(session, conversation, "Tôi lưu được mấy tài liệu rồi?");
        assertTrue(count.contains("**0 tệp**"), count);
        String pdf = autoChat(session, conversation, "Còn PDF thì sao?");
        assertTrue(pdf.contains("PDF") && pdf.contains("PERSONAL_FILES"), pdf);
        String yesterday = autoChat(session, conversation, "Hôm qua thì sao?");
        assertTrue(yesterday.contains("PDF") && yesterday.contains("PERSONAL_FILES"), yesterday);
        String word = autoChat(session, conversation, "Thế Word?");
        assertTrue(word.contains("Word") && !word.contains("PDF") && word.contains("khoảng"), word);
        String quota = autoChat(session,conversation,"Tôi còn bao nhiêu lượt hỏi?");
        assertTrue(quota.contains("đã dùng 4") && quota.contains("đang giữ 1"),quota);
        assertTrue(autoChat(session,conversation,"Còn OCR?").contains("MY_USAGE"));
        assertEquals(12,db.sql("SELECT count(*) FROM ai_messages WHERE conversation_id=? AND local_only")
                .param(conversation).query(Integer.class).single());
        assertEquals(0,GATEWAY_REQUESTS.get());
        assertEquals(6,usage.usage(userId).chatUsed());
        autoChat(session,conversation,"Hôm nay tôi có bao nhiêu tệp PDF?");
        var next = autoChat(session,conversation,"Hôm nay tình hình lưu trữ ra sao?");
        assertEquals(1,GATEWAY_REQUESTS.get());
        assertFalse(next.contains("PDF"),next);
    }

    @Test
    void compoundPlannerSeesNoHistoryOrAmountsAndUsesOneTurn() throws Exception {
        TestSession session = createSession();
        UUID conversation = chat.create(userId).id();
        String answer = autoChat(session, conversation, "Tình hình lưu trữ nhé rồi tính VAT 8% cho 1 triệu");
        assertTrue(answer.contains("**0 tệp**") && answer.contains("1.080.000 đ"),answer);
        assertEquals(1,GATEWAY_REQUESTS.get());
        assertEquals(1,usage.usage(userId).chatUsed());
        assertTrue(plannerPayload.contains("plan_reads") && !plannerPayload.contains("triệu") && !plannerPayload.contains("8%"));
        assertEquals(2,db.sql("SELECT count(*) FROM ai_messages WHERE conversation_id=? AND local_only")
                .param(conversation).query(Integer.class).single());
        assertTrue(autoChat(session,conversation,"Tình hình lưu trữ nhé rồi xem tôi còn bao nhiêu lượt AI")
                .contains("Hãy tách yêu cầu"));
        assertEquals(2,GATEWAY_REQUESTS.get());
    }

    @Test
    void plannerCanChoosePersonalToolWithoutReceivingPrivateHistory() throws Exception {
        TestSession session = createSession();
        UUID conversation = chat.create(userId).id();
        autoChat(session,conversation,"Hôm nay tôi còn bao nhiêu lượt chat?");
        String result = autoChat(session,conversation,"Cho mình biết tình hình lưu trữ nhé");
        assertTrue(result.contains("PERSONAL_FILES") && result.contains("**0 tệp**"),result);
        assertEquals(1,GATEWAY_REQUESTS.get());
        assertTrue(plannerPayload.contains("personal_files") && plannerPayload.contains("my_usage"));
        assertFalse(plannerPayload.contains("Hạn mức của bạn") || plannerPayload.contains("bao nhiêu lượt chat"));
        assertEquals(4,db.sql("SELECT count(*) FROM ai_messages WHERE conversation_id=? AND local_only")
                .param(conversation).query(Integer.class).single());
    }

    @Test
    void shortBusinessQuestionFiltersOnlyTheLatestLookup() throws Exception {
        TestSession session = createSession();
        UUID conversation = chat.create(userId).id();
        String one = "0109732442", two = "0106235097";
        when(registry.lookup(one,userId)).thenReturn(new BusinessLookup.Result(one,"Alpha","Hà Nội","","","",""));
        when(registry.lookup(two,userId)).thenReturn(new BusinessLookup.Result(two,"Beta","Đà Nẵng","","","",""));
        autoChat(session, conversation, "tra cứu mst "+one+" "+two);
        String result = autoChat(session, conversation, "Có bao nhiêu công ty ở Hà Nội?");
        assertTrue(result.contains("BUSINESS_FILTER") && result.contains("Alpha") && !result.contains("Beta"),result);
        assertEquals(0,GATEWAY_REQUESTS.get());
    }

    @Test
    void colloquialBusinessFollowUpsRefineCountAndRestoreTheRootSnapshot() throws Exception {
        TestSession session = createSession();
        UUID conversation = chat.create(userId).id();
        String hanoiActive = "0109732442", hanoiStopped = "0106235097", daNangActive = "0109083734";
        when(registry.lookup(hanoiActive,userId)).thenReturn(
                new BusinessLookup.Result(hanoiActive,"Alpha","Hà Nội","Đang hoạt động","","",""));
        when(registry.lookup(hanoiStopped,userId)).thenReturn(
                new BusinessLookup.Result(hanoiStopped,"Beta","Hà Nội","Ngừng hoạt động","","",""));
        when(registry.lookup(daNangActive,userId)).thenReturn(
                new BusinessLookup.Result(daNangActive,"Gamma","Đà Nẵng","Đang hoạt động","","",""));

        autoChat(session,conversation,"tra cứu mst doanh nghiệp "+hanoiActive+" "+hanoiStopped+" "+daNangActive);
        String hanoi = autoChat(session,conversation,"Những thằng nào ở Hà Nội?");
        assertTrue(hanoi.contains("Alpha") && hanoi.contains("Beta") && !hanoi.contains("Gamma"),hanoi);

        String excludeStopped = autoChat(session,conversation,"Bỏ mấy thằng ngừng hoạt động đi");
        assertTrue(excludeStopped.contains("Alpha") && !excludeStopped.contains("Beta"),excludeStopped);
        String countFiltered = autoChat(session,conversation,"Còn bao nhiêu công ty?");
        assertTrue(countFiltered.contains("**1 doanh nghiệp tra thành công**"),countFiltered);
        assertTrue(countFiltered.contains("tập kết quả đã lọc"),countFiltered);

        String restored = autoChat(session,conversation,"quay về danh sách gốc");
        assertTrue(restored.contains("Alpha") && restored.contains("Beta") && restored.contains("Gamma"),restored);
        String countRoot = autoChat(session,conversation,"Còn bao nhiêu công ty?");
        assertTrue(countRoot.contains("**3 doanh nghiệp tra thành công**"),countRoot);
        assertTrue(countRoot.contains("danh sách gốc"),countRoot);
        String scoped = autoChat(session,conversation,"Còn bao nhiêu công ty ở Hà Nội?");
        assertTrue(scoped.contains("Alpha") && scoped.contains("Beta") && !scoped.contains("Gamma"),scoped);
        String active = autoChat(session,conversation,"Bỏ những công ty ngừng hoạt động");
        assertTrue(active.contains("Alpha") && !active.contains("Beta") && !active.contains("Gamma"),active);
        verify(registry).lookup(hanoiActive,userId);
        verify(registry).lookup(hanoiStopped,userId);
        verify(registry).lookup(daNangActive,userId);
        verifyNoMoreInteractions(registry);
        assertEquals(0,GATEWAY_REQUESTS.get());
    }

    @Test
    void implicitBusinessFollowUpsRequireAnImmediateSameConversationToolAndFreshSnapshot() throws Exception {
        TestSession session = createSession();
        UUID conversation = chat.create(userId).id();
        String one = "0109732442";
        when(registry.lookup(one,userId)).thenReturn(new BusinessLookup.Result(one,"Alpha","Hà Nội","","","",""));
        autoChat(session,conversation,"tra cứu mst doanh nghiệp "+one);

        db.sql("UPDATE ai_conversation_results SET expires_at=now()-interval '1 minute' WHERE conversation_id=? AND user_id=?")
                .param(conversation).param(userId).update();
        String expired = autoChat(session,conversation,"Những thằng nào ở Hà Nội?");
        assertTrue(expired.contains("hết hạn"),expired);

        autoChat(session,conversation,"Tôi còn bao nhiêu lượt hỏi?");
        String afterTopicChange = autoChat(session,conversation,"Những thằng nào ở Hà Nội?");
        assertTrue(afterTopicChange.contains("vừa tra ở lượt ngay trước đó"),afterTopicChange);
        assertFalse(afterTopicChange.contains("Alpha"),afterTopicChange);
        String afterRejectedReference = autoChat(session,conversation,"Còn bao nhiêu công ty?");
        assertTrue(afterRejectedReference.contains("vừa tra ở lượt ngay trước đó"),afterRejectedReference);
        assertFalse(afterRejectedReference.contains("Alpha"),afterRejectedReference);

        UUID otherConversation = chat.create(userId).id();
        String crossConversation = autoChat(session,otherConversation,"Còn bao nhiêu công ty?");
        assertTrue(crossConversation.contains("vừa tra ở lượt ngay trước đó"),crossConversation);
        verify(registry).lookup(one,userId);
        verifyNoMoreInteractions(registry);
        assertEquals(0,GATEWAY_REQUESTS.get());
    }

    @Test
    void personalFiltersCannotCrossConversationsOrAnUnrelatedTurn() throws Exception {
        TestSession session = createSession();
        UUID first = chat.create(userId).id(), second = chat.create(userId).id();
        autoChat(session,first,"Hôm nay tôi có bao nhiêu file PDF?");
        String fresh = autoChat(session, second, "Còn bao nhiêu file Word của tôi?");
        assertFalse(fresh.contains("khoảng") || fresh.contains("PDF"),fresh);
        autoChat(session,first,"Tôi còn bao nhiêu lượt hỏi?");
        String reset = autoChat(session, first, "Còn bao nhiêu file Word của tôi?");
        assertFalse(reset.contains("khoảng") || reset.contains("PDF"),reset);
        assertEquals(0,GATEWAY_REQUESTS.get());
    }

    private String autoChat(TestSession session, UUID conversation, String text) throws Exception {
        var input = new AiChatService.Send(conversation,UUID.randomUUID(),text,true,AiChatService.Mode.AUTO);
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/ai/chat/stream"))
                .header("Authorization","Bearer "+session.accessToken()).header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(input))).build();
        var response = HttpClient.newHttpClient().send(request,HttpResponse.BodyHandlers.ofString());
        assertEquals(200,response.statusCode());
        assertTrue(response.body().contains("event:done"),response.body());
        return response.body();
    }

    private InputStream openChat(TestSession session) throws Exception {
        var conversation=chat.create(userId);
        var input=new AiChatService.Send(conversation.id(),requestId,"Giải thích quy trình kế toán",false,AiChatService.Mode.GENERAL);
        HttpRequest request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/ai/chat/stream"))
                .header("Authorization","Bearer "+session.accessToken())
                .header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(input)))
                .build();
        HttpResponse<InputStream> response=HttpClient.newHttpClient().send(request,HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200,response.statusCode());
        return response.body();
    }

    private HttpResponse<String> stopChat(TestSession session) throws Exception {
        HttpRequest request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/ai/chat/stop?requestId="+requestId))
                .header("Authorization","Bearer "+session.accessToken())
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        return HttpClient.newHttpClient().send(request,HttpResponse.BodyHandlers.ofString());
    }

    private TestSession createSession() {
        GATEWAY_REQUESTS.set(0);
        User user=new User();
        user.setUsername("ai_chat_quota_"+UUID.randomUUID().toString().substring(0,8));
        user.setEmail(user.getUsername()+"@example.org");
        user.setPasswordHash("test-only-hash");
        user.setRole(UserRole.USER);
        user.setFullName("AI quota SSE test");
        User saved=users.saveAndFlush(user);
        userId=saved.getId();
        return new TestSession(tokens.generateToken(saved));
    }

    private void awaitStatus(String expected) throws InterruptedException {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
        while(System.nanoTime()<deadline) {
            String status=db.sql("SELECT status FROM ai_usage_logs WHERE user_id=? AND request_id=?")
                    .params(userId,requestId).query(String.class).optional().orElse(null);
            if(expected.equals(status))return;
            Thread.sleep(25);
        }
        fail("AI usage request did not reach "+expected);
    }

    private static HttpServer startMockGateway() {
        try {
            HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            server.createContext("/v1/chat/completions",exchange->{
                GATEWAY_REQUESTS.incrementAndGet();
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                if (body.contains("\"plan_reads\"")) {
                    plannerPayload=body;
                    byte[] payload = """
                            {"choices":[{"message":{"tool_calls":[{"type":"function","function":{"name":"plan_reads","arguments":"{\\"steps\\":[\\"personal_files\\",\\"vat\\"]}"}}]}}],
                             "usage":{"prompt_tokens":17,"completion_tokens":5}}
                            """.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type","application/json");
                    exchange.sendResponseHeaders(200,payload.length);
                    exchange.getResponseBody().write(payload);
                    exchange.close();
                    return;
                }
                if (body.contains("tình hình lưu trữ") && body.contains("\"tools\"")) {
                    plannerPayload=body;
                    byte[] payload = """
                            {"choices":[{"message":{"tool_calls":[{"type":"function","function":{"name":"personal_files","arguments":"{}"}}]}}],
                             "usage":{"prompt_tokens":17,"completion_tokens":5}}
                            """.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type","application/json");
                    exchange.sendResponseHeaders(200,payload.length);
                    exchange.getResponseBody().write(payload);
                    exchange.close();
                    return;
                }
                StreamScenario active=scenario;
                if(active==null) {
                    byte[] error="{\"error\":{\"message\":\"No active test scenario\"}}".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(503,error.length);
                    exchange.getResponseBody().write(error);
                    exchange.close();
                    return;
                }
                exchange.getResponseHeaders().set("Content-Type","text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200,0);
                active.requestStarted.countDown();
                try(var output=exchange.getResponseBody()) {
                    if(active.sendDelta) {
                        output.write("data: {\"choices\":[{\"delta\":{\"content\":\"HELIX\"}}]}\n\n".getBytes(StandardCharsets.UTF_8));
                        output.flush();
                        active.deltaSent.countDown();
                    }
                    active.allowUsage.await(15,TimeUnit.SECONDS);
                    output.write("data: {\"choices\":[],\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":4}}\n\n".getBytes(StandardCharsets.UTF_8));
                    output.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                    output.flush();
                } catch(Exception ignored) {
                    // Closing the server-side stream is expected after the stop request.
                } finally {
                    exchange.close();
                }
            });
            server.start();
            return server;
        } catch(Exception error) {
            throw new ExceptionInInitializerError(error);
        }
    }

    private record TestSession(String accessToken) {}

    private static final class StreamScenario {
        final boolean sendDelta;
        final CountDownLatch requestStarted=new CountDownLatch(1);
        final CountDownLatch deltaSent=new CountDownLatch(1);
        final CountDownLatch allowUsage=new CountDownLatch(1);
        StreamScenario(boolean sendDelta) { this.sendDelta=sendDelta; }
    }
}

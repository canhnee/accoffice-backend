package com.accoffice.ai;

import com.accoffice.ai.chat.AiChatService;
import com.accoffice.ai.usage.AiUsageService;
import com.accoffice.auth.model.User;
import com.accoffice.auth.model.UserRole;
import com.accoffice.auth.repository.UserRepository;
import com.accoffice.common.exception.BusinessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties = {"spring.datasource.url=${TEST_DB_URL}", "BOOTSTRAP_ADMIN_PASSWORD="})
@Transactional
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = "jdbc:postgresql://.+/\\w+_test")
class AiCoreIntegrationTest {
    @Autowired UserRepository users;
    @Autowired JdbcClient db;
    @Autowired AiChatService chat;
    @Autowired AiUsageService usage;
    private long userA;
    private long userB;

    @BeforeEach void createUsers() {
        userA = user("ai_it_a");
        userB = user("ai_it_b");
    }

    private long user(String name) {
        User user = new User();
        user.setUsername(name + "_" + UUID.randomUUID().toString().substring(0, 8));
        user.setEmail(user.getUsername() + "@example.org");
        user.setPasswordHash("test-only-hash");
        user.setRole(UserRole.USER);
        user.setFullName(name);
        return users.saveAndFlush(user).getId();
    }

    @Test void aiMigrationsCreateCoreTablesAndConversationOwnershipIsEnforced() {
        assertEquals("ai_conversations", db.sql("SELECT to_regclass('ai_conversations')::text").query(String.class).single());
        assertEquals("ai_document_chunks", db.sql("SELECT to_regclass('ai_document_chunks')::text").query(String.class).single());
        var conversation = chat.create(userA);
        assertEquals(conversation.id(), chat.list(userA, null).get(0).id());
        assertThrows(BusinessException.class, () -> chat.messages(userB, conversation.id()));
        assertThrows(BusinessException.class, () -> chat.rename(userB, conversation.id(), "stolen"));
        assertThrows(BusinessException.class, () -> chat.delete(userB, conversation.id()));
        assertEquals("Renamed", chat.rename(userA, conversation.id(), "Renamed").title());
    }

    @Test void zeroQuotaRejectsReservationForOnlyTheTargetAccount() {
        db.sql("INSERT INTO ai_user_quotas(user_id,enabled,chat_daily_limit) VALUES (?,TRUE,0)").param(userA).update();
        assertThrows(BusinessException.class, () -> usage.reserve(userA, UUID.randomUUID(), null, "CHAT"));
        var reservation = usage.reserve(userB, UUID.randomUUID(), null, "CHAT");
        assertFalse(reservation.duplicate());
        usage.finish(userB, reservation.requestId(), "FAILED", null, 0, 0, "TEST");
    }
}

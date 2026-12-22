package com.accoffice.ai.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.accoffice.ai.rag.AiKnowledgeService;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.mockito.Mockito.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AgentToolTest {
    private final ObjectMapper mapper = new ObjectMapper();

    private AgentTool.Selection select(String name, String arguments) {
        var fn = Map.of("name", name, "arguments", arguments);
        var calls = mapper.createArrayNode().add(mapper.<com.fasterxml.jackson.databind.JsonNode>valueToTree(Map.of("type", "function", "function", fn)));
        return AgentTool.decode(calls, mapper);
    }

    @Test void onlyDeclaredToolsAndExactArgumentsCanRun() {
        assertEquals(AgentTool.values().length, AgentTool.schemas().size());
        assertEquals("personal_files",select("personal_files","{}").name());
        assertEquals("my_usage",select("my_usage","{}").name());
        assertEquals("quy trình",select("knowledge","{\"query\":\"quy trình\"}").query());
        assertEquals("",select("personal_files","{\"userId\":2}").name());
        assertEquals("",select("my_usage","{\"query\":\"another account\"}").name());
        assertEquals("",select("delete_file","{}").name());
        assertEquals("",select("knowledge","{}").name());
        assertEquals("",select("knowledge","{\"query\":\"a\",\"query\":\"b\"}").name());
        assertEquals("",select("knowledge","{\"query\":234}").name());
        assertEquals("",select("chat","{} {}").name());
    }

    @Test void localToolsCannotUseAnotherScope() {
        var fallback = ChatRoute.of(ChatRoute.Kind.CHAT);
        assertEquals(ChatRoute.Kind.FILE_SCOPE,
                AgentTool.PERSONAL_FILES.route("Thống kê kho chung", "", "", fallback).kind());
        assertEquals(ChatRoute.Kind.USAGE_SCOPE,
                AgentTool.MY_USAGE.route("Lượt của admin", "", "", fallback).kind());
        assertEquals("tạm ứng công tác",
                AgentTool.KNOWLEDGE.route("Còn khoản này?", "công tác", "tạm ứng ", fallback).code());
    }

    @Test void emptyOrRevokedSearchFallsBackOnceWithSameOwnerAndChecksTheNewSources() {
        var knowledge = mock(AiKnowledgeService.class);
        var old = new AiKnowledgeService.SearchResult("ARTICLE","2","A","","","v1",1,2);
        var current = new AiKnowledgeService.SearchResult("ARTICLE","3","B","","","v2",3,4);
        when(knowledge.searchArticles(7,"tạm ứng",5)).thenReturn(List.of(old));
        when(knowledge.searchArticles(7,"đi công tác",5)).thenReturn(List.of(old,current));
        when(knowledge.isCurrent(current)).thenReturn(true);
        assertEquals(List.of(current), AgentTool.searchDocuments(knowledge,7,"tạm ứng","đi công tác",true,new AtomicBoolean()));
        verify(knowledge).searchArticles(7,"đi công tác",5);
        verify(knowledge,times(2)).isCurrent(old);
    }

    @Test void noRetryAfterStopOrInManualModeOrWithEquivalentQuery() {
        var knowledge = mock(AiKnowledgeService.class);
        AgentTool.searchDocuments(knowledge,1,"tạm ứng","nghỉ phép",true,new AtomicBoolean(true));
        AgentTool.searchDocuments(knowledge,1,"tạm ứng","nghỉ phép",false,new AtomicBoolean());
        AgentTool.searchDocuments(knowledge,1,"tạm ứng","tam ung?",true,new AtomicBoolean());
        verify(knowledge,times(3)).searchArticles(1,"tạm ứng",5);
        verifyNoMoreInteractions(knowledge);
    }
}

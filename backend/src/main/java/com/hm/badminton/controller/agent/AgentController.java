package com.hm.badminton.controller.agent;

import com.hm.badminton.common.ApiResponse;
import com.hm.badminton.dto.agent.AgentChatRequest;
import com.hm.badminton.dto.agent.AgentChatResponse;
import com.hm.badminton.dto.agent.AgentConversationView;
import com.hm.badminton.dto.agent.AgentKnowledgeDocument;
import com.hm.badminton.dto.agent.AgentMessageView;
import com.hm.badminton.service.agent.IAgentKnowledgeDocumentService;
import com.hm.badminton.service.agent.IAgentService;
import com.hm.badminton.service.agent.impl.AgentAnonymousSessionResolver;
import com.hm.badminton.utils.UserContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;

/** AI 状态、对话、历史会话和消息查询的 HTTP 入口。 */
@RestController
@RequestMapping("/agent")
public class AgentController {

    private final IAgentService agentService;
    private final IAgentKnowledgeDocumentService knowledgeDocumentService;
    private final UserContext userContext;
    private final AgentAnonymousSessionResolver anonymousSessionResolver;

    public AgentController(IAgentService agentService,
                           IAgentKnowledgeDocumentService knowledgeDocumentService,
                           UserContext userContext,
                           AgentAnonymousSessionResolver anonymousSessionResolver) {
        this.agentService = agentService;
        this.knowledgeDocumentService = knowledgeDocumentService;
        this.userContext = userContext;
        this.anonymousSessionResolver = anonymousSessionResolver;
    }

    @GetMapping("/status")
    public ApiResponse<Map<String, Boolean>> status() {
        return ApiResponse.ok(Map.of("aiEnabled", agentService.aiEnabled()));
    }

    /**
     * 引用原文预览：按文档编码返回整份文档（元数据 + 按原文顺序的全部章节）。
     *
     * <p>只读公开接口，与聊天一样允许匿名访问：引用来源本来就展示给用户看，
     * 弹层只是把全文摊开并定位到引用章节，不引入额外权限。</p>
     */
    @GetMapping("/knowledge/documents/{docCode}")
    public ApiResponse<AgentKnowledgeDocument> knowledgeDocument(@PathVariable String docCode) {
        return ApiResponse.ok(knowledgeDocumentService.getDocument(docCode));
    }

    @PostMapping("/chat")
    public ApiResponse<AgentChatResponse> chat(@Valid @RequestBody AgentChatRequest request,
                                               HttpServletRequest servletRequest,
                                               HttpServletResponse servletResponse) {
        String anonymousId = anonymousSessionResolver.resolve(servletRequest, servletResponse);
        return ApiResponse.ok(agentService.chat(request, clientIp(servletRequest), anonymousId));
    }

    /** Streams progress events immediately while tools and DashScope continue in the background. */
    @PostMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chatStream(@Valid @RequestBody AgentChatRequest request,
                                 HttpServletRequest servletRequest,
                                 HttpServletResponse servletResponse) {
        String anonymousId = anonymousSessionResolver.resolve(servletRequest, servletResponse);
        return agentService.chatStream(request, clientIp(servletRequest), anonymousId);
    }

    @GetMapping("/conversations")
    public ApiResponse<List<AgentConversationView>> conversations(HttpServletRequest request,
                                                                  HttpServletResponse response) {
        String anonymousId = anonymousSessionResolver.resolve(request, response);
        return ApiResponse.ok(agentService.conversations(currentUserId(), anonymousId));
    }

    @GetMapping("/conversations/{id}/messages")
    public ApiResponse<List<AgentMessageView>> messages(@PathVariable Long id,
                                                        HttpServletRequest request,
                                                        HttpServletResponse response) {
        String anonymousId = anonymousSessionResolver.resolve(request, response);
        return ApiResponse.ok(agentService.messages(currentUserId(), anonymousId, id));
    }

    @DeleteMapping("/conversations/{id}")
    public ApiResponse<Void> deleteConversation(@PathVariable Long id,
                                                HttpServletRequest request,
                                                HttpServletResponse response) {
        String anonymousId = anonymousSessionResolver.resolve(request, response);
        agentService.deleteConversation(currentUserId(), anonymousId, id);
        return ApiResponse.ok();
    }

    private Long currentUserId() {
        return userContext.current().map(user -> user.getId()).orElse(0L);
    }

    private String clientIp(HttpServletRequest request) {
        String forwardedFor = request.getHeader("X-Forwarded-For");
        if (forwardedFor != null && !forwardedFor.isBlank()) {
            return forwardedFor.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }
}

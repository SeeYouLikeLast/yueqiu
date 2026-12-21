package com.hm.badminton.dto.agent;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class AgentChatResponse {
    private Long conversationId;
    private String answer;
    private List<AgentCard> cards = new ArrayList<>();
    private List<String> quickReplies = new ArrayList<>();
    private boolean aiEnabled;
    /** 知识问答的引用来源；推荐链路通常为空，前端按可选字段处理。 */
    private List<AgentKnowledgeCitation> citations = new ArrayList<>();

    /** 兼容推荐链路的旧调用点：没有引用的回答不需要显式传空列表。 */
    public AgentChatResponse(Long conversationId,
                             String answer,
                             List<AgentCard> cards,
                             List<String> quickReplies,
                             boolean aiEnabled) {
        this(conversationId, answer, cards, quickReplies, aiEnabled, new ArrayList<>());
    }
}

package com.hm.badminton.service.agent.advisor;

import com.hm.badminton.dto.LoginUser;
import com.hm.badminton.dto.agent.AgentCard;
import com.hm.badminton.dto.agent.AgentChatRequest;
import com.hm.badminton.dto.agent.AgentKnowledgeCitation;
import com.hm.badminton.dto.agent.AgentKnowledgeHit;
import com.hm.badminton.dto.agent.AgentRequirement;
import com.hm.badminton.service.agent.graph.AgentGraphProgress;
import lombok.Getter;
import org.springframework.ai.chat.model.ToolContext;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 顾问子 Agent 的本轮收集器。
 *
 * <p>工具方法通过 Spring AI 的 {@code ToolContext} 拿到这个对象：卡片、引用和进度事件
 * 都从这里回写到图侧，模型只看到工具返回的摘要 JSON，不直接读写图状态。</p>
 *
 * <p>为什么需要它：子 Agent 允许模型在一轮里多次调用工具（例如先推荐装备再查条款），
 * 输出必须在本轮内累加、去重并按全局顺序编号（ref-001、ref-002…），不能每次工具调用
 * 都从 ref-001 重新开始，否则回答里的 [ref-00x] 会指向错误的证据。</p>
 */
@Getter
public final class AdvisorTurn {

    public static final String TOOL_CONTEXT_KEY = "advisorTurn";

    /** 单轮最多回传的卡片数，避免模型多轮工具调用把卡片列表堆到失控。 */
    private static final int MAX_CARDS = 24;
    /** 单轮最多回传的引用数，保证响应体可控。 */
    private static final int MAX_CITATIONS = 8;

    private final String requestId;
    private final String message;
    private final AgentRequirement requirement;
    private final LoginUser loginUser;
    private final String city;
    private final Double lng;
    private final Double lat;
    private final List<String> sportCodes;
    /** 用户是否明确用「这个/这件/这款…」指代上一轮实体；决定工具能否回退到 focus 锚点。 */
    private final boolean focusReference;
    private final String focusEntityType;
    private final String focusEntityId;
    private final String focusEntityLabel;
    private final boolean structuredCommand;
    private final Consumer<AgentGraphProgress> progress;

    private final List<AgentCard> cards = new ArrayList<>();
    private final Map<String, AgentCard> cardById = new LinkedHashMap<>();
    private final List<AgentKnowledgeCitation> citations = new ArrayList<>();
    private final Set<String> citationKeys = new LinkedHashSet<>();
    private int refSeq = 1;
    private SearchExpansion expansion;

    public record SearchExpansion(int initialRadiusMeters, int finalRadiusMeters,
                                  int initialCount, int finalCount) {
    }

    /** 从本轮已查到的卡片推断「资料问题问的是哪个实体」的锚点。 */
    public record EntityAnchor(String entityType, String entityId, String label) {
    }

    /**
     * 模型调用检索工具漏传实体参数时的同轮兜底：本轮工具已查到商品/场所卡片时，
     * 按「问题里点名的卡片标题」或「本轮唯一一张实体卡片」推断过滤实体。
     *
     * <p>典型场景：「推荐300以内的球拍，顺便说下质保多久」——先查装备得到唯一商品卡片，
     * 再查条款时模型没把 id 传过来；不兜底会退化成跨实体检索，答案引到别的商品条款。</p>
     */
    public synchronized EntityAnchor inferEntityAnchor(String query) {
        String text = query == null ? "" : query;
        for (AgentCard card : cards) {
            String anchorType = anchorTypeOf(card);
            String anchorId = anchorIdOf(card);
            if (anchorType == null || anchorId == null) {
                continue;
            }
            String title = card.getTitle() == null ? "" : card.getTitle().trim();
            if (title.length() >= 2 && text.contains(title)) {
                return new EntityAnchor(anchorType, anchorId, title);
            }
        }
        List<AgentCard> anchored = cards.stream()
                .filter(card -> anchorTypeOf(card) != null && anchorIdOf(card) != null)
                .toList();
        if (anchored.size() == 1) {
            AgentCard only = anchored.get(0);
            return new EntityAnchor(anchorTypeOf(only), anchorIdOf(only), only.getTitle());
        }
        return null;
    }

    private String anchorTypeOf(AgentCard card) {
        if (card == null || card.getType() == null) {
            return null;
        }
        return switch (card.getType()) {
            case "equipment", "seckill" -> "product";
            case "place" -> "venue";
            default -> null;
        };
    }

    private String anchorIdOf(AgentCard card) {
        if (card.getAction() == null) {
            return null;
        }
        String id = card.getAction().getId();
        return id == null || id.isBlank() ? null : id.trim();
    }

    /** 从 Spring AI 的 ToolContext 取本轮收集器；非工具调用上下文返回 null。 */
    public static AdvisorTurn from(ToolContext context) {
        if (context == null || context.getContext() == null) {
            return null;
        }
        Object value = context.getContext().get(TOOL_CONTEXT_KEY);
        return value instanceof AdvisorTurn turn ? turn : null;
    }

    public AdvisorTurn(String requestId,
                       AgentChatRequest request,
                       AgentRequirement requirement,
                       LoginUser loginUser,
                       String city,
                       Double lng,
                       Double lat,
                       List<String> sportCodes,
                       boolean focusReference,
                       String focusEntityType,
                       String focusEntityId,
                       String focusEntityLabel,
                       Consumer<AgentGraphProgress> progress) {
        this.requestId = requestId;
        this.message = request == null || request.getMessage() == null ? "" : request.getMessage();
        this.requirement = requirement == null ? new AgentRequirement() : requirement;
        this.loginUser = loginUser;
        this.city = city == null ? "" : city;
        this.lng = lng;
        this.lat = lat;
        this.sportCodes = sportCodes == null ? List.of() : List.copyOf(sportCodes);
        this.focusReference = focusReference;
        this.focusEntityType = focusEntityType == null ? "" : focusEntityType;
        this.focusEntityId = focusEntityId == null ? "" : focusEntityId;
        this.focusEntityLabel = focusEntityLabel == null ? "" : focusEntityLabel;
        this.structuredCommand = request != null && request.getCommand() != null;
        this.progress = progress == null ? ignored -> {
        } : progress;
    }

    /** 球类为空时沿用旧逻辑：用空串查询全部球类。 */
    public List<String> querySports() {
        return sportCodes.isEmpty() ? List.of("") : sportCodes;
    }

    public Integer budget() {
        return requirement.getMaxBudget() == null ? null : requirement.getMaxBudget().intValue();
    }

    public void stage(String code, String text) {
        progress.accept(AgentGraphProgress.stage(code, text));
    }

    public void emit(String event, Object data) {
        progress.accept(new AgentGraphProgress(event, data));
    }

    /** 工具把查到的真实卡片登记到本轮输出，按 cardId 去重并返回真正新增的卡片。 */
    public synchronized List<AgentCard> addCards(List<AgentCard> found) {
        List<AgentCard> added = new ArrayList<>();
        for (AgentCard card : found == null ? List.<AgentCard>of() : found) {
            if (card == null) {
                continue;
            }
            assignCardId(card);
            if (card.getCardId() == null || card.getCardId().isBlank()) {
                continue;
            }
            if (cardById.containsKey(card.getCardId())) {
                continue;
            }
            if (cards.size() >= MAX_CARDS) {
                break;
            }
            cardById.put(card.getCardId(), card);
            cards.add(card);
            added.add(card);
        }
        return added;
    }

    /**
     * 证据门禁 + 引用登记：按分数过滤、同一节去重、refId 在本轮内连续编号。
     *
     * @return 本次新登记的引用（供工具回传给模型）
     */
    public synchronized List<AgentKnowledgeCitation> addCitations(List<AgentKnowledgeHit> hits,
                                                                  int topK,
                                                                  double minScore) {
        List<AgentKnowledgeCitation> added = new ArrayList<>();
        if (hits == null || hits.isEmpty()) {
            return added;
        }
        int limit = Math.max(1, Math.min(topK, 10));
        for (AgentKnowledgeHit hit : hits) {
            if (hit == null || hit.getScore() < minScore) {
                continue;
            }
            List<String> path = hit.getSectionPath() == null ? List.of() : hit.getSectionPath();
            String key = safe(hit.getEntityId()) + "|" + String.join("/", path)
                    + "|" + excerpt(hit.getContent(), 24);
            if (!citationKeys.add(key)) {
                continue;
            }
            String refId = "ref-" + String.format("%03d", refSeq);
            AgentKnowledgeCitation citation = new AgentKnowledgeCitation(
                    refId,
                    hit.getEntityType(),
                    hit.getEntityId(),
                    hit.getDocTitle(),
                    hit.getDocType(),
                    path,
                    excerpt(hit.getContent(), 160),
                    Math.round(hit.getScore() * 1000D) / 1000D,
                    hit.getSourceFile(),
                    hit.getPageNo());
            refSeq++;
            citations.add(citation);
            added.add(citation);
            if (added.size() >= limit || citations.size() >= MAX_CITATIONS) {
                break;
            }
        }
        return added;
    }

    public synchronized void recordExpansion(int initialRadiusMeters,
                                             int finalRadiusMeters,
                                             int initialCount,
                                             int finalCount) {
        SearchExpansion update = new SearchExpansion(initialRadiusMeters, finalRadiusMeters, initialCount, finalCount);
        if (expansion == null) {
            expansion = update;
            return;
        }
        expansion = new SearchExpansion(
                Math.min(expansion.initialRadiusMeters(), update.initialRadiusMeters()),
                Math.max(expansion.finalRadiusMeters(), update.finalRadiusMeters()),
                expansion.initialCount() + update.initialCount(),
                expansion.finalCount() + update.finalCount());
    }

    /** 当前轮已登记的卡片（按类型过滤的小工具，供约球/团购绑定使用）。 */
    public synchronized List<AgentCard> cardsOfType(String type) {
        return cards.stream().filter(card -> Objects.equals(type, card.getType())).toList();
    }

    private void assignCardId(AgentCard card) {
        if (card.getCardId() != null && !card.getCardId().isBlank()) {
            return;
        }
        String actionId = card.getAction() == null ? null : card.getAction().getId();
        String inventoryId = card.getMeta() == null ? null : String.valueOf(card.getMeta().getOrDefault("inventoryId", ""));
        String suffix = actionId == null || actionId.isBlank()
                ? Integer.toUnsignedString(Objects.hash(card.getType(), card.getTitle()))
                : actionId;
        card.setCardId(card.getType() + ":" + suffix
                + (inventoryId == null || inventoryId.isBlank() ? "" : ":" + inventoryId));
    }

    private String excerpt(String content, int limit) {
        String text = content == null ? "" : content.replaceAll("\\s+", " ").trim();
        return text.length() <= limit ? text : text.substring(0, limit) + "…";
    }

    private String safe(String value) {
        return value == null ? "" : value.trim();
    }
}

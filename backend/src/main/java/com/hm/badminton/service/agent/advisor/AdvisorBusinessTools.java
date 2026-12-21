package com.hm.badminton.service.agent.advisor;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hm.badminton.config.AgentProperties;
import com.hm.badminton.constants.AgentConstants;
import com.hm.badminton.dto.LoginUser;
import com.hm.badminton.dto.agent.AgentCard;
import com.hm.badminton.dto.agent.AgentRequirement;
import com.hm.badminton.service.agent.impl.AgentSearchRadiusPolicy;
import com.hm.badminton.service.agent.tools.ActivityAgentTool;
import com.hm.badminton.service.agent.tools.BookingRuleAgentTool;
import com.hm.badminton.service.agent.tools.EquipmentAgentTool;
import com.hm.badminton.service.agent.tools.EquipmentQueryNormalizer;
import com.hm.badminton.service.agent.tools.PlaceAgentTool;
import com.hm.badminton.service.agent.tools.VenueProductAgentTool;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * 顾问子 Agent 的业务工具集（模型自行决定调用哪些工具拿真实数据）。
 *
 * <p>每个工具都是「真实数据查询 + 本轮收集」：内部复用既有的
 * {@link PlaceAgentTool}/{@link VenueProductAgentTool}/{@link ActivityAgentTool}/
 * {@link EquipmentAgentTool}/{@link BookingRuleAgentTool}，绝不凭空造卡；查询到的卡片
 * 登记到 {@link AdvisorTurn} 并返回紧凑摘要 JSON 给模型，模型据此组织回答与下一步工具参数。
 * 旧的确定性链路继续保留（{@code hm.agent.advisor-enabled=false} 回退）。</p>
 *
 * <p>为什么工具要接收 {@link ToolContext} 而不是让模型传城市/日期：城市、坐标、日期、
 * 时段、预算等是请求上下文与已合并的 {@link AgentRequirement}，模型只负责选领域与
 * 关键词，不该负责重新抄写这些易错字段；工具内部从本轮上下文补齐，保留旧行为。</p>
 */
@Component
public class AdvisorBusinessTools {

    private static final Logger log = LoggerFactory.getLogger(AdvisorBusinessTools.class);
    private static final int MIN_PLACE_RECOMMENDATIONS = 2;
    private static final int MAX_VISIBLE_PLACES_PER_SPORT = 2;
    private static final int MAX_ACTIVITY_PLACES = 2;
    private static final int MAX_ACTIVITY_CARDS = 3;

    private static final Set<String> SUMMARY_META_KEYS = Set.of(
            "sportCode", "sportName", "placeRank", "placeId", "venueName", "distanceMeters",
            "available", "stock", "rating", "sold", "suitableLevel", "budgetExpanded",
            "originalBudget", "budgetIncrease", "placeBinding", "serviceDate", "startTime",
            "endTime", "productType", "sceneTags", "pros", "cons", "recommendReasons", "city", "area");

    private final PlaceAgentTool placeTool;
    private final VenueProductAgentTool venueProductTool;
    private final ActivityAgentTool activityTool;
    private final EquipmentAgentTool equipmentTool;
    private final BookingRuleAgentTool bookingRuleTool;
    private final ObjectMapper objectMapper;
    private final int timeoutSeconds;
    /** 超时兜底：与旧链路一致，单个外部查询超过 toolTimeoutSeconds 只返回空结果，不拖垮整轮。 */
    private final ExecutorService timeoutExecutor = Executors.newVirtualThreadPerTaskExecutor();

    public AdvisorBusinessTools(PlaceAgentTool placeTool,
                                VenueProductAgentTool venueProductTool,
                                ActivityAgentTool activityTool,
                                EquipmentAgentTool equipmentTool,
                                BookingRuleAgentTool bookingRuleTool,
                                ObjectMapper objectMapper,
                                AgentProperties agentProperties) {
        this.placeTool = placeTool;
        this.venueProductTool = venueProductTool;
        this.activityTool = activityTool;
        this.equipmentTool = equipmentTool;
        this.bookingRuleTool = bookingRuleTool;
        this.objectMapper = objectMapper;
        this.timeoutSeconds = Math.max(1, agentProperties.getToolTimeoutSeconds());
    }

    /** 附近场所 + 前两个场所当前可售团购/时段（等价于旧链路场所分支）。 */
    @Tool(name = "searchNearbyPlaces",
            description = "查询用户附近真实存在的运动场所，并同时返回前两个场所当前真实可售的场馆团购/时段（含价格、时段、所属场所）。用户找场地、找附近场馆、问哪里能打球、要看场馆团购时调用。返回场所含 id(placeId)、placeRank、距离、标签；团购卡片含价格、时段与 placeId。")
    public String searchNearbyPlaces(
            @ToolParam(required = false, description = "球类编码：badminton / pingpong / football / basketball / tennis / volleyball；不传则沿用用户当前球类") String sportCode,
            @ToolParam(required = false, description = "搜索半径（米，500-50000）；用户没说就不要传") Integer radiusMeters,
            ToolContext toolContext) {
        AdvisorTurn turn = turn(toolContext);
        if (turn == null) {
            return error("缺少顾问上下文");
        }
        try {
            List<String> sports = blank(sportCode) ? turn.querySports() : List.of(sportCode.trim());
            List<AgentCard> all = new ArrayList<>();
            for (String sport : sports) {
                List<AgentCard> found = searchPlacesWithExpansion(turn, sport, radiusMeters);
                List<AgentCard> visible = found.stream().limit(MAX_VISIBLE_PLACES_PER_SPORT).toList();
                all.addAll(visible);
                for (AgentCard place : visible) {
                    Integer rank = placeRankOf(place);
                    String placeSport = firstNotBlank(stringMeta(place, "sportCode"), sport);
                    if (rank == null || placeSport.isBlank()) {
                        continue;
                    }
                    List<AgentCard> products = withTimeout("venue-products:" + placeSport,
                            () -> venueProductTool.searchVenueProducts(placeSport, rank, null, turn.getRequirement())
                                    .stream().limit(1).toList(),
                            List.of());
                    products.forEach(product -> attachPlaceContext(product, place));
                    all.addAll(products);
                }
            }
            turn.addCards(all);
            return summarize(all);
        } catch (RuntimeException ex) {
            log.warn("advisor.places failed requestId={} message={}", turn.getRequestId(), ex.getMessage());
            return error("场所查询暂时失败，请如实告知用户稍后重试");
        }
    }

    /** 约球活动：可按场地精确匹配，场地级没有时退回同城同球类并标注 placeBinding=city。 */
    @Tool(name = "searchJoinableActivities",
            description = "查询可以加入的公开约球活动/球局（未满员，按城市与球类，可按场所 placeId 精确匹配）。用户问有哪些局能加入、这个场地有没有局、今晚有什么球局时调用。返回活动卡片；placeBinding=exact 表示就在该场地，placeBinding=city 表示同城其他场地，不能把 city 说成在该场地。")
    public String searchJoinableActivities(
            @ToolParam(required = false, description = "球类编码；不传则沿用用户当前球类") String sportCode,
            @ToolParam(required = false, description = "场所 placeId（来自 searchNearbyPlaces 返回的场所 id）；问某个具体场地时传入") String placeId,
            ToolContext toolContext) {
        AdvisorTurn turn = turn(toolContext);
        if (turn == null) {
            return error("缺少顾问上下文");
        }
        try {
            List<String> sports = blank(sportCode) ? turn.querySports() : List.of(sportCode.trim());
            String requestedPlaceId = blank(placeId) ? "" : placeId.trim();
            Long userId = turn.getLoginUser() == null ? null : turn.getLoginUser().getId();
            AgentRequirement requirement = turn.getRequirement();
            List<AgentCard> all = new ArrayList<>();
            for (String sport : sports) {
                List<String> placeIds = new ArrayList<>();
                if (!requestedPlaceId.isBlank()) {
                    placeIds.add(requestedPlaceId);
                } else {
                    for (AgentCard place : turn.cardsOfType(AgentConstants.CARD_PLACE)) {
                        if (!matchesSport(place, sport)) {
                            continue;
                        }
                        String placeIdValue = placeIdOf(place);
                        if (!placeIdValue.isBlank()) {
                            placeIds.add(placeIdValue);
                        }
                        if (placeIds.size() >= MAX_ACTIVITY_PLACES) {
                            break;
                        }
                    }
                }
                List<AgentCard> bound = new ArrayList<>();
                for (String placeIdValue : placeIds) {
                    List<AgentCard> cards = withTimeout("activities:" + sport + ":" + abbreviate(placeIdValue),
                            () -> activityTool.searchJoinableActivitiesAtPlace(sport, turn.getCity(),
                                    requirement.getLevel(), requirement.getTargetDate(),
                                    requirement.getStartTime(), requirement.getEndTime(),
                                    userId, placeIdValue).stream().limit(1).toList(),
                            List.of());
                    String title = placeTitleOf(turn, placeIdValue);
                    cards.forEach(card -> card.getMeta().put("placeTitle", title.isBlank() ? "该场地" : title));
                    bound.addAll(cards);
                }
                if (!bound.isEmpty()) {
                    all.addAll(bound.stream().limit(MAX_ACTIVITY_CARDS).toList());
                    continue;
                }
                List<AgentCard> cityWide = withTimeout("activities:" + sport,
                        () -> activityTool.searchJoinableActivities(sport, turn.getCity(),
                                requirement.getLevel(), requirement.getTargetDate(),
                                requirement.getStartTime(), requirement.getEndTime(),
                                userId).stream().limit(2).toList(),
                        List.of());
                cityWide.forEach(card -> card.getMeta().put("placeBinding", "city"));
                all.addAll(cityWide);
            }
            turn.addCards(all);
            return summarize(all);
        } catch (RuntimeException ex) {
            log.warn("advisor.activities failed requestId={} message={}", turn.getRequestId(), ex.getMessage());
            return error("约球活动查询暂时失败，请如实告知用户稍后重试");
        }
    }

    /** 装备推荐：普通装备 + 预算放宽兜底 + 秒杀（仅在用户明确要优惠时）。 */
    @Tool(name = "searchEquipment",
            description = "按球类、关键词与预算查询可立即购买的真实装备商品（球拍、球鞋、球、护具等）。只在用户要推荐/购买/筛选装备（如「推荐新手装备」「300元以内的球拍」「按预算筛装备」）时调用；只是咨询装备的参数、适配水平、质保等资料问题用 retrieveKnowledge。返回商品卡片（含商品 id、价格、库存、评分、卖点）。预算内无结果时会自动查找价格最接近的可买商品（budgetExpanded=true，需说明原预算与增加金额）；用户明确提到秒杀/特价/抢购时同时附带秒杀商品。")
    public String searchEquipment(
            @ToolParam(required = false, description = "球类编码；不传则沿用用户当前球类") String sportCode,
            @ToolParam(required = false, description = "装备关键词（如 球拍、鞋、手胶、护膝）；不传则按用户原话与上一轮关键词识别") String keyword,
            @ToolParam(required = false, description = "预算上限（元，整数）；不传则沿用用户需求里的预算") Integer maxPrice,
            ToolContext toolContext) {
        AdvisorTurn turn = turn(toolContext);
        if (turn == null) {
            return error("缺少顾问上下文");
        }
        try {
            List<String> sports = blank(sportCode) ? turn.querySports() : List.of(sportCode.trim());
            AgentRequirement requirement = turn.getRequirement();
            String resolvedKeyword = blank(keyword)
                    ? EquipmentQueryNormalizer.resolveQueryKeyword(turn.getMessage(),
                    requirement.getEquipmentKeyword(), turn.isStructuredCommand())
                    : keyword.trim();
            Integer budget = maxPrice != null ? maxPrice : turn.budget();
            boolean asksDiscount = containsAny(turn.getMessage(), "秒杀", "特价", "抢购", "便宜");
            List<AgentCard> result = new ArrayList<>();
            List<AgentCard> budgetFallbacks = new ArrayList<>();
            for (String sport : sports) {
                List<AgentCard> exact = withTimeout("equipment:" + sport,
                        () -> equipmentTool.searchEquipment(sport, resolvedKeyword, budget).stream().limit(2).toList(),
                        List.of());
                result.addAll(exact);
                if (exact.isEmpty() && budget != null) {
                    turn.stage("调整预算", budget + "元内暂无匹配，正在查找最接近预算的可买装备");
                    budgetFallbacks.addAll(withTimeout("equipment-fallback:" + sport,
                            () -> equipmentTool.searchClosestAboveBudget(sport, resolvedKeyword, budget), List.of()));
                }
                if (asksDiscount) {
                    result.addAll(withTimeout("seckill-equipment:" + sport,
                            () -> equipmentTool.searchSeckillEquipment(sport).stream().limit(2).toList(), List.of()));
                }
            }
            if (result.isEmpty() && !budgetFallbacks.isEmpty()) {
                budgetFallbacks.stream()
                        .min(Comparator.comparing((AgentCard card) -> decimalMeta(card, "budgetIncrease"),
                                Comparator.nullsLast(BigDecimal::compareTo)))
                        .ifPresent(result::add);
            }
            turn.addCards(result);
            return summarize(result);
        } catch (RuntimeException ex) {
            log.warn("advisor.equipment failed requestId={} message={}", turn.getRequestId(), ex.getMessage());
            return error("装备查询暂时失败，请如实告知用户稍后重试");
        }
    }

    /** 平台级预约/核销/退款规则（只读固定文本）。 */
    @Tool(name = "queryPlatformBookingRules",
            description = "读取平台已核验的场馆预约、核销、退款规则（平台级通用流程，不针对某一商品条款）。用户问平台预约规则、怎么订场、怎么核销等通用规则时可调用。")
    public String queryPlatformBookingRules() {
        try {
            return bookingRuleTool.queryPlatformBookingRules();
        } catch (RuntimeException ex) {
            log.warn("advisor.booking-rules failed message={}", ex.getMessage());
            return "平台预约规则暂时无法读取，请如实告知用户稍后再试。";
        }
    }

    // ---------------------------------------------------------------- 内部实现

    private List<AgentCard> searchPlacesWithExpansion(AdvisorTurn turn, String sportCode, Integer requestedRadius) {
        List<Integer> radii = AgentSearchRadiusPolicy.candidates(
                requestedRadius != null ? requestedRadius : turn.getRequirement().getMaxDistanceMeters());
        LinkedHashMap<String, AgentCard> merged = new LinkedHashMap<>();
        int initialCount = 0;
        int usedRadius = radii.getFirst();
        for (int index = 0; index < radii.size(); index++) {
            int radius = radii.get(index);
            if (index > 0) {
                turn.stage("扩大范围", formatRadius(usedRadius) + "内结果较少，正在扩大到" + formatRadius(radius));
            }
            int currentRadius = radius;
            List<AgentCard> found = withTimeout("places:" + sportCode + ":" + radius,
                    () -> placeTool.searchNearbyPlaces(sportCode, turn.getCity(), turn.getLng(),
                            turn.getLat(), currentRadius, null),
                    List.of());
            if (index == 0) {
                initialCount = found.size();
            }
            for (AgentCard card : found) {
                merged.putIfAbsent(placeCandidateKey(card), card);
            }
            usedRadius = radius;
            if (merged.size() >= MIN_PLACE_RECOMMENDATIONS) {
                break;
            }
        }
        if (usedRadius > radii.getFirst()) {
            turn.recordExpansion(radii.getFirst(), usedRadius, initialCount, merged.size());
        }
        return new ArrayList<>(merged.values());
    }

    private <T> T withTimeout(String step, Supplier<T> supplier, T fallback) {
        Future<T> future = timeoutExecutor.submit(supplier::get);
        try {
            return future.get(timeoutSeconds, TimeUnit.SECONDS);
        } catch (TimeoutException ex) {
            future.cancel(true);
            log.warn("advisor.tool timeout step={} timeoutSeconds={}", step, timeoutSeconds);
            return fallback;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("advisor.tool interrupted step={}", step);
            return fallback;
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() == null ? ex : ex.getCause();
            log.warn("advisor.tool failed step={} reason={} message={}",
                    step, cause.getClass().getSimpleName(), cause.getMessage());
            return fallback;
        }
    }

    private AdvisorTurn turn(ToolContext context) {
        return AdvisorTurn.from(context);
    }

    private String summarize(List<AgentCard> cards) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (AgentCard card : cards == null ? List.<AgentCard>of() : cards) {
            if (card == null) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("cardId", card.getCardId());
            item.put("type", card.getType());
            item.put("title", card.getTitle());
            if (notBlank(card.getSubtitle())) {
                item.put("subtitle", card.getSubtitle());
            }
            if (notBlank(card.getPrice())) {
                item.put("price", card.getPrice());
            }
            if (card.getTags() != null && !card.getTags().isEmpty()) {
                item.put("tags", card.getTags());
            }
            if (card.getAction() != null && notBlank(card.getAction().getId())) {
                item.put("id", card.getAction().getId());
            }
            if (card.getMeta() != null) {
                Map<String, Object> facts = new LinkedHashMap<>();
                for (String key : SUMMARY_META_KEYS) {
                    Object value = card.getMeta().get(key);
                    if (value != null) {
                        facts.put(key, value);
                    }
                }
                if (!facts.isEmpty()) {
                    item.put("facts", facts);
                }
            }
            list.add(item);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("cards", list);
        result.put("hint", list.isEmpty()
                ? "没有查到符合条件的真实卡片，请如实说明，不要编造商品或场所。"
                : "只能依据这些真实卡片回答；回答中提及具体场所/商品时请使用卡片里的名称、价格与事实。");
        return json(result);
    }

    private String error(String message) {
        return json(Map.of("cards", List.of(), "error", message));
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            return "{\"cards\":[],\"error\":\"工具结果序列化失败\"}";
        }
    }

    private String placeCandidateKey(AgentCard card) {
        if (card.getAction() != null && notBlank(card.getAction().getId())) {
            return card.getAction().getId();
        }
        return firstNotBlank(card.getTitle(), "unknown") + "|" + firstNotBlank(card.getSubtitle(), "");
    }

    private void attachPlaceContext(AgentCard product, AgentCard place) {
        if (product == null || place == null) {
            return;
        }
        Map<String, Object> meta = product.getMeta();
        meta.put("venueName", place.getTitle());
        meta.put("placeTitle", place.getTitle());
        meta.put("placeSubtitle", place.getSubtitle());
        meta.put("city", place.getMeta().get("city"));
        meta.put("placeRank", place.getMeta().get("placeRank"));
        meta.put("distanceMeters", place.getMeta().get("distanceMeters"));
        meta.put("placeSource", "amap");
        if (place.getAction() != null) {
            meta.put("placeId", place.getAction().getId());
        }
    }

    private String placeTitleOf(AdvisorTurn turn, String placeId) {
        for (AgentCard place : turn.cardsOfType(AgentConstants.CARD_PLACE)) {
            if (Objects.equals(placeId, placeIdOf(place))) {
                return firstNotBlank(place.getTitle(), "");
            }
        }
        return "";
    }

    private boolean matchesSport(AgentCard place, String sportCode) {
        if (blank(sportCode)) {
            return true;
        }
        String placeSport = stringMeta(place, "sportCode");
        return placeSport.isBlank() || placeSport.equals(sportCode);
    }

    private String placeIdOf(AgentCard card) {
        if (AgentConstants.CARD_PLACE.equals(card.getType()) && card.getAction() != null
                && card.getAction().getId() != null) {
            return card.getAction().getId();
        }
        return "";
    }

    private Integer placeRankOf(AgentCard place) {
        if (place == null || place.getMeta() == null) {
            return null;
        }
        Object value = place.getMeta().get("placeRank");
        return value instanceof Number number ? number.intValue() : null;
    }

    private String stringMeta(AgentCard card, String key) {
        if (card == null || card.getMeta() == null) {
            return "";
        }
        Object value = card.getMeta().get(key);
        if (value == null) {
            return "";
        }
        String text = String.valueOf(value).trim();
        if ("venueName".equals(key) && text.matches("\\d+")) {
            return "";
        }
        return text;
    }

    private BigDecimal decimalMeta(AgentCard card, String key) {
        if (card == null || card.getMeta() == null) {
            return null;
        }
        Object value = card.getMeta().get(key);
        if (value instanceof BigDecimal decimal) {
            return decimal;
        }
        if (value instanceof Number number) {
            return BigDecimal.valueOf(number.doubleValue());
        }
        try {
            return value == null ? null : new BigDecimal(String.valueOf(value));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private String formatRadius(int meters) {
        return meters % 1000 == 0 ? (meters / 1000) + "km" : meters + "m";
    }

    private boolean containsAny(String text, String... keywords) {
        if (text == null) {
            return false;
        }
        for (String keyword : keywords) {
            if (text.contains(keyword)) {
                return true;
            }
        }
        return false;
    }

    private String firstNotBlank(String... values) {
        if (values == null) {
            return "";
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return "";
    }

    private boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    private boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private String abbreviate(String value) {
        return value == null || value.length() <= 12 ? value : value.substring(0, 12);
    }

    @PreDestroy
    public void shutdown() {
        timeoutExecutor.shutdownNow();
    }
}

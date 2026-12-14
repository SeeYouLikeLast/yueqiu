package com.hm.badminton.dto.agent;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Structured, mergeable constraints remembered for one AI conversation. */
@Data
public class AgentRequirement {
    private List<String> sportCodes = new ArrayList<>();
    private String city;
    private LocalDate targetDate;
    private LocalTime startTime;
    private LocalTime endTime;
    private Integer durationMinutes;
    private BigDecimal minBudget;
    private BigDecimal maxBudget;
    private Integer maxDistanceMeters;
    private String level;
    /** Normalized equipment category/keyword, for example "鞋" or "球拍". */
    private String equipmentKeyword;
    /** Soft requirements used by scoring and RAG, such as parking, lighting or beginner friendly. */
    private List<String> preferenceTags = new ArrayList<>();
    private List<String> avoidTags = new ArrayList<>();
    /** BALANCED, PRICE, DISTANCE, RATING or TIME. */
    private String sortPreference = "BALANCED";
    private boolean availabilityRequired = true;
    private boolean refundableRequired;
    /** Records which parser supplied a field, making merged cross-turn requirements explainable. */
    private Map<String, String> fieldSources = new LinkedHashMap<>();
    private List<String> intents = new ArrayList<>();
    private List<String> lastSelectedCardIds = new ArrayList<>();
    /**
     * 跨轮指代锚点：用户说「这个场地几点关门」「它能退吗」时，靠它把指代接回上一轮实体。
     * type 取 venue / product / activity；id 用卡片上的业务编号（场所是高德 POI id，商品是商品 id）。
     */
    private String focusEntityType;
    private String focusEntityId;
    /** 实体展示名，供检索侧做名称兜底解析（语料的实体编号与业务 id 不同源）。 */
    private String focusEntityLabel;
}

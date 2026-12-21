package com.hm.badminton.service.agent.impl;

import com.hm.badminton.dto.agent.AgentRequirement;
import com.hm.badminton.service.agent.graph.AgentRouteIntent;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 确定性意图分流。
 *
 * <p>路由必须可解释、可测试：模型只负责「选卡片」，不负责决定这一轮走哪条业务链路。
 * 现有推荐链路已经稳定，因此规则设计成**保守加分**——只有出现明确的闲聊、人工或
 * 资料型提问信号时才离开推荐路径，其余一律回落 {@link AgentRouteIntent#RECOMMEND}，
 * 保证改造不会把原本能推荐的问题误判进问答路径。</p>
 */
@Component
public class AgentIntentRouter {

    /** 明确要人工或属于纠纷，必须先于一切业务判断。 */
    private static final List<String> HUMAN_KEYWORDS = List.of(
            "投诉", "转人工", "找人工", "人工客服", "人工服务", "要人工",
            "举报", "报警", "律师", "起诉", "监管", "曝光", "退一赔三");

    /**
     * 强推荐信号：出现即判定为推荐需求，即使句子里同时有「规则」「参数」等资料词。
     * 例如「附近有没有停车方便的场馆」问的是候选场所，不是停车规则。
     */
    private static final List<String> RECOMMEND_KEYWORDS = List.of(
            "推荐", "附近", "约球", "组局", "搭子", "球局", "订场", "预订", "预约场地",
            "买一个", "买一", "买双", "找一", "筛选", "换个", "换一个", "更近", "便宜点",
            "预算", "有什么好", "有没有场地", "帮我找", "帮我选");

    /**
     * 资料型提问的领域词：命中且是问句时走知识检索。
     *
     * <p>补词的口径（TASK-001 端到端验收暴露 6 条资料型问题被误判进推荐）：只收
     * <b>在语料里有明确答案、且不会与候选检索混淆</b>的领域词。像「附近」「推荐」
     * 这类动作词绝不加，加了会把推荐需求吞进问答；而只要句子里还有强推荐词，
     * 第 4 步就会被 {@link #RECOMMEND_KEYWORDS} 挡回推荐（如「附近哪里能维修球拍」）。</p>
     */
    private static final List<String> KNOWLEDGE_KEYWORDS = List.of(
            "规则", "条款", "质保", "保修", "保固", "参数", "规格", "材质", "磅数", "磅",
            "型号", "重量", "尺寸", "尺码", "营业", "开放时间", "关门", "几点开", "几点关",
            "地址", "电话", "停车", "淋浴", "退款", "退订", "改期", "取消", "核销", "有效期",
            "注意事项", "区别", "怎么选", "适合新手", "能带", "可以带", "儿童", "学生", "包场",
            // 商品故障与售后：开胶/断框这类问题在装备条款里有明确责任划分与处理方式。
            "开胶", "脱胶", "开线", "断了", "断线", "断框", "断裂", "变形", "维修", "售后", "换新",
            // 其余可量化的规格参数（气压、硬度等）。
            "气压", "硬度", "配重", "平衡点", "拍面", "线径",
            // 场馆服务规则：私教开课人数、球类能否混用、适配水平都写在文档里。
            "开课", "私教", "混用", "水平");

    /**
     * 问句形态。没有这些标记时，句子更像指令（「给我推荐…」）而不是提问。
     *
     * <p>{@code 谁} 是为「拍框断了算谁的」这类责任归属问句补的：它有疑问语义但
     * 不含常见疑问词，缺了它这条会被判成指令而走推荐。</p>
     */
    private static final Pattern QUESTION_PATTERN = Pattern.compile(
            "[？?]|吗|呢|多少|几个|怎么|如何|是否|能不能|可不可以|为什么|什么|哪|谁|多久|几点|几天"
                    + "|有没有|要不要|需不需要|合不合|算不算");

    /** 指代上一轮实体的表达，用于把 focus 锚点带进本轮（含「这件/这款」等量词指代）。 */
    private static final Pattern FOCUS_REFERENCE_PATTERN = Pattern.compile(
            "这个|这件|这款|这套|这把|这支|这双|这顶|这台|这包|那个|那件|那款|那双"
                    + "|该场地|该场馆|该商品|它|这家|那家|刚才(说|提|推荐)的|上面(说|提)的|前面(说|提)的");

    /** 业务领域名词：顾问模式下规则凭它直接判「有业务信号」，避免每条消息都多调一次路由模型。 */
    private static final Pattern BUSINESS_HINT_PATTERN = Pattern.compile(
            "场地|场馆|球场|球馆|打球|羽毛|乒乓|足球|篮球|网球|排球|装备|球拍|球鞋|拍子|约球|约局|球局|组局"
                    + "|订场|预订|预约|价格|收费|多少钱|费用|教练|私教|团购|退款|改期|营业|规则|条款|质保|保修"
                    + "|售后|维修|开胶|脱胶|断框|断裂|磅数|气压|尺码|规格|参数|优惠|预算|秒杀|特价");

    /** 整句寒暄：必须整句匹配，避免「你好，今晚附近有场地吗」被判成闲聊。 */
    private static final List<Pattern> SMALL_TALK_PATTERNS = List.of(
            Pattern.compile("^(你|您)?好(呀|啊|哦|哈|哇)?$"),
            Pattern.compile("^(嗨|哈喽|hello|hi|hey|在吗|在不在|早|早上好|晚上好)$"),
            Pattern.compile("^(谢谢|多谢|感谢|谢了)(你|您)?(啦|了|哈)?$"),
            Pattern.compile("^(再见|拜拜|回头聊|先这样|没事了|先这样吧)$"),
            Pattern.compile("^(哈哈+|嘿嘿+|嗯+|哦+|好的|好|ok|okay)$"),
            Pattern.compile("^(你是谁|你叫什么|你是干什么的|你能做什么|你会什么|你都会啥|怎么用你)$"));

    private static final String DEFAULT_CHITCHAT_REPLY =
            "我是「约个球」的智能助手，可以帮你找附近场馆、看可加入的约球局，也能查场馆和装备资料。";

    /**
     * 本轮应该进入哪条业务链路。
     *
     * @param message     用户原始问题
     * @param requirement 本轮合并后的结构化需求（提供 BOOKING_RULES 这类规则命中）
     */
    public AgentRouteIntent route(String message, AgentRequirement requirement) {
        String text = message == null ? "" : message.trim();
        if (text.isEmpty()) {
            return AgentRouteIntent.RECOMMEND;
        }
        // 1. 纠纷/人工优先，避免「我要投诉你们推荐的场地」被当成推荐需求继续查库。
        if (isHumanRequest(text)) {
            return AgentRouteIntent.HUMAN;
        }
        // 2. 整句寒暄。必须是整句，业务问题里带「你好」不算。
        if (isSmallTalk(text)) {
            return AgentRouteIntent.CHITCHAT;
        }
        // 3. 预约规则类问题在需求合并阶段已被识别为独立意图，直接走知识检索。
        if (requirement != null && requirement.getIntents() != null
                && requirement.getIntents().contains("BOOKING_RULES")) {
            return AgentRouteIntent.RAG_QA;
        }
        // 4. 资料型提问。
        if (isKnowledgeQuestion(text)) {
            return AgentRouteIntent.RAG_QA;
        }
        return AgentRouteIntent.RECOMMEND;
    }

    /** 寒暄的固定回复；不是寒暄时返回 null，交给下游兜底。 */
    public String chitchatReply(String message) {
        String text = message == null ? "" : message.trim();
        if (isGreeting(text)) {
            return "你好，我是「约个球」的智能助手。想找场馆、找约球局，或者问装备资料，直接说就行。";
        }
        if (isThanks(text)) {
            return "不客气，还需要找场地或约球随时叫我。";
        }
        if (isGoodbye(text)) {
            return "好的，下次想打球再来找我。";
        }
        return DEFAULT_CHITCHAT_REPLY;
    }

    /** 是否在指代上一轮提到的实体（「这个场地」「那家店」「它」）。 */
    public boolean isFocusReference(String message) {
        return message != null && FOCUS_REFERENCE_PATTERN.matcher(message).find();
    }

    public static boolean isHumanRequest(String message) {
        return message != null && containsAny(message, HUMAN_KEYWORDS);
    }

    /**
     * 整句寒暄。静态方法供需求合并阶段复用，避免为了寒暄仍然调用一次模型抽取。
     */
    public static boolean isSmallTalk(String message) {
        if (message == null) {
            return false;
        }
        String normalized = normalize(message);
        if (normalized.isEmpty() || normalized.length() > 12) {
            return false;
        }
        return SMALL_TALK_PATTERNS.stream().anyMatch(pattern -> pattern.matcher(normalized).matches());
    }

    /**
     * 资料型提问：既要有问句形态，也要有资料领域词，且不能被强推荐词覆盖。
     * 三个条件同时成立才判定，宁可回落推荐路径，也不要把推荐问题吞进问答。
     */
    public static boolean isKnowledgeQuestion(String message) {
        if (message == null || message.isBlank()) {
            return false;
        }
        String text = message.trim();
        if (containsAny(text, RECOMMEND_KEYWORDS)) {
            return false;
        }
        if (!QUESTION_PATTERN.matcher(text).find()) {
            return false;
        }
        return containsAny(text, KNOWLEDGE_KEYWORDS);
    }

    /**
     * 顾问模式下规则能否有把握地把本轮交给子 Agent。
     *
     * <p>命中任意推荐词、资料词、指代上一轮实体或业务领域名词就算有业务信号；
     * 没有信号的消息才交给 {@code AgentLlmIntentRouter} 兜底判定，规则本身不做猜测。</p>
     */
    public boolean hasBusinessSignal(String message, AgentRequirement requirement) {
        if (message == null || message.isBlank()) {
            return false;
        }
        if (requirement != null && requirement.getIntents() != null
                && requirement.getIntents().contains("BOOKING_RULES")) {
            return true;
        }
        if (containsAny(message, RECOMMEND_KEYWORDS) || containsAny(message, KNOWLEDGE_KEYWORDS)) {
            return true;
        }
        if (isFocusReference(message)) {
            return true;
        }
        return BUSINESS_HINT_PATTERN.matcher(message).find();
    }

    private static boolean isGreeting(String message) {
        String normalized = normalize(message);
        return SMALL_TALK_PATTERNS.get(0).matcher(normalized).matches()
                || SMALL_TALK_PATTERNS.get(1).matcher(normalized).matches();
    }

    private static boolean isThanks(String message) {
        return SMALL_TALK_PATTERNS.get(2).matcher(normalize(message)).matches();
    }

    private static boolean isGoodbye(String message) {
        return SMALL_TALK_PATTERNS.get(3).matcher(normalize(message)).matches();
    }

    /** 去掉空白与常见标点并转小写，让「你好呀！」和「你好呀」走同一条规则。 */
    private static String normalize(String message) {
        return message == null ? "" : message
                .replaceAll("[\\s，。！？、,.!?~～…]+", "")
                .toLowerCase(Locale.ROOT);
    }

    private static boolean containsAny(String text, List<String> keywords) {
        for (String keyword : keywords) {
            if (text.contains(keyword)) {
                return true;
            }
        }
        return false;
    }
}

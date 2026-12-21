package com.hm.badminton;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hm.badminton.config.AgentProperties;
import com.hm.badminton.entity.AgentConversation;
import com.hm.badminton.entity.AgentMessage;
import com.hm.badminton.dto.agent.AgentCard;
import com.hm.badminton.dto.agent.AgentChatRequest;
import com.hm.badminton.dto.agent.AgentChatResponse;
import com.hm.badminton.dto.agent.AgentKnowledgeCitation;
import com.hm.badminton.dto.agent.AgentRequirement;
import com.hm.badminton.dto.agent.AgentTurnContext;
import com.hm.badminton.mapper.agent.AgentConversationMapper;
import com.hm.badminton.mapper.agent.AgentMessageMapper;
import com.hm.badminton.service.agent.impl.AgentPersistenceService;
import com.hm.badminton.utils.IdGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AgentPersistenceServiceTest {

    private final Map<String, String> values = new HashMap<>();
    private final Map<String, List<String>> lists = new HashMap<>();
    private final Map<String, Map<String, Double>> sortedSets = new HashMap<>();
    private AgentPersistenceService service;
    private final AgentConversationMapper conversationMapper = mock(AgentConversationMapper.class);
    private final AgentMessageMapper messageMapper = mock(AgentMessageMapper.class);
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        IdGenerator idGenerator = mock(IdGenerator.class);
        when(idGenerator.nextId()).thenReturn(101L, 102L, 103L, 104L);

        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOperations = mock(ValueOperations.class);
        ListOperations<String, String> listOperations = mock(ListOperations.class);
        ZSetOperations<String, String> zSetOperations = mock(ZSetOperations.class);
        when(redis.opsForValue()).thenReturn(valueOperations);
        when(redis.opsForList()).thenReturn(listOperations);
        when(redis.opsForZSet()).thenReturn(zSetOperations);

        when(valueOperations.get(anyString())).thenAnswer(invocation -> values.get(invocation.getArgument(0)));
        doAnswer(invocation -> {
            values.put(invocation.getArgument(0), invocation.getArgument(1));
            return null;
        }).when(valueOperations).set(anyString(), anyString(), any(Duration.class));

        when(listOperations.rightPush(anyString(), anyString())).thenAnswer(invocation -> {
            List<String> rows = lists.computeIfAbsent(invocation.getArgument(0), ignored -> new ArrayList<>());
            rows.add(invocation.getArgument(1));
            return (long) rows.size();
        });
        doAnswer(invocation -> null).when(listOperations).trim(anyString(), anyLong(), anyLong());
        when(listOperations.range(anyString(), anyLong(), anyLong())).thenAnswer(invocation ->
                new ArrayList<>(lists.getOrDefault(invocation.getArgument(0), List.of())));

        when(zSetOperations.add(anyString(), anyString(), anyDouble())).thenAnswer(invocation -> {
            sortedSets.computeIfAbsent(invocation.getArgument(0), ignored -> new LinkedHashMap<>())
                    .put(invocation.getArgument(1), invocation.getArgument(2));
            return true;
        });
        when(zSetOperations.reverseRange(anyString(), anyLong(), anyLong())).thenAnswer(invocation -> {
            long start = invocation.getArgument(1);
            long end = invocation.getArgument(2);
            List<String> members = sortedSets.getOrDefault(invocation.getArgument(0), Map.of()).entrySet().stream()
                    .sorted(Map.Entry.<String, Double>comparingByValue(Comparator.reverseOrder()))
                    .map(Map.Entry::getKey)
                    .toList();
            if (start >= members.size()) return Set.of();
            int last = end < 0 ? members.size() : Math.min(members.size(), (int) end + 1);
            return new LinkedHashSet<>(members.subList((int) start, last));
        });
        when(redis.expire(anyString(), any(Duration.class))).thenReturn(true);
        when(redis.delete(anyCollection())).thenAnswer(invocation -> {
            long removed = 0;
            for (String key : invocation.<java.util.Collection<String>>getArgument(0)) {
                if (values.remove(key) != null) removed++;
                if (lists.remove(key) != null) removed++;
            }
            return removed;
        });
        when(zSetOperations.remove(anyString(), any(Object[].class))).thenAnswer(invocation -> {
            Map<String, Double> members = sortedSets.get(invocation.getArgument(0));
            if (members == null) return 0L;
            long removed = 0;
            Object[] arguments = invocation.getArguments();
            for (int index = 1; index < arguments.length; index++) {
                Object member = arguments[index];
                if (members.remove(String.valueOf(member)) != null) removed++;
            }
            return removed;
        });

        AgentProperties properties = new AgentProperties();
        service = new AgentPersistenceService(conversationMapper, messageMapper, idGenerator,
                json, redis, properties);
    }

    private static final String DETAILS = """
            {"cards":[],"citations":[{"refId":"ref-001","entityId":"EQ-0001","excerpt":"18-24 lbs"}],
             "quickReplies":["看看附近可订的场地","今晚附近能打球吗"]}
            """;

    private AgentChatResponse response(List<AgentCard> cards) {
        var citation = new AgentKnowledgeCitation();
        citation.setRefId("ref-001");
        citation.setEntityId("EQ-0001");
        citation.setExcerpt("18-24 lbs");
        return new AgentChatResponse(11L, "穿线 [ref-001]", cards,
                List.of("看看附近可订的场地", "今晚附近能打球吗"), true, List.of(citation));
    }

    @Test
    void memberRoundTripWithoutCards() {
        var rows = new ArrayList<AgentMessage>();
        when(messageMapper.insert(any(AgentMessage.class))).thenAnswer(inv -> {
            rows.add(inv.getArgument(0));
            return 1;
        });
        when(conversationMapper.selectById(11L)).thenReturn(new AgentConversation().setId(11L).setUserId(7L).setStatus(1));
        when(messageMapper.selectList(any())).thenReturn(rows);
        service.completeTurn(new AgentTurnContext(11L, 7L, null), response(List.of()), new AgentRequirement());
        var message = service.messages(7L, null, 11L).getFirst();
        assertThat(message.getContent()).isEqualTo("穿线 [ref-001]");
        assertDetails(message);
    }

    private void assertDetails(Object message) {
        var data = json.valueToTree(message);
        assertThat(data.at("/citations/0/excerpt").asText()).isEqualTo("18-24 lbs");
        assertThat(data.at("/quickReplies/0").asText()).isEqualTo("看看附近可订的场地");
        assertThat(data.at("/quickReplies/1").asText()).isEqualTo("今晚附近能打球吗");
    }

    @Test
    void guestHistoryRestoresDetailsAndLegacyMessages() {
        String guest = "guest-session-123456789012345";
        AgentChatRequest request = new AgentChatRequest();
        request.setMessage("穿线磅数");
        var turn = service.beginTurn(0L, guest, request);
        lists.values().iterator().next().add(DETAILS);
        var history = service.messages(0L, guest, turn.conversationId());
        assertThat(history).hasSize(2);
        assertDetails(history.get(1));
    }

    @Test
    void memberHistoryRestoresDetailsAndLegacyCardArrays() {
        when(conversationMapper.selectById(11L)).thenReturn(new AgentConversation().setId(11L).setUserId(7L).setStatus(1));
        when(messageMapper.selectList(any())).thenReturn(List.of(
                new AgentMessage().setCardsJson("[{\"cardId\":\"old\"}]"),
                new AgentMessage().setCardsJson(DETAILS)));
        var history = service.messages(7L, null, 11L);
        assertThat(history.get(0).getCards().getFirst().getCardId()).isEqualTo("old");
        assertDetails(history.get(1));
    }

    @Test
    void guestShouldCreateAndRestoreRedisHistory() {
        AgentChatRequest request = new AgentChatRequest();
        request.setMessage("今晚附近打羽毛球");
        String anonymousId = "guest-session-123456789012345";

        AgentTurnContext turn = service.beginTurn(0L, anonymousId, request);
        AgentRequirement requirement = new AgentRequirement();
        requirement.setSportCodes(List.of("badminton"));
        AgentCard card = new AgentCard();
        card.setCardId("place:1");
        service.completeTurn(turn, response(List.of(card)), requirement);
        assertDetails(service.messages(0L, anonymousId, turn.conversationId()).get(1));

        assertThat(turn.anonymous()).isTrue();
        assertThat(turn.conversationId()).isNegative();
        assertThat(service.conversations(0L, anonymousId)).singleElement()
                .satisfies(item -> assertThat(item.getTitle()).isEqualTo("今晚附近打羽毛球"));
        assertThat(service.messages(0L, anonymousId, turn.conversationId()))
                .extracting("role")
                .containsExactly("user", "assistant");
        assertThat(service.requirementsJson(turn)).contains("badminton");

        service.deleteConversation(0L, anonymousId, turn.conversationId());
        assertThat(service.conversations(0L, anonymousId)).isEmpty();
    }
}

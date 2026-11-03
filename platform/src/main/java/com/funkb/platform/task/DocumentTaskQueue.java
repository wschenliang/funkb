package com.funkb.platform.task;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.funkb.platform.knowledge.KnowledgeService.KnowledgeView;
import java.util.List;
import java.util.UUID;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

@Component
public class DocumentTaskQueue {

    static final String QUEUE_KEY = "funkb:q:default";

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;

    public DocumentTaskQueue(StringRedisTemplate redis, ObjectMapper objectMapper) {
        this.redis = redis;
        this.objectMapper = objectMapper;
    }

    public void enqueue(KnowledgeView knowledge) {
        DocumentTask task = new DocumentTask(
                UUID.randomUUID(),
                "document:process",
                "default",
                knowledge.tenantId(),
                1,
                3,
                7200,
                new DocumentTask.Payload(
                        knowledge.id(),
                        knowledge.knowledgeBaseId(),
                        knowledge.filePath(),
                        knowledge.fileName(),
                        knowledge.fileType()));
        push(task);
    }

    public void enqueueKnowledgeDelete(long tenantId, List<UUID> knowledgeIds) {
        push(envelope("knowledge:delete", tenantId, new KnowledgeDeletePayload(knowledgeIds)));
    }

    public void enqueueKbDelete(long tenantId, UUID knowledgeBaseId) {
        push(envelope("kb:delete", tenantId, new KbDeletePayload(knowledgeBaseId)));
    }

    private static TaskEnvelope envelope(String type, long tenantId, Object payload) {
        return new TaskEnvelope(UUID.randomUUID(), type, "default", tenantId, 1, 3, 7200, payload);
    }

    private void push(Object task) {
        try {
            redis.opsForList().rightPush(QUEUE_KEY, objectMapper.writeValueAsString(task));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("failed to encode task", ex);
        }
    }

    public record DocumentTask(
            UUID taskId,
            String type,
            String queue,
            long tenantId,
            int attempt,
            int maxRetry,
            int timeoutSec,
            Payload payload) {

        public record Payload(
                UUID knowledgeId,
                UUID knowledgeBaseId,
                String filePath,
                String fileName,
                String fileType) {
        }
    }

    public record TaskEnvelope(
            UUID taskId,
            String type,
            String queue,
            long tenantId,
            int attempt,
            int maxRetry,
            int timeoutSec,
            Object payload) {
    }

    public record KnowledgeDeletePayload(List<UUID> knowledgeIds) {
    }

    public record KbDeletePayload(UUID knowledgeBaseId) {
    }
}

package com.rainexis.backend.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;

@TableName("t_ai_call_usage")
public class TAiCallUsage {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long taskId;
    private Long submissionId;
    private Long assignmentId;
    private String idempotencyKey;
    private Integer attemptIndex;
    private String stage;
    private String provider;
    private String requestedModel;
    private String modelName;
    private String status;
    private String errorCode;
    private String finishReason;
    private Integer httpStatus;
    private Integer promptTokens;
    private Integer completionTokens;
    private Integer totalTokens;
    private Integer reasoningTokens;
    private Integer cachedPromptTokens;
    private Integer cacheMissTokens;
    private Integer nonReasoningTokens;
    private String groupId;
    private String usageSource;
    private Long latencyMs;
    private LocalDateTime createdAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getTaskId() { return taskId; }
    public void setTaskId(Long taskId) { this.taskId = taskId; }
    public Long getSubmissionId() { return submissionId; }
    public void setSubmissionId(Long submissionId) { this.submissionId = submissionId; }
    public Long getAssignmentId() { return assignmentId; }
    public void setAssignmentId(Long assignmentId) { this.assignmentId = assignmentId; }
    public String getIdempotencyKey() { return idempotencyKey; }
    public void setIdempotencyKey(String idempotencyKey) { this.idempotencyKey = idempotencyKey; }
    public Integer getAttemptIndex() { return attemptIndex; }
    public void setAttemptIndex(Integer attemptIndex) { this.attemptIndex = attemptIndex; }
    public String getStage() { return stage; }
    public void setStage(String stage) { this.stage = stage; }
    public String getProvider() { return provider; }
    public void setProvider(String provider) { this.provider = provider; }
    public String getRequestedModel() { return requestedModel; }
    public void setRequestedModel(String requestedModel) { this.requestedModel = requestedModel; }
    public String getModelName() { return modelName; }
    public void setModelName(String modelName) { this.modelName = modelName; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getErrorCode() { return errorCode; }
    public void setErrorCode(String errorCode) { this.errorCode = errorCode; }
    public String getFinishReason() { return finishReason; }
    public void setFinishReason(String finishReason) { this.finishReason = finishReason; }
    public Integer getHttpStatus() { return httpStatus; }
    public void setHttpStatus(Integer httpStatus) { this.httpStatus = httpStatus; }
    public Integer getPromptTokens() { return promptTokens; }
    public void setPromptTokens(Integer promptTokens) { this.promptTokens = promptTokens; }
    public Integer getCompletionTokens() { return completionTokens; }
    public void setCompletionTokens(Integer completionTokens) { this.completionTokens = completionTokens; }
    public Integer getTotalTokens() { return totalTokens; }
    public void setTotalTokens(Integer totalTokens) { this.totalTokens = totalTokens; }
    public Integer getReasoningTokens() { return reasoningTokens; }
    public void setReasoningTokens(Integer reasoningTokens) { this.reasoningTokens = reasoningTokens; }
    public Integer getCachedPromptTokens() { return cachedPromptTokens; }
    public void setCachedPromptTokens(Integer cachedPromptTokens) { this.cachedPromptTokens = cachedPromptTokens; }
    public Integer getCacheMissTokens() { return cacheMissTokens; }
    public void setCacheMissTokens(Integer cacheMissTokens) { this.cacheMissTokens = cacheMissTokens; }
    public Integer getNonReasoningTokens() { return nonReasoningTokens; }
    public void setNonReasoningTokens(Integer nonReasoningTokens) { this.nonReasoningTokens = nonReasoningTokens; }
    public String getGroupId() { return groupId; }
    public void setGroupId(String groupId) { this.groupId = groupId; }
    public String getUsageSource() { return usageSource; }
    public void setUsageSource(String usageSource) { this.usageSource = usageSource; }
    public Long getLatencyMs() { return latencyMs; }
    public void setLatencyMs(Long latencyMs) { this.latencyMs = latencyMs; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}

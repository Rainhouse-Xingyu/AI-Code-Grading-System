package com.rainexis.backend.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.io.Serializable;
import java.time.LocalDateTime;
import io.swagger.annotations.ApiModel;
import io.swagger.annotations.ApiModelProperty;
import lombok.Getter;
import lombok.Setter;

/**
 * AI评分任务表实体类
 * 记录每次AI评分任务的执行状态、使用的模型、Token消耗以及重试信息
 */
@Getter
@Setter
@TableName("t_ai_task")
@ApiModel(value = "TAiTask对象", description = "AI评分任务实体")
public class TAiTask implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 任务主键ID，自增 */
    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    /** 关联提交记录ID */
    @TableField("submission_id")
    private Long submissionId;

    /** 关联作业ID */
    @TableField("assignment_id")
    private Long assignmentId;

    /** 教师一次批量发起评分生成的批次号 */
    @TableField("batch_id")
    private String batchId;

    /** AI模型名称：deepseek / local */
    @ApiModelProperty("deepseek / local")
    @TableField("model_name")
    private String modelName;

    /** 任务执行状态：pending（等待）/ running（执行中）/ success（成功）/ failed（失败）/ cancelled（已结束） */
    @ApiModelProperty("pending/running/success/failed")
    @TableField("status")
    private String status;

    /** 输入提示词消耗的Token数 */
    @TableField("prompt_tokens")
    private Integer promptTokens;

    /** AI回复消耗的Token数 */
    @TableField("completion_tokens")
    private Integer completionTokens;

    /** Token总消耗量 */
    @TableField("total_tokens")
    private Integer totalTokens;

    /** 任务失败时的错误信息 */
    @TableField("error_message")
    private String errorMessage;

    /** 失败后的重试次数 */
    @ApiModelProperty("失败重试次数")
    @TableField("retry_count")
    private Integer retryCount;

    /** 任务开始执行时间 */
    @TableField("start_time")
    private LocalDateTime startTime;

    /** 任务结束时间 */
    @TableField("end_time")
    private LocalDateTime endTime;

    /** 记录创建时间 */
    @TableField("created_at")
    private LocalDateTime createdAt;

    /** M02: 评分轮次号（同提交每次全量重评递增，失败阶段重试保持同轮次） */
    @TableField("round_no")
    private Integer roundNo;

    /** M02: 重试模式（full / failed_stages） */
    @TableField("retry_mode")
    private String retryMode;

    /** M02: 本次需要执行的阶段列表（逗号分隔：ast_evidence,source_llm,ai_process） */
    @TableField("target_stages")
    private String targetStages;

    /** M02: 本轮评分标准快照 SHA-256 */
    @TableField("rubric_hash")
    private String rubricHash;

    /** M02: 本轮提交源码结构快照 SHA-256 */
    @TableField("source_hash")
    private String sourceHash;

    /** M02: 本轮评分范围 scope_id */
    @TableField("scope_id")
    private String scopeId;

    /** M03: 任务进入 Redis Stream 排队的时间（与实际执行 startTime 严格分离） */
    @TableField("queued_at")
    private LocalDateTime queuedAt;

    /** M03: Worker 最近一次通过身份校验的心跳时间 */
    @TableField("heartbeat_at")
    private LocalDateTime heartbeatAt;

    /** M03: 当前执行租约过期时间 */
    @TableField("lease_expires_at")
    private LocalDateTime leaseExpiresAt;

    /** M03: 持有当前执行租约的实例级唯一 Worker 标识 */
    @TableField("worker_id")
    private String workerId;

    /** M03: 当前执行尝试的唯一身份标识（fencing token） */
    @TableField("execution_id")
    private String executionId;

    /** M03: 租约版本号（每次领取或超时回收递增，防止旧 Worker 污染） */
    @TableField("lease_version")
    private Integer leaseVersion;

    /** M03: 超时/故障自动恢复次数（受上限保护，禁止无限循环） */
    @TableField("recovery_count")
    private Integer recoveryCount;

    /** M03: Redis Stream XADD 返回的消息 ID */
    @TableField("stream_message_id")
    private String streamMessageId;

    /** M03: 派发一致性状态：not_dispatched / dispatching / dispatched / dispatch_failed / not_required */
    @TableField("dispatch_status")
    private String dispatchStatus;

    /** M03: 本次派发开始时间（用于检测后端派发中途崩溃并补偿） */
    @TableField("dispatch_started_at")
    private LocalDateTime dispatchStartedAt;

    /** M03: 当前执行子阶段（ast_evidence / llm_calling / callback_sending），用于识别外部调用不确定窗口 */
    @TableField("current_phase")
    private String currentPhase;

    /** M03: 数据库级跨实例活动任务唯一锁键（活动态为 sub:{submissionId}，终态置 NULL） */
    @TableField("active_lock_key")
    private String activeLockKey;

    /** M04: 首次获得执行租约的时间锚点（跨故障恢复绝不重置，用于限制累计执行时长） */
    @TableField("first_started_at")
    private LocalDateTime firstStartedAt;
}

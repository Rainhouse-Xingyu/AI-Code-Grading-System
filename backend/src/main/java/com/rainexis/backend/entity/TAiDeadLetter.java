package com.rainexis.backend.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.io.Serializable;
import java.time.LocalDateTime;
import lombok.Getter;
import lombok.Setter;

/**
 * M03: 异步评分死信与回调补偿异常记录表（不保存完整学生源码、AI交互记录或密钥）
 */
@Getter
@Setter
@TableName("t_ai_dead_letter")
public class TAiDeadLetter implements Serializable {
    private static final long serialVersionUID = 1L;

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    @TableField("task_id")
    private Long taskId;

    @TableField("submission_id")
    private Long submissionId;

    @TableField("assignment_id")
    private Long assignmentId;

    @TableField("round_no")
    private Integer roundNo;

    @TableField("execution_id")
    private String executionId;

    /** dispatch / ast_evidence / source_llm / callback / recovery */
    @TableField("failure_stage")
    private String failureStage;

    @TableField("error_type")
    private String errorType;

    @TableField("error_message")
    private String errorMessage;

    @TableField("retry_count")
    private Integer retryCount;

    @TableField("first_failed_at")
    private LocalDateTime firstFailedAt;

    @TableField("last_failed_at")
    private LocalDateTime lastFailedAt;

    @TableField("stage_result_ids")
    private String stageResultIds;

    @TableField("usage_record_ids")
    private String usageRecordIds;

    @TableField("safe_to_retry")
    private Boolean safeToRetry;

    /** open / reprocessed / ignored */
    @TableField("status")
    private String status;

    @TableField("resolution_note")
    private String resolutionNote;

    @TableField("created_at")
    private LocalDateTime createdAt;

    @TableField("updated_at")
    private LocalDateTime updatedAt;
}

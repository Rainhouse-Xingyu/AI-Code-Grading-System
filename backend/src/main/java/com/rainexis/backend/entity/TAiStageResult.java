package com.rainexis.backend.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.io.Serializable;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import lombok.Getter;
import lombok.Setter;

/**
 * M02 独立评分阶段持久化记录表（t_ai_stage_result）
 * 记录 ast_evidence / source_llm / ai_process 三个阶段的独立状态、快照校验指纹、模型结果与失败原因，
 * 避免阶段结果仅驻留 LangGraph 内存或被其他阶段失败覆盖。
 */
@Getter
@Setter
@TableName("t_ai_stage_result")
public class TAiStageResult implements Serializable {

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

    /** 阶段标识：ast_evidence / source_llm / ai_process */
    @TableField("stage")
    private String stage;

    /** 逻辑阶段状态：pending / running / success / failed / skipped / review_required / cancelled */
    @TableField("status")
    private String status;

    @TableField("execution_id")
    private String executionId;

    @TableField("model_name")
    private String modelName;

    @TableField("error_code")
    private String errorCode;

    @TableField("error_message")
    private String errorMessage;

    @TableField("scope_id")
    private String scopeId;

    @TableField("rubric_hash")
    private String rubricHash;

    @TableField("source_hash")
    private String sourceHash;

    @TableField("score")
    private BigDecimal score;

    @TableField("token_usage")
    private Integer tokenUsage;

    @TableField("result_json")
    private String resultJson;

    @TableField("started_at")
    private LocalDateTime startedAt;

    @TableField("finished_at")
    private LocalDateTime finishedAt;

    @TableField("updated_at")
    private LocalDateTime updatedAt;

    @TableField("created_at")
    private LocalDateTime createdAt;
}

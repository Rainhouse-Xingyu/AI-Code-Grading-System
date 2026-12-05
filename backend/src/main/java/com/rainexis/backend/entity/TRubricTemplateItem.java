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

@Getter
@Setter
@TableName("t_rubric_template_item")
public class TRubricTemplateItem implements Serializable {
    @TableField("target_language")
    private String targetLanguage;
    private static final long serialVersionUID = 1L;

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    @TableField("template_id")
    private Long templateId;

    @TableField("dimension_order")
    private Integer dimensionOrder;

    @TableField("dimension_name")
    private String dimensionName;

    @TableField("point_order")
    private Integer pointOrder;

    @TableField("point_name")
    private String pointName;

    @TableField("point_score")
    private BigDecimal pointScore;

    @TableField("point_ratio")
    private BigDecimal pointRatio;

    @TableField("criteria")
    private String criteria;

    @TableField("scoring_method")
    private String scoringMethod;

    @TableField("score_bands_json")
    private String scoreBandsJson;

    @TableField(exist = false)
    private java.util.List<Long> legacyItemIds;

    @TableField("enabled")
    private Byte enabled;

    @TableField("created_at")
    private LocalDateTime createdAt;
}

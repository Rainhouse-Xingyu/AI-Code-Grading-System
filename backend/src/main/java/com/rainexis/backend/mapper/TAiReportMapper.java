package com.rainexis.backend.mapper;

import com.rainexis.backend.entity.TAiReport;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Select;

public interface TAiReportMapper extends BaseMapper<TAiReport> {
    default TAiReport latestRound(Long submissionId) {
        return selectOne(new LambdaQueryWrapper<TAiReport>()
                .eq(TAiReport::getSubmissionId, submissionId)
                .orderByDesc(TAiReport::getRoundNo, TAiReport::getId)
                .last("limit 1"));
    }

    @Select("""
            SELECT r.submission_id, r.model_name, r.token_usage
            FROM t_ai_report r
            WHERE r.token_usage IS NOT NULL AND NOT EXISTS (
                SELECT 1 FROM t_ai_call_usage u WHERE u.task_id = r.task_id
            )
            ORDER BY r.created_at DESC
            """)
    List<TAiReport> selectLegacyTokenRows();

    @Select("""
            SELECT NULL AS provider, r.model_name, SUM(r.token_usage) AS tokens
            FROM t_ai_report r
            WHERE r.token_usage IS NOT NULL AND NOT EXISTS (
                SELECT 1 FROM t_ai_call_usage u WHERE u.task_id = r.task_id
            )
            GROUP BY r.model_name
            """)
    List<TAiCallUsageMapper.TokenQuotaGroup> selectLegacyQuotaTotals();

}

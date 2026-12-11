package com.rainexis.backend.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.rainexis.backend.entity.TAiCallUsage;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface TAiCallUsageMapper extends BaseMapper<TAiCallUsage> {
    @Select("""
            SELECT provider, model_name, SUM(total_tokens) AS tokens
            FROM t_ai_call_usage WHERE total_tokens IS NOT NULL
            GROUP BY provider, model_name
            """)
    List<TokenQuotaGroup> selectQuotaTotals();

    record TokenQuotaGroup(String provider, String modelName, Long tokens) {}
}

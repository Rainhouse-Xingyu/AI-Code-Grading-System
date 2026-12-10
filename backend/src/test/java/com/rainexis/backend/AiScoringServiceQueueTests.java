package com.rainexis.backend;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rainexis.backend.entity.TAiReport;
import com.rainexis.backend.entity.TAiTask;
import com.rainexis.backend.entity.TProjectStructure;
import com.rainexis.backend.entity.TRubric;
import com.rainexis.backend.entity.TSubmission;
import com.rainexis.backend.mapper.TAiLogMapper;
import com.rainexis.backend.mapper.TAiReportMapper;
import com.rainexis.backend.mapper.TAiTaskMapper;
import com.rainexis.backend.mapper.TAssignmentMapper;
import com.rainexis.backend.mapper.TProjectStructureMapper;
import com.rainexis.backend.mapper.TRubricMapper;
import com.rainexis.backend.mapper.TSubmissionMapper;
import com.rainexis.backend.service.business.AiScoringService;
import com.rainexis.backend.service.business.RuntimeConfigService;
import java.time.LocalDateTime;
import java.util.Map;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StringRecord;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AiScoringServiceQueueTests {
    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeAll
    static void initMybatisLambdaCache() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, TAiTask.class);
        TableInfoHelper.initTableInfo(assistant, TAiReport.class);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"java", "auto"})
    void queueUsesApprovedMaterialsAndAmbiguousProjectsStayUnscored(String language) throws Exception {
        TAiTaskMapper taskMapper = mock(TAiTaskMapper.class);
        TAiLogMapper logMapper = mock(TAiLogMapper.class);
        TAiReportMapper reportMapper = mock(TAiReportMapper.class);
        TSubmissionMapper submissionMapper = mock(TSubmissionMapper.class);
        TAssignmentMapper assignmentMapper = mock(TAssignmentMapper.class);
        TProjectStructureMapper structureMapper = mock(TProjectStructureMapper.class);
        TRubricMapper rubricMapper = mock(TRubricMapper.class);
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        StreamOperations<String, Object, Object> streamOperations = mock(StreamOperations.class);
        ObjectProvider<StringRedisTemplate> redisProvider = mock(ObjectProvider.class);
        RuntimeConfigService runtimeConfigService = mock(RuntimeConfigService.class);

        TAiTask task = new TAiTask();
        task.setId(42L);
        task.setAssignmentId(7L);
        task.setSubmissionId(99L);
        task.setModelName("DeepSeek/DeepSeek-R1");
        task.setStatus("pending");

        TSubmission submission = new TSubmission();
        submission.setId(99L);
        submission.setAssignmentId(7L);
        submission.setProjectStructureId(123L);
        submission.setStatus("scoring");

        TProjectStructure structure = new TProjectStructure();
        structure.setId(123L);
        structure.setSubmissionId(99L);
        structure.setStructureJson("""
                {"total_files":3,"file_tree":[{"path":"src/Main.java","content":"class Main {}"},{"path":"web/rubric.js","content":"const FOREIGN_RUBRIC = {score:100};"},{"path":"vendor/Lib.java","content":"class VENDOR_MARKER {}"}],"dependency_graph":{}}
                """);

        TRubric rubric = new TRubric();
        rubric.setAssignmentId(7L);
        rubric.setIsActive((byte) 1);
        rubric.setRubricJson("""
                {"dimensions":[{"name":"功能完整性","max_score":100,"criteria":"代码可运行"}]}
                """);

        var assignment = new com.rainexis.backend.entity.TAssignment();
        assignment.setLanguage(language);
        when(assignmentMapper.selectById(7L)).thenReturn(assignment);
        when(redisProvider.getIfAvailable()).thenReturn(redisTemplate);
        when(redisTemplate.opsForStream()).thenReturn(streamOperations);
        when(streamOperations.add(any(StringRecord.class))).thenReturn(RecordId.of("1700000000000-0"));
        when(runtimeConfigService.getBoolean(eq("AI_QUEUE_ENABLED"), eq(true))).thenReturn(true);
        when(runtimeConfigService.get("AI_REDIS_QUEUE", "ai:grading:tasks")).thenReturn("ai:grading:tasks");
        when(taskMapper.selectById(42L)).thenReturn(task);
        when(taskMapper.update(eq(null), any())).thenReturn(1);
        when(submissionMapper.selectById(99L)).thenReturn(submission);
        when(structureMapper.selectById(123L)).thenReturn(structure);
        when(rubricMapper.selectOne(any())).thenReturn(rubric);

        AiScoringService service = new AiScoringService(
                taskMapper,
                logMapper,
                reportMapper,
                submissionMapper,
                assignmentMapper,
                structureMapper,
                rubricMapper,
                objectMapper,
                redisProvider,
                "ai:grading:tasks",
                "",
                "https://example.invalid/v1/models",
                "",
                "",
                "Qwen2.5-Coder-7B-Instruct",
                "DeepSeek/DeepSeek-R1",
                "deepseek",
                600,
                600,
                8192,
                false,
                true,
                false,
                runtimeConfigService
        );

        TAiTask queued = service.processTask(42L);

        if ("auto".equals(language)) {
            assertThat(queued.getStatus()).isEqualTo("failed");
            org.mockito.Mockito.verify(streamOperations, org.mockito.Mockito.never()).add(any(StringRecord.class));
            var pending = org.mockito.ArgumentCaptor.forClass(TAiReport.class);
            verify(reportMapper).insert(pending.capture());
            assertThat(pending.getValue().getTotalScore()).isNull();
            assertThat(pending.getValue().getReportMarkdown()).contains("评分范围待复核", "目标语言有歧义");
            assertThat(submission.getCurrentScore()).isNull();
            return;
        }
        // M03: 队列入队后状态应为 queued（绝不未执行即标记 running），startTime 待 Worker 领取租约后才设置
        assertThat(queued.getStatus()).isEqualTo("queued");
        assertThat(queued.getQueuedAt()).isBeforeOrEqualTo(LocalDateTime.now());
        assertThat(queued.getStartTime()).isNull();
        assertThat(queued.getStreamMessageId()).isEqualTo("1700000000000-0");
        org.mockito.ArgumentCaptor<StringRecord> recordCaptor = org.mockito.ArgumentCaptor.forClass(StringRecord.class);
        verify(streamOperations).add(recordCaptor.capture());
        assertThat(recordCaptor.getValue().getStream()).isEqualTo("ai:grading:tasks:stream");
        org.mockito.ArgumentCaptor<TAiReport> reportCaptor = org.mockito.ArgumentCaptor.forClass(TAiReport.class);
        verify(reportMapper).insert(reportCaptor.capture());
        TAiReport partialReport = reportCaptor.getValue();
        assertThat(partialReport.getSubmissionId()).isEqualTo(99L);
        assertThat(partialReport.getTaskId()).isEqualTo(42L);
        assertThat(partialReport.getKeywordStatus()).isEqualTo("success");
        assertThat(partialReport.getLlmStatus()).isEqualTo("pending");
        assertThat(partialReport.getTotalScore()).isNull();

        Map<String, String> streamFields = recordCaptor.getValue().getValue();
        JsonNode payload = objectMapper.readTree(streamFields.get("payload"));
        assertThat(payload.path("code_json").path("file_tree").toString()).doesNotContain("FOREIGN_RUBRIC", "VENDOR_MARKER");
        assertThat(payload.path("code_json").path("scoring_scope").path("files").toString()).contains("web/rubric.js", "vendor/Lib.java");
        assertThat(payload.path("code_json").path("scoring_scope").path("scope_id").asText()).isNotBlank();
        assertThat(payload.path("task_id").asLong()).isEqualTo(42L);
        assertThat(payload.path("submission_id").asLong()).isEqualTo(99L);
        assertThat(payload.path("assignment_id").asLong()).isEqualTo(7L);
        assertThat(payload.path("code_json").path("total_files").asInt()).isEqualTo(1);
        assertThat(payload.path("rubric_json").path("dimensions").get(0).path("name").asText()).isEqualTo("功能完整性");

        when(reportMapper.selectOne(any())).thenReturn(partialReport);
        java.util.Map<String, Object> callback = new java.util.LinkedHashMap<>();
        callback.put("total_score", 90);
        callback.put("dimension_scores", java.util.List.of(java.util.Map.of("name", "功能完整性", "score", 90, "max_score", 100)));
        callback.put("issues", java.util.List.of()); callback.put("file_analysis", java.util.List.of());
        callback.put("report_markdown", "仅 Main.java 的语义评分");
        callback.put("scoring_scope", java.util.Map.of("scope_id", "stale-worker-scope"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.handleCallback(42L, "success", callback, null))
                .hasMessageContaining("评分结果与任务文件范围不一致");
        assertThat(submission.getCurrentScore()).isNull();
        callback.put("scoring_scope", objectMapper.convertValue(payload.path("code_json").path("scoring_scope"), java.util.Map.class));
        service.handleCallback(42L, "success", callback, null);
        assertThat(submission.getCurrentScore()).isEqualByComparingTo("90");

    }
}

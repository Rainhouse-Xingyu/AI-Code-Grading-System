package com.rainexis.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rainexis.backend.entity.*;
import com.rainexis.backend.mapper.*;
import com.rainexis.backend.security.JwtService;
import com.rainexis.backend.service.business.AiScoringService;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(useMainMethod = SpringBootTest.UseMainMethod.ALWAYS, properties = {
        "spring.datasource.url=jdbc:h2:mem:class_release;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "app.ai.dispatcher-enabled=false", "APP_ENV_FILE=${java.io.tmpdir}/class-release-empty.env"
})
class ClassReleaseAndRubricTests {
    @Autowired WebApplicationContext context;
    @Autowired ObjectMapper json;
    @Autowired TUserMapper users;
    @Autowired TAssignmentMapper assignments;
    @Autowired TRubricTemplateItemMapper items;
    @Autowired TSubmissionMapper submissions;
    @Autowired TProjectStructureMapper structures;
    @Autowired TAiTaskMapper tasks;
    @Autowired TAiReportMapper reports;
    @Autowired AiScoringService scoring;
    @Autowired JwtService jwt;
    MockMvc mvc;
    String admin, teacherA, teacherB, studentA, studentB;
    String classA, classB;

    @BeforeEach void setup() {
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
        String suffix = UUID.randomUUID().toString().substring(0, 7);
        classA = "班A-" + suffix;
        classB = "班B-" + suffix;
        admin = token("admin", "", "");
        teacherA = token("teacher", "", classA);
        teacherB = token("teacher", "", classB);
        studentA = token("student", classA, "");
        studentB = token("student", classB, "");
    }

    String token(String role, String className, String teachingClass) {
        TUser user = new TUser();
        user.setUsername(UUID.randomUUID().toString()); user.setPassword("unused"); user.setRole(role);
        user.setClassName(className); user.setTeachingClass(teachingClass); user.setTokenVersion(0);
        users.insert(user);
        return "Bearer " + jwt.createToken(user);
    }

    JsonNode postJson(String path, String token, Object payload) throws Exception {
        var response = mvc.perform(post(path).header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(payload))).andReturn().getResponse();
        assertThat(response.getStatus()).withFailMessage(response.getContentAsString()).isEqualTo(200);
        return json.readTree(response.getContentAsString()).path("data");
    }

    Map<String, Object> masterPayload(boolean published) throws Exception {
        JsonNode template = postJson("/api/v1/rubric-templates", admin, Map.of("templateName", "管理员兼任教师", "items", List.of(
                Map.of("dimensionName", "知识点", "pointName", "变量", "pointScore", 100))));
        return new LinkedHashMap<>(Map.of("title", UUID.randomUUID().toString(), "classNames", List.of(classA, classB),
                "published", published, "teacherReleaseRequired", true, "rubricTemplateId", template.path("id").asLong(),
                "selectedRubricItemIds", List.of(template.path("items").get(0).path("id").asLong())));
    }

    @Test void languageBindingsAndScopeSurviveTemplateSnapshotAndClassRelease() throws Exception {
        JsonNode template = postJson("/api/v1/rubric-templates", admin, Map.of(
                "templateName", "多语言范围", "targetLanguage", "java", "items", List.of(
                Map.of("dimensionName", "知识点", "pointName", "方法", "pointScore", 50),
                Map.of("dimensionName", "知识点", "pointName", "方法", "pointScore", 50, "targetLanguage", "javascript"))));
        assertThat(template.path("targetLanguage").asText()).isEqualTo("java");
        List<Long> selected = new ArrayList<>(); template.path("items").forEach(item -> selected.add(item.path("id").asLong()));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("title", "Java 与 JS 联合评分"); payload.put("language", "mixed");
        payload.put("targetLanguages", List.of("java", "javascript")); payload.put("excludedPaths", List.of("external/**"));
        payload.put("starterPaths", List.of("src/starter/**")); payload.put("teacherReleaseRequired", true);
        payload.put("published", true); payload.put("rubricTemplateId", template.path("id").asLong()); payload.put("selectedRubricItemIds", selected);
        JsonNode master = postJson("/api/v1/assignments", admin, payload);
        JsonNode rubric = json.readTree(master.path("normalizedRubricJson").asText());
        assertThat(rubric.path("dimensions")).hasSize(2);
        assertThat(rubric.path("dimensions").get(0).path("target_language").asText()).isEqualTo("java");
        assertThat(rubric.path("dimensions").get(1).path("target_language").asText()).isEqualTo("javascript");
        assertThat(rubric.path("dimensions").get(0).path("name").asText()).isNotEqualTo(rubric.path("dimensions").get(1).path("name").asText());
        JsonNode child = postJson("/api/v1/assignments/" + master.path("id").asLong() + "/class-release", teacherA,
                Map.of("className", classA, "endTime", LocalDateTime.now().plusDays(1).toString()));
        assertThat(child.path("scoringScopeJson").asText()).isEqualTo(master.path("scoringScopeJson").asText());
        assertThat(child.path("normalizedRubricJson").asText()).isEqualTo(master.path("normalizedRubricJson").asText());
        JsonNode scope = json.readTree(child.path("scoringScopeJson").asText());
        assertThat(scope.path("starter_paths").get(0).asText()).isEqualTo("src/starter/**");
        assertThat(scope.path("target_languages")).hasSize(2);
    }

    @Test void beijingStartTimeIsHiddenInUtcAndVisibleWithApplicationTimeZone() throws Exception {
        // 即使 JVM 以 UTC 启动，生产入口也必须在 Spring 启动前统一业务时区。
        assertThat(ZoneId.systemDefault()).isEqualTo(ZoneId.of(BackendApplication.APP_TIME_ZONE));
        TimeZone original = TimeZone.getDefault();
        LocalDateTime beijingNow = LocalDateTime.now(ZoneId.of("Asia/Shanghai"));
        try {
            // 复现客户数据：前端提交北京时间，旧后端却使用 UTC 的 LocalDateTime.now()。
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
            long masterId = postJson("/api/v1/assignments", admin, masterPayload(true)).path("id").asLong();
            long childId = postJson("/api/v1/assignments/" + masterId + "/class-release", teacherA, Map.of(
                    "className", classA, "startTime", beijingNow.minusMinutes(1).toString(),
                    "endTime", beijingNow.plusDays(2).toString())).path("id").asLong();
            mvc.perform(get("/api/v1/assignments").header("Authorization", teacherA))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[?(@.id == " + childId + ")].status").value("published"));
            mvc.perform(get("/api/v1/assignments").header("Authorization", studentA))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[?(@.id == " + childId + ")]").isEmpty());

            TimeZone.setDefault(TimeZone.getTimeZone(BackendApplication.APP_TIME_ZONE));
            mvc.perform(get("/api/v1/assignments").header("Authorization", studentA))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[?(@.id == " + childId + ")].className").value(classA))
                    .andExpect(jsonPath("$.data[?(@.id == " + masterId + ")]").isEmpty());
            mvc.perform(get("/api/v1/assignments").header("Authorization", studentB))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[?(@.id == " + childId + ")]").isEmpty());
        } finally {
            TimeZone.setDefault(original);
        }
    }

    @Test void adminCanPublishSelectedOwnClassesAtomicallyWithTheMaster() throws Exception {
        String classC = classA + "C";
        admin = token("admin", "", classA + "、" + classC);
        mvc.perform(get("/api/v1/assignments/my-classes").header("Authorization", admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0]").value(classA)).andExpect(jsonPath("$.data[1]").value(classC));
        mvc.perform(get("/api/v1/assignments/my-classes").header("Authorization", studentA)).andExpect(status().isForbidden());
        var payload = masterPayload(true);
        payload.put("classNames", List.of(classA, classB, classC));
        payload.put("ownClassRelease", Map.of("classNames", List.of(classA, classC), "endTime", LocalDateTime.now().plusDays(4).toString()));
        JsonNode master = postJson("/api/v1/assignments", admin, payload);
        long id = master.path("id").asLong();
        var children = assignments.selectList(new LambdaQueryWrapper<TAssignment>().eq(TAssignment::getParentAssignmentId, id));
        assertThat(children).hasSize(2);
        assertThat(children).allSatisfy(child -> {
            assertThat(child.getTeacherId()).isEqualTo(master.path("teacherId").asLong());
            assertThat(child.getNormalizedRubricJson()).isEqualTo(master.path("normalizedRubricJson").asText());
            assertThat(child.getTeacherReleaseRequired()).isFalse();
        });
        mvc.perform(get("/api/v1/assignments").header("Authorization", studentA)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.parentAssignmentId == " + id + ")].className").value(classA))
                .andExpect(jsonPath("$.data[?(@.id == " + id + ")]").isEmpty());
        mvc.perform(get("/api/v1/assignments").header("Authorization", studentB)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.parentAssignmentId == " + id + ")]").isEmpty());
        mvc.perform(get("/api/v1/assignments/" + id + "/class-releases").header("Authorization", admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.className == '" + classB + "')].status").value("pending"));
        mvc.perform(post("/api/v1/assignments/" + id + "/class-release").header("Authorization", admin)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of("className", classA, "endTime", LocalDateTime.now().plusDays(5).toString()))))
                .andExpect(status().isConflict());
    }

    @Test void teacherCanPublishToMultipleOwnClassesInOneRequest() throws Exception {
        String classC = classA + "C";
        String classD = classA + "D";
        String teacher = token("teacher", "", String.join("、", classA, classC, classD));
        JsonNode master = postJson("/api/v1/assignments", admin, masterPayload(true));
        long id = master.path("id").asLong();
        String path = "/api/v1/assignments/" + id + "/class-releases";
        String start = LocalDateTime.now().plusDays(1).withNano(0).toString();
        String end = LocalDateTime.now().plusDays(3).withNano(0).toString();
        var childrenOfMaster = new LambdaQueryWrapper<TAssignment>().eq(TAssignment::getParentAssignmentId, id);

        mvc.perform(post(path).header("Authorization", teacher).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("classNames", List.of(classA, classB), "endTime", end))))
                .andExpect(status().isForbidden());
        assertThat(assignments.selectCount(childrenOfMaster)).isZero();

        JsonNode released = postJson(path, teacher, Map.of("classNames", List.of(classA, classC), "startTime", start, "endTime", end));
        assertThat(released).hasSize(2);
        assertThat(released.get(0).path("id").asLong()).isNotEqualTo(released.get(1).path("id").asLong());
        assertThat(assignments.selectList(childrenOfMaster))
                .allSatisfy(child -> {
                    assertThat(child.getStartTime()).isEqualTo(LocalDateTime.parse(start));
                    assertThat(child.getEndTime()).isEqualTo(LocalDateTime.parse(end));
                    assertThat(child.getNormalizedRubricJson()).isEqualTo(master.path("normalizedRubricJson").asText());
                })
                .extracting(TAssignment::getClassName).containsExactlyInAnyOrder(classA, classC);

        mvc.perform(post(path).header("Authorization", teacher).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("classNames", List.of(classD, classA), "endTime", end))))
                .andExpect(status().isConflict());
        assertThat(assignments.selectCount(childrenOfMaster)).isEqualTo(2);
        mvc.perform(get("/api/v1/assignments").header("Authorization", teacher)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.id == " + id + ")].releasableClassNames[0]").value(classD));
    }

    @Test void invalidOwnReleaseRollsBackMasterAndNeverPublishesOtherTeachersClasses() throws Exception {
        admin = token("admin", "", classA);
        for (var own : List.of(
                Map.of("classNames", List.of(classA, classB), "endTime", LocalDateTime.now().plusDays(2).toString()),
                Map.of("classNames", List.of(classA), "endTime", LocalDateTime.now().minusDays(1).toString()),
                Map.of("classNames", List.of(classA), "startTime", LocalDateTime.now().plusDays(3).toString(), "endTime", LocalDateTime.now().plusDays(2).toString()))) {
            var payload = masterPayload(true);
            payload.put("ownClassRelease", own);
            long before = assignments.selectCount(null);
            mvc.perform(post("/api/v1/assignments").header("Authorization", admin).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(payload)))
                    .andExpect(status().is(own.get("classNames").equals(List.of(classA, classB)) ? 403 : 400));
            assertThat(assignments.selectCount(null)).isEqualTo(before);
        }
        var payload = masterPayload(true);
        JsonNode master = postJson("/api/v1/assignments", admin, payload); // 未勾选不会自动发布
        long id = master.path("id").asLong();
        assertThat(assignments.selectCount(new LambdaQueryWrapper<TAssignment>().eq(TAssignment::getParentAssignmentId, id))).isZero();
        mvc.perform(get("/api/v1/assignments").header("Authorization", admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.id == " + id + ")].releasableClassNames[0]").value(classA));
        mvc.perform(post("/api/v1/assignments/" + id + "/class-release").header("Authorization", admin)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of("className", classB, "endTime", LocalDateTime.now().plusDays(5).toString()))))
                .andExpect(status().isForbidden());
        postJson("/api/v1/assignments/" + id + "/class-release", admin, Map.of("className", classA, "endTime", LocalDateTime.now().plusDays(2).toString()));
    }

    @Test void savingDraftDoesNotReleaseButPublishingDraftDoesAndInvalidReleaseRollsBack() throws Exception {
        admin = token("admin", "", classA);
        var payload = masterPayload(false);
        var own = Map.of("classNames", List.of(classA), "startTime", LocalDateTime.now().plusDays(1).toString(), "endTime", LocalDateTime.now().plusDays(3).toString());
        payload.put("ownClassRelease", own);
        long id = postJson("/api/v1/assignments", admin, payload).path("id").asLong();
        assertThat(assignments.selectCount(new LambdaQueryWrapper<TAssignment>().eq(TAssignment::getParentAssignmentId, id))).isZero();
        payload.put("published", true);
        payload.put("ownClassRelease", Map.of("classNames", List.of(classB), "endTime", LocalDateTime.now().plusDays(3).toString()));
        mvc.perform(put("/api/v1/assignments/" + id).header("Authorization", admin).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(payload)))
                .andExpect(status().isForbidden());
        assertThat(assignments.selectById(id).getStatus()).isEqualTo("draft");
        payload.put("ownClassRelease", own);
        mvc.perform(put("/api/v1/assignments/" + id).header("Authorization", admin).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(payload)))
                .andExpect(status().isOk());
        assertThat(assignments.selectCount(new LambdaQueryWrapper<TAssignment>().eq(TAssignment::getParentAssignmentId, id))).isEqualTo(1);
        mvc.perform(get("/api/v1/assignments").header("Authorization", studentA)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.parentAssignmentId == " + id + ")]").isEmpty());
    }

    @Test void patchPublishSupportsOwnClassesAndLegacyEmptyBody() throws Exception {
        admin = token("admin", "", classA);
        long id = postJson("/api/v1/assignments", admin, masterPayload(false)).path("id").asLong();
        var own = Map.of("classNames", List.of(classA), "endTime", LocalDateTime.now().plusDays(2).toString());
        mvc.perform(patch("/api/v1/assignments/" + id + "/publish").header("Authorization", admin).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(own)))
                .andExpect(status().isOk());
        assertThat(assignments.selectCount(new LambdaQueryWrapper<TAssignment>().eq(TAssignment::getParentAssignmentId, id))).isEqualTo(1);
        mvc.perform(patch("/api/v1/assignments/" + id + "/publish").header("Authorization", admin).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(own)))
                .andExpect(status().isConflict());
        long legacy = postJson("/api/v1/assignments", admin, masterPayload(false)).path("id").asLong();
        mvc.perform(patch("/api/v1/assignments/" + legacy + "/publish").header("Authorization", admin)).andExpect(status().isOk());
        assertThat(assignments.selectCount(new LambdaQueryWrapper<TAssignment>().eq(TAssignment::getParentAssignmentId, legacy))).isZero();
    }

    @Test void totalTaskNeedsIndependentTeacherReleasesAndEnforcesOwnershipAndSchedule() throws Exception {
        JsonNode template = postJson("/api/v1/rubric-templates", admin, Map.of("templateName", "统一标准", "items", List.of(
                Map.of("dimensionName", "知识点", "pointName", "变量", "pointScore", 60),
                Map.of("dimensionName", "AI过程性应用", "pointName", "AI过程性应用", "pointScore", 20),
                Map.of("dimensionName", "新技术应用", "pointName", "新技术应用", "pointScore", 10),
                Map.of("dimensionName", "系统交互性", "pointName", "系统交互性", "pointScore", 10))));
        List<Long> ids = new ArrayList<>(); template.path("items").forEach(item -> ids.add(item.path("id").asLong()));
        JsonNode master = postJson("/api/v1/assignments", admin, Map.of("title", "统一任务", "classNames", List.of(classA, classB),
                "published", true, "teacherReleaseRequired", true, "rubricTemplateId", template.path("id").asLong(), "selectedRubricItemIds", ids));
        long masterId = master.path("id").asLong();
        mvc.perform(get("/api/v1/assignments").header("Authorization", studentA)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.id == " + masterId + ")]").isEmpty());
        mvc.perform(get("/api/v1/assignments").header("Authorization", teacherA)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.id == " + masterId + ")].releasableClassNames[0]").value(classA));

        Map<String, Object> schedule = Map.of("className", classA, "startTime", LocalDateTime.now().plusDays(1).toString(), "endTime", LocalDateTime.now().plusDays(3).toString());
        mvc.perform(post("/api/v1/assignments/" + masterId + "/class-release").header("Authorization", teacherB)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(schedule))).andExpect(status().isForbidden());
        JsonNode child = postJson("/api/v1/assignments/" + masterId + "/class-release", teacherA, schedule);
        long childId = child.path("id").asLong();
        assertThat(child.path("normalizedRubricJson").asText()).isEqualTo(master.path("normalizedRubricJson").asText());
        mvc.perform(post("/api/v1/assignments/" + masterId + "/class-release").header("Authorization", teacherA)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(schedule))).andExpect(status().isConflict());
        mvc.perform(get("/api/v1/assignments/" + childId + "/stats").header("Authorization", teacherB)).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/assignments").header("Authorization", studentA)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.id == " + childId + ")]").isEmpty());
        mvc.perform(multipart("/api/v1/submissions").file(new org.springframework.mock.web.MockMultipartFile("file", "fixture.zip", "application/zip", new byte[]{1}))
                .param("assignmentId", String.valueOf(childId)).header("Authorization", studentA)).andExpect(status().isConflict());
        mvc.perform(put("/api/v1/assignments/" + childId + "/class-schedule").header("Authorization", teacherB)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(schedule))).andExpect(status().isForbidden());
        mvc.perform(put("/api/v1/assignments/" + childId + "/class-schedule").header("Authorization", teacherA)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of("className", classA, "startTime", LocalDateTime.now().minusMinutes(1).toString(), "endTime", LocalDateTime.now().plusDays(2).toString())))).andExpect(status().isOk());
        mvc.perform(get("/api/v1/assignments").header("Authorization", studentA)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.id == " + childId + ")].parentAssignmentId").value((int) masterId));
        mvc.perform(get("/api/v1/assignments").header("Authorization", studentB)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.id == " + childId + ")]").isEmpty());
        postJson("/api/v1/assignments/" + masterId + "/class-release", teacherB, Map.of("className", classB, "endTime", LocalDateTime.now().plusDays(6).toString()));
        mvc.perform(get("/api/v1/assignments/" + masterId + "/class-releases").header("Authorization", admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.className == '" + classA + "')].status").value("published"))
                .andExpect(jsonPath("$.data[?(@.className == '" + classB + "')].status").value("published"));
        mvc.perform(delete("/api/v1/assignments/" + masterId).header("Authorization", admin)).andExpect(status().isConflict());
        String noClasses = token("teacher", "", "");
        mvc.perform(get("/api/v1/users/students").header("Authorization", noClasses)).andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(0));
    }

    @Test void childOnlyAllowsOwnClassScheduleChangesAndKeepsInheritedContentAndOtherClassesUntouched() throws Exception {
        var payload = masterPayload(true);
        payload.put("description", "统一作业要求");
        payload.put("language", "java");
        long masterId = postJson("/api/v1/assignments", admin, payload).path("id").asLong();
        var release = new LinkedHashMap<String, Object>();
        release.put("className", classA);
        release.put("endTime", LocalDateTime.now().plusDays(3).withNano(0).toString());
        // 附带自定义要求和评分字段也不能覆盖总任务快照。
        release.put("description", "擅自更改题目");
        release.put("normalizedRubricJson", "{}");
        long childId = postJson("/api/v1/assignments/" + masterId + "/class-release", teacherA, release).path("id").asLong();
        long otherId = postJson("/api/v1/assignments/" + masterId + "/class-release", teacherB,
                Map.of("className", classB, "endTime", LocalDateTime.now().plusDays(5).withNano(0).toString())).path("id").asLong();
        TAssignment masterBefore = assignments.selectById(masterId);
        TAssignment childBefore = assignments.selectById(childId);
        TAssignment otherBefore = assignments.selectById(otherId);
        assertThat(childBefore.getDescription()).isEqualTo(masterBefore.getDescription());
        assertThat(childBefore.getNormalizedRubricJson()).isEqualTo(masterBefore.getNormalizedRubricJson());

        for (String actor : List.of(teacherA, admin)) {
            mvc.perform(put("/api/v1/assignments/" + childId).header("Authorization", actor)
                    .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of("title", "更改子作业", "description", "另一套要求", "published", true))))
                    .andExpect(status().isForbidden());
        }
        LocalDateTime start = LocalDateTime.now().plusDays(1).withNano(0);
        LocalDateTime end = start.plusDays(7);
        var schedule = new LinkedHashMap<String, Object>();
        schedule.put("startTime", start.toString()); schedule.put("endTime", end.toString());
        schedule.put("className", classB); schedule.put("title", "篡改标题");
        schedule.put("description", "篡改要求"); schedule.put("normalizedRubricJson", "{}");
        schedule.put("parentAssignmentId", otherId); schedule.put("latePolicy", "allow_mark");
        for (String actor : List.of(teacherB, admin, studentA)) {
            mvc.perform(put("/api/v1/assignments/" + childId + "/class-schedule").header("Authorization", actor)
                    .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(schedule))).andExpect(status().isForbidden());
        }
        mvc.perform(put("/api/v1/assignments/" + childId + "/class-schedule").header("Authorization", teacherA)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(schedule))).andExpect(status().isOk());
        TAssignment changed = assignments.selectById(childId);
        assertThat(changed.getStartTime()).isEqualTo(start);
        assertThat(changed.getEndTime()).isEqualTo(end);
        assertThat(changed).usingRecursiveComparison().ignoringFields("startTime", "endTime").isEqualTo(childBefore);
        assertThat(assignments.selectById(masterId)).usingRecursiveComparison().isEqualTo(masterBefore);
        assertThat(assignments.selectById(otherId)).usingRecursiveComparison().isEqualTo(otherBefore);

        // 管理员兼任本班老师时也可以调整时间，并可清除预约时间，改为立即开放。
        String ownAdmin = token("admin", "", classA);
        mvc.perform(put("/api/v1/assignments/" + childId + "/class-schedule").header("Authorization", ownAdmin)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of("endTime", end.toString())))).andExpect(status().isOk());
        assertThat(assignments.selectById(childId).getStartTime()).isNull();
    }

    @Test void masterIsVisibleToAllTeachersRegardlessOfAdminClassesAndDetailsAreReadOnly() throws Exception {
        admin = token("admin", "", classA);
        var payload = masterPayload(true);
        payload.put("classNames", List.of(classA)); // 管理员只选了自己班级，也不能隐藏对其他老师的总任务。
        payload.put("description", "完整作业要求\n源码与 AI 交互 JSON 一起提交");
        payload.put("ownClassRelease", Map.of("classNames", List.of(classA), "endTime", LocalDateTime.now().plusDays(2).toString()));
        JsonNode master = postJson("/api/v1/assignments", admin, payload);
        long id = master.path("id").asLong();
        mvc.perform(get("/api/v1/assignments").header("Authorization", teacherB)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.id == " + id + ")].releasableClassNames[0]").value(classB))
                .andExpect(jsonPath("$.data[?(@.parentAssignmentId == " + id + ")]").isEmpty());
        mvc.perform(get("/api/v1/assignments/" + id).header("Authorization", teacherB)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.description").value(payload.get("description")))
                .andExpect(jsonPath("$.data.normalizedRubricJson").value(master.path("normalizedRubricJson").asText()));
        mvc.perform(put("/api/v1/assignments/" + id).header("Authorization", teacherB).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(payload)))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/assignments/" + id + "/class-releases").header("Authorization", teacherB)).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/assignments/" + id + "/my-class-releases").header("Authorization", teacherB)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1)).andExpect(jsonPath("$.data[0].className").value(classB))
                .andExpect(jsonPath("$.data[0].status").value("pending"));
        mvc.perform(get("/api/v1/assignments/" + id + "/class-releases").header("Authorization", admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.className == '" + classB + "')].status").value("pending"));
        mvc.perform(get("/api/v1/assignments").header("Authorization", studentB)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.id == " + id + ")]").isEmpty());
        JsonNode child = postJson("/api/v1/assignments/" + id + "/class-release", teacherB,
                Map.of("className", classB, "endTime", LocalDateTime.now().plusDays(3).toString()));
        assertThat(child.path("normalizedRubricJson").asText()).isEqualTo(master.path("normalizedRubricJson").asText());
        mvc.perform(get("/api/v1/assignments").header("Authorization", studentB)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.id == " + child.path("id").asLong() + ")].className").value(classB));
    }

    @Test void globalMasterCanOmitTargetClassesAndUnassignedTeacherCanOnlyReadPublishedDetails() throws Exception {
        String noClasses = token("teacher", "", "");
        var payload = masterPayload(false);
        payload.put("classNames", List.of());
        long id = postJson("/api/v1/assignments", admin, payload).path("id").asLong();
        mvc.perform(get("/api/v1/assignments/" + id).header("Authorization", noClasses)).andExpect(status().isForbidden());
        mvc.perform(patch("/api/v1/assignments/" + id + "/publish").header("Authorization", admin)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/assignments/" + id).header("Authorization", noClasses)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/assignments/" + id).header("Authorization", studentA)).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/assignments/" + id + "/my-class-releases").header("Authorization", noClasses)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(0));
        mvc.perform(post("/api/v1/assignments/" + id + "/class-release").header("Authorization", noClasses)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of("className", classA, "endTime", LocalDateTime.now().plusDays(1).toString()))))
                .andExpect(status().isForbidden());
        admin = token("admin", "", classA);
        postJson("/api/v1/assignments/" + id + "/class-release", admin, Map.of("className", classA, "endTime", LocalDateTime.now().plusDays(2).toString()));
        // 无班级的直接发布旧流程仍然不可用。
        payload.put("teacherReleaseRequired", false);
        payload.put("published", true);
        mvc.perform(post("/api/v1/assignments").header("Authorization", admin).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(payload)))
                .andExpect(status().isBadRequest());
    }

    @Test void adminReleasedClassRemainsManageableByItsAssignedTeacherAcrossTheWorkflow() throws Exception {
        admin = token("admin", "", classA);
        var payload = masterPayload(true);
        payload.put("ownClassRelease", Map.of("classNames", List.of(classA), "endTime", LocalDateTime.now().plusDays(3).toString()));
        long masterId = postJson("/api/v1/assignments", admin, payload).path("id").asLong();
        TAssignment child = assignments.selectOne(new LambdaQueryWrapper<TAssignment>().eq(TAssignment::getParentAssignmentId, masterId));
        long childId = child.getId();
        long publisherId = child.getTeacherId();
        long teacherId = jwt.parse(teacherA.substring(7)).id();
        assertThat(publisherId).isNotEqualTo(teacherId);
        TSubmission submission = new TSubmission();
        submission.setAssignmentId(childId); submission.setStudentId(jwt.parse(studentA.substring(7)).id());
        submission.setFileUrl("class-permission-fixture.zip"); submission.setFileName("fixture.zip");
        submission.setStatus("parsed"); submission.setCurrent(true); submission.setSubmissionVersion(1); submission.setUploadTime(LocalDateTime.now());
        submissions.insert(submission);
        long submissionId = submission.getId();

        String switchPath = "/api/v1/assignments/" + childId + "/enable-ai-process";
        mvc.perform(patch(switchPath)).andExpect(status().isUnauthorized());
        mvc.perform(patch(switchPath).header("Authorization", teacherA)).andExpect(status().isForbidden());
        for (String other : List.of(studentA, teacherB)) {
            mvc.perform(patch(switchPath).header("Authorization", other)
                    .header("X-CSRF-Token", jwt.parse(other.substring(7)).csrfToken())).andExpect(status().isForbidden());
        }
        mvc.perform(patch(switchPath).header("Authorization", teacherA)
                .header("X-CSRF-Token", jwt.parse(teacherA.substring(7)).csrfToken())).andExpect(status().isOk());

        mvc.perform(get("/api/v1/assignments").header("Authorization", teacherA)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.id == " + childId + ")].teacherId").value((int) publisherId));
        mvc.perform(get("/api/v1/submissions").param("assignment_id", String.valueOf(childId)).header("Authorization", teacherA)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value((int) submissionId));
        mvc.perform(get("/api/v1/assignments/" + childId + "/stats").header("Authorization", teacherA)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.submitted").value(1));
        mvc.perform(get("/api/v1/assignments").header("Authorization", teacherB)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.id == " + childId + ")]").isEmpty());
        mvc.perform(get("/api/v1/submissions").param("assignment_id", String.valueOf(childId)).header("Authorization", teacherB)).andExpect(status().isForbidden());

        var batch = Map.of("assignmentId", childId, "submissionIds", List.of(submissionId));
        // 本班老师已通过评分权限校验，只有没有 ZIP 预处理的合成测试提交会被业务校验拒绝。
        mvc.perform(post("/api/v1/ai-tasks/batch-score").header("Authorization", teacherA).header("X-CSRF-Token", jwt.parse(teacherA.substring(7)).csrfToken())
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(batch))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("提交尚未完成 ZIP 预处理"));
        mvc.perform(post("/api/v1/ai-tasks/batch-score").header("Authorization", teacherB).header("X-CSRF-Token", jwt.parse(teacherB.substring(7)).csrfToken())
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(batch))).andExpect(status().isForbidden());

        postJson("/api/v1/ai-reports/" + submissionId + "/manual", teacherA, Map.of("totalScore", 80, "dimensionScores", List.of(Map.of("name", "知识点 - 变量", "score", 80, "max_score", 100))));
        mvc.perform(get("/api/v1/ai-reports/" + submissionId).header("Authorization", teacherA)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/ai-reports/" + submissionId).header("Authorization", teacherB)).andExpect(status().isForbidden());
        for (String other : List.of(studentA, teacherB)) {
            mvc.perform(get("/api/v1/ai-reports/" + submissionId).param("latestRound", "true")
                    .header("Authorization", other)).andExpect(status().isForbidden());
            mvc.perform(get("/api/v1/ai-reports/" + submissionId + "/history")
                    .header("Authorization", other)).andExpect(status().isForbidden());
        }
        mvc.perform(get("/api/v1/ai-reports/my/" + submissionId).header("Authorization", studentA))
                .andExpect(status().isNotFound());
        mvc.perform(put("/api/v1/teacher-reviews/" + submissionId).header("Authorization", teacherA).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("finalScore", 81, "finalComment", "本班任课老师复核")))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.teacherId").value((int) teacherId));
        mvc.perform(put("/api/v1/teacher-reviews/" + submissionId).header("Authorization", teacherB).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("finalScore", 0)))).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/grade-publish/push").header("Authorization", teacherB).header("X-CSRF-Token", jwt.parse(teacherB.substring(7)).csrfToken())
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of("submissionIds", List.of(submissionId))))).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/grade-publish/push").header("Authorization", teacherA).header("X-CSRF-Token", jwt.parse(teacherA.substring(7)).csrfToken())
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of("submissionIds", List.of(submissionId))))).andExpect(status().isOk());
        mvc.perform(get("/api/v1/grade-publish/my-grade/" + childId).header("Authorization", studentA)).andExpect(status().isOk());

        var schedule = Map.of("endTime", LocalDateTime.now().plusDays(4).toString());
        mvc.perform(put("/api/v1/assignments/" + childId + "/class-schedule").header("Authorization", teacherA).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(schedule)))
                .andExpect(status().isOk());
        mvc.perform(put("/api/v1/assignments/" + childId + "/class-schedule").header("Authorization", teacherB).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(schedule)))
                .andExpect(status().isForbidden());
        assertThat(assignments.selectById(childId).getTeacherId()).isEqualTo(publisherId);
        mvc.perform(get("/api/v1/assignments/" + masterId + "/class-releases").header("Authorization", teacherA)).andExpect(status().isForbidden());
    }

    @Test void sameClassColleagueCanManageButOriginalPublisherLosesAccessAfterReassignment() throws Exception {
        long masterId = postJson("/api/v1/assignments", admin, masterPayload(true)).path("id").asLong();
        long childId = postJson("/api/v1/assignments/" + masterId + "/class-release", teacherA,
                Map.of("className", classA, "endTime", LocalDateTime.now().plusDays(2).toString())).path("id").asLong();
        String colleague = token("teacher", "", classA);
        mvc.perform(get("/api/v1/assignments/" + childId).header("Authorization", colleague)).andExpect(status().isOk());
        TUser original = users.selectById(jwt.parse(teacherA.substring(7)).id());
        original.setTeachingClass(classB); users.updateById(original);
        mvc.perform(get("/api/v1/assignments/" + childId).header("Authorization", teacherA)).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/assignments").header("Authorization", teacherA)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.id == " + childId + ")]").isEmpty());
        mvc.perform(get("/api/v1/assignments/" + childId).header("Authorization", colleague)).andExpect(status().isOk());
    }

    @Test void legacyBandsAreGroupedWithoutRewritingStoredRowsOrAddingScores() throws Exception {
        JsonNode template = postJson("/api/v1/rubric-templates", admin, Map.of("templateName", "旧模板", "items", List.of(
                Map.of("dimensionName", "知识点运用", "pointName", "变量", "pointScore", 60))));
        long templateId = template.path("id").asLong();
        for (int i = 0; i < 5; i++) {
            TRubricTemplateItem item = new TRubricTemplateItem();
            item.setTemplateId(templateId); item.setDimensionName("AI过程性应用"); item.setDimensionOrder(2 + i);
            item.setPointName("AI过程性应用" + (i + 1)); item.setPointOrder(1); item.setPointScore(BigDecimal.valueOf(20));
            item.setEnabled((byte) 1); item.setCriteria("评分档位：\n- " + (i * 4) + "~" + (i * 4 + 4) + "分：阶段" + i);
            items.insert(item);
        }
        JsonNode response = json.readTree(mvc.perform(get("/api/v1/rubric-templates/" + templateId + "/items").header("Authorization", admin))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("data");
        assertThat(response.size()).isEqualTo(2);
        assertThat(response.get(1).path("pointScore").decimalValue()).isEqualByComparingTo("20");
        assertThat(response.get(1).path("scoringMethod").asText()).isEqualTo("ai_only");
        assertThat(json.readTree(response.get(1).path("scoreBandsJson").asText()).size()).isEqualTo(5);
        assertThat(items.selectCount(new LambdaQueryWrapper<TRubricTemplateItem>().eq(TRubricTemplateItem::getTemplateId, templateId))).isEqualTo(6);
    }

    @Test void semanticScoringIgnoresLegacyKeywordGradesAndKeepsAiReasons() throws Exception {
        List<Map<String, Object>> dimensions = List.of(
                Map.of("name", "知识点", "max_score", 60, "scoring_method", "ai_rule_average"),
                Map.of("name", "新技术", "max_score", 10, "scoring_method", "ai_only"),
                Map.of("name", "AI过程性应用", "max_score", 20, "scoring_method", "ai_only"),
                Map.of("name", "系统交互性", "max_score", 10, "scoring_method", "manual"));
        TAssignment assignment = new TAssignment(); assignment.setTitle("混合评分"); assignment.setTeacherId(1L);
        assignment.setNormalizedRubricJson(json.writeValueAsString(Map.of("dimensions", dimensions))); assignments.insert(assignment);
        TSubmission submission = new TSubmission(); submission.setAssignmentId(assignment.getId()); submission.setStudentId(1L); submission.setFileUrl("fixture.zip"); submissions.insert(submission);
        TProjectStructure structure = new TProjectStructure(); structure.setSubmissionId(submission.getId()); structure.setStructureJson("{\"ai_process\":{\"submitted\":true,\"valid_json_files\":1}}"); structures.insert(structure);
        submission.setProjectStructureId(structure.getId()); submissions.updateById(submission);
        TAiTask task = new TAiTask(); task.setAssignmentId(assignment.getId()); task.setSubmissionId(submission.getId()); task.setStatus("running"); tasks.insert(task);
        TAiReport pending = new TAiReport(); pending.setTaskId(task.getId()); pending.setSubmissionId(submission.getId());
        pending.setLlmStatus("pending"); pending.setKeywordStatus("success"); pending.setAiProcessStatus("pending");
        pending.setKeywordResultJson(json.writeValueAsString(result(List.of(Map.of("name", "知识点", "score", 40, "max_score", 60))))); reports.insert(pending);
        Map<String, Object> callback = new LinkedHashMap<>(result(List.of()));
        callback.put("source_llm_result", result(List.of(Map.of("name", "知识点", "score", 50, "max_score", 60, "comment", "Main.java 第3行：变量使用正确，边界处理扣10分。"), Map.of("name", "新技术", "score", 8, "max_score", 10))));
        callback.put("stage_statuses", Map.of("ai_process", "success"));
        callback.put("ai_process_result", result(List.of(Map.of("name", "AI过程性应用", "score", 16, "max_score", 20, "comment", "记录了对建议的核验"))));
        TAiTask done = scoring.handleCallback(task.getId(), "success", callback, null);
        assertThat(done.getStatus()).isEqualTo("success");
        TAiReport saved = reports.selectOne(new LambdaQueryWrapper<TAiReport>().eq(TAiReport::getTaskId, task.getId()));
        // The source subtotal is reported independently; the process grade counts once in the overall automatic subtotal.
        assertThat(saved.getLlmScore()).isEqualByComparingTo("58");
        assertThat(saved.getAiProcessStatus()).isEqualTo("success");
        assertThat(saved.getAiProcessScore()).isEqualByComparingTo("16.00");
        assertThat(json.readTree(saved.getSuggestion()).path("auto_score").decimalValue()).isEqualByComparingTo("74.00");
        assertThat(json.readTree(saved.getSuggestion()).path("auto_max_score").decimalValue()).isEqualByComparingTo("90.00");
        assertThat(saved.getTotalScore()).isNull();
        // 空 file_tree 时 AST 证据会额外触发 review_required（优先级高于 pending_manual），同时 suggestion 中明确记录 manual_review_status=pending。
        assertThat(saved.getReportStatus()).isIn("pending_manual", "review_required");
        assertThat(json.readTree(saved.getSuggestion()).path("manual_review_status").asText()).isEqualTo("pending");
        assertThat(saved.getKeywordScore()).isNull();
        JsonNode rows = json.readTree(saved.getScoreDetailJson());
        assertThat(rows.get(0).path("score").decimalValue()).isEqualByComparingTo("50");
        assertThat(rows.get(0).path("comment").asText()).contains("Main.java 第3行", "边界处理扣10分");
        assertThat(rows.get(0).path("scoring_method").asText()).isEqualTo("ai_semantic");
        assertThat(rows.get(1).path("score").decimalValue()).isEqualByComparingTo("8");
        assertThat(rows.get(1).path("rule_score").isNull()).isTrue();
        assertThat(rows.get(2).path("manual_review_required").asBoolean()).isFalse();
        assertThat(rows.get(2).path("score").decimalValue()).isEqualByComparingTo("16.00");
        assertThat(rows.get(3).path("manual_review_required").asBoolean()).isTrue();
        assertThat(rows.get(3).path("score").isNull()).isTrue();
    }

    @Test void evidenceFindsJavaVariablesWithoutRequiringOtherLanguagesOrAwardingPoints() throws Exception {
        String source = "{\"file_tree\":[{\"path\":\"Main.java\",\"content\":\"class Main { int count = 1; }\"}]}";
        String rubric = json.writeValueAsString(Map.of("dimensions", List.of(
                Map.of("name", "变量", "max_score", 60, "scoring_method", "ai_rule_average"),
                Map.of("name", "新技术", "max_score", 10, "scoring_method", "ai_only"))));
        Map<String, Object> result = org.springframework.test.util.ReflectionTestUtils.invokeMethod(scoring, "keywordScore", source, rubric);
        assertThat((List<?>) result.get("dimension_scores")).isEmpty();
        assertThat(result).doesNotContainKey("total_score");
        assertThat(json.valueToTree(result).path("files").get(0).path("facts").toString()).contains("variable");
        assertThat(result.get("report_markdown").toString()).doesNotContain("缺失: var", "关键字命中");
        String aiOnly = json.writeValueAsString(Map.of("dimensions", List.of(Map.of("name", "新技术", "max_score", 10, "scoring_method", "ai_only"))));
        Map<String, Object> skipped = org.springframework.test.util.ReflectionTestUtils.invokeMethod(scoring, "keywordScore", source, aiOnly);
        assertThat((List<?>) skipped.get("dimension_scores")).isEmpty();
        assertThat(skipped).doesNotContainKey("total_score");
    }

    @Test void evidenceFailureDoesNotBlockACompleteSemanticGrade() throws Exception {
        TAssignment assignment = new TAssignment(); assignment.setTitle("证据服务异常"); assignment.setTeacherId(1L);
        assignment.setNormalizedRubricJson(json.writeValueAsString(Map.of("dimensions", List.of(Map.of("name", "知识点", "max_score", 100)))));
        assignments.insert(assignment);
        TSubmission submission = new TSubmission(); submission.setAssignmentId(assignment.getId()); submission.setStudentId(1L); submission.setFileUrl("fixture.zip"); submissions.insert(submission);
        TProjectStructure structure = new TProjectStructure(); structure.setSubmissionId(submission.getId()); structure.setStructureJson("{\"declared_language\":\"java\",\"file_tree\":[{\"path\":\"Main.java\",\"content\":\"class Main { int x =\"}]}"); structures.insert(structure);
        submission.setProjectStructureId(structure.getId()); submissions.updateById(submission);
        TAiTask task = new TAiTask(); task.setAssignmentId(assignment.getId()); task.setSubmissionId(submission.getId()); task.setStatus("running"); tasks.insert(task);
        Map<String, Object> callback = new LinkedHashMap<>(result(List.of()));
        callback.put("source_llm_result", result(List.of(Map.of("name", "知识点", "score", 90, "max_score", 100))));
        callback.put("ai_process_result", result(List.of()));
        assertThat(scoring.handleCallback(task.getId(), "success", callback, null).getStatus()).isEqualTo("success");
        TAiReport saved = reports.selectOne(new LambdaQueryWrapper<TAiReport>().eq(TAiReport::getTaskId, task.getId()));
        assertThat(saved.getKeywordResultJson()).contains("unverified");
        assertThat(saved.getTotalScore()).isEqualByComparingTo("90");
        assertThat(submissions.selectById(submission.getId()).getStatus()).isEqualTo("scored");
        assertThat(saved.getReportMarkdown()).contains("解析失败");
    }

    @Test void selectedSubsetScalesBandDescriptionsWithNormalizedMaximum() throws Exception {
        JsonNode template = postJson("/api/v1/rubric-templates", admin, Map.of("templateName", "档位归一化", "items", List.of(
                Map.of("dimensionName", "知识点", "pointName", "变量", "pointScore", 60),
                Map.of("dimensionName", "AI过程性应用", "pointName", "AI过程性应用", "pointScore", 20,
                        "scoreBandsJson", "[{\"score_min\":15,\"score_max\":17,\"criteria\":\"基本完整\"}]"))));
        List<Long> ids = new ArrayList<>(); template.path("items").forEach(value -> ids.add(value.path("id").asLong()));
        JsonNode assignment = postJson("/api/v1/assignments", admin, Map.of("title", "子集", "published", false, "classNames", List.of(classA), "rubricTemplateId", template.path("id").asLong(), "selectedRubricItemIds", ids));
        JsonNode ai = json.readTree(assignment.path("normalizedRubricJson").asText()).path("dimensions").get(1);
        assertThat(ai.path("max_score").decimalValue()).isEqualByComparingTo("25");
        assertThat(ai.path("scoring_bands").get(0).path("score_min").decimalValue()).isEqualByComparingTo("18.75");
        assertThat(ai.path("criteria").asText()).contains("18.75~21.25");
    }

    @Test void fullAndPartialSelectionRetainBaselineWeightsAndBandsWhenAiProcessChanges() throws Exception {
        List<Map<String, Object>> base = List.of(
                Map.of("dimensionName", "知识点", "pointName", "变量", "pointScore", 59.75),
                Map.of("dimensionName", "AI过程性应用", "pointName", "核验", "pointScore", 20.25,
                        "scoreBandsJson", "[{\"score_min\":12.25,\"score_max\":20.25,\"criteria\":\"有核验记录\"}]"),
                Map.of("dimensionName", "新技术", "pointName", "应用", "pointScore", 10),
                Map.of("dimensionName", "系统交互性", "pointName", "界面", "pointScore", 10));
        for (boolean partial : List.of(false, true)) {
            List<JsonNode> snapshots = new ArrayList<>();
            for (String processMethod : List.of("manual", "ai_only")) {
                List<Map<String, Object>> points = base.stream().map(LinkedHashMap::new).map(p -> (Map<String, Object>) p).toList();
                points.get(1).put("scoringMethod", processMethod);
                JsonNode template = postJson("/api/v1/rubric-templates", admin,
                        Map.of("templateName", "分数基线" + partial + processMethod, "items", points));
                List<Long> ids = new ArrayList<>();
                template.path("items").forEach(item -> ids.add(item.path("id").asLong()));
                if (partial) ids.remove(2);
                JsonNode assignment = postJson("/api/v1/assignments", admin,
                        Map.of("title", "分数对照", "published", false, "classNames", List.of(classA),
                                "rubricTemplateId", template.path("id").asLong(), "selectedRubricItemIds", ids));
                snapshots.add(json.readTree(assignment.path("normalizedRubricJson").asText()));
            }
            JsonNode oldRubric = snapshots.get(0), newRubric = snapshots.get(1);
            assertThat(newRubric.path("total_score").asInt()).isEqualTo(100);
            for (int i = 0; i < newRubric.path("dimensions").size(); i++) {
                for (String key : List.of("weight", "max_score", "original_score", "scoring_bands")) {
                    assertThat(newRubric.path("dimensions").get(i).path(key))
                            .isEqualTo(oldRubric.path("dimensions").get(i).path(key));
                }
            }
            assertThat(newRubric.path("dimensions").get(1).path("max_score").decimalValue())
                    .isEqualByComparingTo(partial ? "22.50" : "20.25");
            assertThat(newRubric.path("manual_max_score").decimalValue()).isEqualByComparingTo(partial ? "11.11" : "10.00");
            assertThat(newRubric.path("auto_max_score").decimalValue()).isEqualByComparingTo(partial ? "88.89" : "90.00");
        }
    }

    Map<String, Object> result(List<Map<String, Object>> scores) {
        return new LinkedHashMap<>(Map.of("model_name", "test-model", "model_source", "deepseek", "dimension_scores", scores,
                "total_score", scores.stream().mapToDouble(row -> ((Number) row.get("score")).doubleValue()).sum(),
                "issues", List.of(), "report_markdown", "测试报告", "token_usage", 10));
    }
}

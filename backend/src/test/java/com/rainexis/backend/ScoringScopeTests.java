package com.rainexis.backend;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rainexis.backend.service.business.CodeEvidenceService;
import com.rainexis.backend.service.business.ScoringScopeService;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class ScoringScopeTests {
    private final ObjectMapper json = new ObjectMapper();

    @Test void sharedScopeCasesHaveIdenticalProductionAndWorkerBoundaries() throws Exception {
        List<Map<String, Object>> cases = json.readValue(Path.of("../model-service/tests/fixtures/scoring_scope_cases.json").toFile(), new TypeReference<>() {});
        for (var fixture : cases) {
            var scoped = ScoringScopeService.prepare(ScoringScopeService.map(fixture.get("structure")), ScoringScopeService.map(fixture.get("rubric")), fixture.get("language").toString(), ScoringScopeService.map(fixture.get("config")), fixture.get("requirements").toString());
            var scope = ScoringScopeService.map(scoped.get("scoring_scope"));
            var repeated = ScoringScopeService.prepare(ScoringScopeService.map(fixture.get("structure")), ScoringScopeService.map(fixture.get("rubric")), fixture.get("language").toString(), ScoringScopeService.map(fixture.get("config")), fixture.get("requirements").toString());
            assertThat(ScoringScopeService.map(repeated.get("scoring_scope")).get("scope_id")).isEqualTo(scope.get("scope_id"));
            assertThat(scope.get("target_languages")).as(fixture.get("name").toString()).isEqualTo(fixture.get("expected_targets"));
            assertThat(scope.get("review_required")).as(fixture.get("name").toString()).isEqualTo(fixture.get("review_required"));
            assertThat(ScoringScopeService.maps(scoped.get("file_tree")).stream().map(f -> f.get("path")).toList()).as(fixture.get("name").toString()).isEqualTo(fixture.get("expected_files"));
            assertThat(ScoringScopeService.maps(scope.get("files"))).allSatisfy(file -> assertThat(file).doesNotContainKey("content"));
            if (fixture.get("name").equals("multi-language")) {
                var dimensions = ScoringScopeService.maps(ScoringScopeService.map(fixture.get("rubric")).get("dimensions"));
                var javaOnly = ScoringScopeService.forDimensions(scoped, List.of(dimensions.get(0)));
                assertThat(ScoringScopeService.maps(javaOnly.get("file_tree"))).extracting(f -> f.get("path")).containsExactly("src/Main.java");
            }
        }
    }

    @Test void thirdPartyAndStarterMethodsCannotBecomeJavaEvidence() {
        var structure = Map.<String, Object>of("file_tree", List.of(
                Map.of("path", "Main.java", "content", "class Main {}"),
                Map.of("path", "vendor/Lib.java", "content", "class Lib { void run() { for (;;) {} } }"),
                Map.of("path", "starter/Base.java", "content", "class Base { int count = 1; }")));
        var scoped = ScoringScopeService.prepare(structure, Map.of("dimensions", List.of(Map.of("name", "循环", "max_score", 100))), "java", Map.of("starter_paths", List.of("starter/**")), "");
        var evidence = CodeEvidenceService.localEvidence(scoped);
        assertThat(ScoringScopeService.maps(evidence.get("files"))).hasSize(1);
        assertThat(ScoringScopeService.maps(ScoringScopeService.maps(evidence.get("files")).get(0).get("facts"))).isEmpty();
        assertThat(evidence.get("report_markdown").toString()).contains("第三方依赖", "教师提供的基础代码");
    }
}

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
            assertThat(scope.get("scope_id_version")).isEqualTo(ScoringScopeService.SCOPE_ID_VERSION);
            if (fixture.get("name").equals("multi-language")) {
                var dimensions = ScoringScopeService.maps(ScoringScopeService.map(fixture.get("rubric")).get("dimensions"));
                var javaOnly = ScoringScopeService.forDimensions(scoped, List.of(dimensions.get(0)));
                assertThat(ScoringScopeService.maps(javaOnly.get("file_tree"))).extracting(f -> f.get("path")).containsExactly("src/Main.java");
            }
        }
    }

    @Test void scopeIdMatchesPythonCanonicalSha256AcrossAll13FixturesAndSupportsLegacyV1() throws Exception {
        Map<String, String> pythonCanonicalIds = Map.ofEntries(
                Map.entry("pure-java", "37baa651bc5cc5c94b69fc32577a82c127d8146cc0bcd0e0542bc5915a6aabe0"),
                Map.entry("java-with-frontend", "82c014d3c3c4dafad749b096ff8456c2910417568e6e566343e1eabc9c990c6b"),
                Map.entry("third-party-java", "a7be3f51b889729dbafacdcb63805652307f4c78567050f23397211cb1e8e0ab"),
                Map.entry("teacher-starter", "792c93dc3e56b228ee8d8b855731c838c601b5c02df02032587ad4ed73bead02"),
                Map.entry("ast-failure", "0db0b4edd2bdacc67d772f0415bfaa7de4e953feb30c7d1c2708a43fd9d5794f"),
                Map.entry("multi-language", "e8831ad2621fb2eb34cf545ecc2c5680c17d863733bcba05947d3d1d86e3b13f"),
                Map.entry("legacy-ambiguous", "a3c33c5d2edf3c37ac779e289260c1c4e3b988de3651aca04453f34a6466b34d"),
                Map.entry("legacy-requirements", "6da8238bb362778a8cfe4825215d96d012df2932c2e892b219b8ac3b3e4b2c0a"),
                Map.entry("explicit-beats-project", "d70487d8358df31922db03cc46d0ca818331b995b15c4bc9faffcfed265eb9be"),
                Map.entry("dimension-conflict", "54d3fb2c5302b348ad80f29d9e8a2d5d9012255a91c4eb49f8ec8687748c2806"),
                Map.entry("manual-exclusion", "f71561ebd797fe51a145de5ac9d453cf7d28a4df8fd1c4fe8b263a30deda94dd"),
                Map.entry("auto-cpp-headers", "4c4ad982fa624f19bf0980ca6718f24509edfb9aff55bfb01bd92644e095af15"),
                Map.entry("unsupported-dimension-binding", "52f012dc8aacc649b1166f1e0af7d9d084e79c7ad469c6f5d9d89fac3f227730")
        );
        List<Map<String, Object>> cases = json.readValue(Path.of("../model-service/tests/fixtures/scoring_scope_cases.json").toFile(), new TypeReference<>() {});
        for (var fixture : cases) {
            String name = fixture.get("name").toString();
            var scoped = ScoringScopeService.prepare(ScoringScopeService.map(fixture.get("structure")), ScoringScopeService.map(fixture.get("rubric")), fixture.get("language").toString(), ScoringScopeService.map(fixture.get("config")), fixture.get("requirements").toString());
            var scope = ScoringScopeService.map(scoped.get("scoring_scope"));
            assertThat(scope.get("scope_id")).as("Cross-language scope_id for " + name).isEqualTo(pythonCanonicalIds.get(name));

            // R19: Legacy v1 stored scope_id remains compatible for verification, while fake/stale scope_id is rejected
            List<Map<String, Object>> scoringFiles = ScoringScopeService.maps(scoped.get("file_tree"));
            String legacyId = ScoringScopeService.computeLegacyScopeId(scope, scoringFiles);
            Map<String, Object> legacyScope = new LinkedHashMap<>(scope);
            legacyScope.remove("scope_id_version");
            legacyScope.put("scope_id", legacyId);
            assertThat(ScoringScopeService.scopeIdsCompatible(legacyScope, scope, scoringFiles)).isTrue();
            assertThat(ScoringScopeService.scopeIdsCompatible(scope, legacyScope, scoringFiles)).isTrue();
            assertThat(ScoringScopeService.scopeIdsCompatible(scope, Map.of("scope_id", "stale-worker-scope"), scoringFiles)).isFalse();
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

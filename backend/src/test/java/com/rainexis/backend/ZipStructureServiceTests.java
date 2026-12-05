package com.rainexis.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rainexis.backend.service.business.ZipStructureService;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

class ZipStructureServiceTests {

    @TempDir
    Path tempDir;

    @Test
    void autoLanguageRetainsEachFileLanguageForMixedProjects() throws Exception {
        JsonNode structure = analyze(Map.of("main.js", "const value = 1;", "main.py", "value = 1"), "auto");
        assertThat(structure.path("language").asText()).isEqualTo("mixed");
        assertThat(structure.path("declared_language").asText()).isEqualTo("auto");
        assertThat(structure.path("detected_languages").toString()).contains("javascript", "python");
    }

    @Test
    void specifiedLanguageDoesNotRelabelOtherLanguagesAndConflictsAreVisible() throws Exception {
        JsonNode structure = analyze(Map.of("main.py", "def run():\n    return 1\n"), "java");
        assertThat(structure.path("language").asText()).isEqualTo("python");
        assertThat(structure.path("declared_language").asText()).isEqualTo("java");
        assertThat(structure.path("warnings").toString()).contains("教师指定语言", "python");
    }

    @Test
    void detectsExtensionlessSourceWithoutTreatingPlainTextAsCode() throws Exception {
        JsonNode structure = analyze(Map.of("solution", "def run():\n    return 1\n", "notes.txt", "ordinary notes"), "auto");
        assertThat(structure.path("total_files").asInt()).isEqualTo(1);
        assertThat(structure.path("file_tree").get(0).path("language").asText()).isEqualTo("python");
        assertThat(structure.path("file_tree").get(0).path("language_source").asText()).isEqualTo("source_hint");
    }

    private JsonNode analyze(Map<String, String> files, String language) throws Exception {
        Path zip = tempDir.resolve("source.zip");
        try (var archive = new ZipOutputStream(Files.newOutputStream(zip))) {
            for (var entry : files.entrySet()) {
                archive.putNextEntry(new ZipEntry(entry.getKey()));
                archive.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                archive.closeEntry();
            }
        }
        var result = new ZipStructureService(new ObjectMapper()).analyze(zip, language);
        return new ObjectMapper().readTree(result.structureJson());
    }

    @Test
    void analyzesZipWhoseChineseEntryNamesUseGbk() throws Exception {
        Path zip = tempDir.resolve("homework.zip");
        try (OutputStream output = Files.newOutputStream(zip);
             ZipOutputStream archive = new ZipOutputStream(output, Charset.forName("GBK"))) {
            archive.putNextEntry(new ZipEntry("中文作业/src/Main.java"));
            archive.write("public class Main { public static void main(String[] args) {} }"
                    .getBytes(StandardCharsets.UTF_8));
            archive.closeEntry();
        }

        ZipStructureService.StructureResult result = new ZipStructureService(new ObjectMapper())
                .analyze(zip, "java");
        JsonNode structure = new ObjectMapper().readTree(result.structureJson());

        assertThat(result.fileCount()).isEqualTo(1);
        assertThat(structure.path("file_tree").get(0).path("path").asText())
                .isEqualTo("中文作业/src/Main.java");
    }
}

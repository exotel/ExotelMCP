package com.example.mcp_api.docs;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The base URLs are the operator's setting: callers must not be told to send voicebot_base_url or
 * tools_server_base_url, and no envelope example may carry one.
 */
class GuideBaseUrlAdviceTest {

    @Test
    void nothingTellsCallersToSendABaseUrl() throws Exception {
        List<Path> files = new ArrayList<>();
        try (Stream<Path> docs = Files.walk(Path.of("src/main/resources/mcp-docs"))) {
            docs.filter(p -> p.toString().endsWith(".md")).forEach(files::add);
        }
        files.add(Path.of("src/main/java/com/example/mcp_api/service/VoiceBotBuilderTools.java"));
        files.add(Path.of("src/main/java/com/example/mcp_api/service/setup/SetupTools.java"));
        files.add(Path.of("src/main/resources/application.properties"));
        // Instructions to the caller, not negated ("Do not add voicebot_base_url" is fine), plus envelope examples.
        Pattern bad = Pattern.compile(
                "(?<!not )\\b[Aa]dd (voicebot|tools_server)_base_url|\"(voicebot|tools_server)_base_url\"\\s*:");
        List<String> hits = new ArrayList<>();
        for (Path f : files) {
            Matcher m = bad.matcher(Files.readString(f));
            while (m.find()) hits.add(f.getFileName() + ": " + m.group());
        }
        assertTrue(hits.isEmpty(), "callers are told to send a base URL: " + hits);
        assertTrue(files.size() > 20, "guide pages not found from the working directory");
    }
}

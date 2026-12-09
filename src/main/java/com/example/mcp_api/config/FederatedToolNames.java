package com.example.mcp_api.config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The built-in VoiceBot and Tools Server tools that a service endpoint replaces, and the endpoint tool that
 * replaces each one (CV-3871). The two sets of names differ, so the pairs are written out here. They are used
 * to hide a replaced built-in, to tell a caller of a hidden tool which tool to call, and to show the caller's
 * own tool names in guide pages and tool descriptions.
 */
final class FederatedToolNames {

    static final String VOICEBOT = "voicebot";
    static final String TOOLS_SERVER = "tools-server";

    private static final String VOICEBOT_PREFIX = "exotel_voicebot_";
    private static final String TOOLS_SERVER_PREFIX = "exotel_tools_server_";

    /** Built-in tool name -> the endpoint tool that replaces it, without this server's prefix. */
    static final Map<String, String> REPLACEMENTS;

    static {
        Map<String, String> m = new LinkedHashMap<>();
        // VoiceBot application endpoint
        m.put("exotel_voicebot_list_all", "list_voicebots");
        m.put("exotel_voicebot_get_details", "get_voicebot_config");
        m.put("exotel_voicebot_create", "start_bot_generation");
        m.put("exotel_voicebot_creation_status", "get_bot_generation_job");
        m.put("exotel_voicebot_bot_create", "create_voicebot");
        m.put("exotel_voicebot_update_config", "create_voicebot_version");
        m.put("exotel_voicebot_delete", "delete_voicebot");
        m.put("exotel_voicebot_bot_versions_list", "list_voicebot_versions");
        m.put("exotel_voicebot_bot_version_promote", "update_voicebot_version");
        m.put("exotel_voicebot_bot_traffic_set", "set_voicebot_traffic");
        m.put("exotel_voicebot_assistant_create", "create_assistant");
        m.put("exotel_voicebot_assistant_get_config", "get_assistant");
        m.put("exotel_voicebot_persona_create", "create_persona");
        m.put("exotel_voicebot_persona_list", "list_personas");
        m.put("exotel_voicebot_persona_update", "update_persona");
        m.put("exotel_voicebot_catalog_llm_models", "list_usable_llm_models");
        m.put("exotel_voicebot_catalog_asr_models", "list_usable_asr_models");
        m.put("exotel_voicebot_catalog_vad_configs", "list_vad_configs");
        m.put("exotel_voicebot_tts_list_providers", "list_voice_providers");
        m.put("exotel_voicebot_tts_list_voices", "list_voices");
        m.put("exotel_voicebot_conversations_list", "list_conversations");
        // Tools Server endpoint
        m.put("exotel_tools_server_tool_list", "list_tools");
        m.put("exotel_tools_server_tool_get", "get_tool");
        m.put("exotel_tools_server_tool_create", "create_tool");
        m.put("exotel_tools_server_tool_update", "update_tool");
        m.put("exotel_tools_server_tool_version_list", "list_tool_versions");
        m.put("exotel_tools_server_tool_version_get", "get_tool_version");
        m.put("exotel_tools_server_tool_version_create", "create_tool_version");
        m.put("exotel_tools_server_tool_version_test", "test_tool_version");
        m.put("exotel_tools_server_table_list", "list_tables");
        m.put("exotel_tools_server_table_get", "get_table");
        m.put("exotel_tools_server_table_create", "create_table");
        m.put("exotel_tools_server_table_update", "update_table");
        m.put("exotel_tools_server_table_delete", "delete_table");
        m.put("exotel_tools_server_table_row_list", "list_table_rows");
        m.put("exotel_tools_server_table_row_get", "get_table_row");
        m.put("exotel_tools_server_table_row_create", "create_table_row");
        m.put("exotel_tools_server_table_row_update", "update_table_row");
        m.put("exotel_tools_server_table_row_delete", "delete_table_row");
        m.put("exotel_tools_server_corpus_list", "list_knowledge_corpora");
        m.put("exotel_tools_server_corpus_get", "get_knowledge_corpus");
        m.put("exotel_tools_server_corpus_create", "create_knowledge_corpus");
        m.put("exotel_tools_server_corpus_documents_update", "update_knowledge_corpus_documents");
        m.put("exotel_tools_server_corpus_delete", "delete_knowledge_corpus");
        REPLACEMENTS = Collections.unmodifiableMap(m);
    }

    /** Short names that are also plain words in a sentence; only their full names are rewritten. */
    private static final Set<String> AMBIGUOUS_SHORT_NAMES = Set.of("create", "delete");

    /** A written name (full, or short as the guide pages use it) -> its built-in tool. */
    private static final Map<String, String> BUILT_IN_BY_WRITTEN_NAME = new HashMap<>();
    private static final Pattern WRITTEN_NAME;

    static {
        for (String builtIn : REPLACEMENTS.keySet()) {
            BUILT_IN_BY_WRITTEN_NAME.put(builtIn, builtIn);
            String shortName = shortName(builtIn);
            if (!AMBIGUOUS_SHORT_NAMES.contains(shortName)) {
                BUILT_IN_BY_WRITTEN_NAME.put(shortName, builtIn);
            }
        }
        List<String> names = new ArrayList<>(BUILT_IN_BY_WRITTEN_NAME.keySet());
        names.sort(Comparator.comparingInt(String::length).reversed().thenComparing(Comparator.naturalOrder()));
        WRITTEN_NAME = Pattern.compile("(?<![A-Za-z0-9_])(" + String.join("|", names) + ")(?![A-Za-z0-9_])");
    }

    private FederatedToolNames() {
    }

    /** The endpoint that replaces this built-in tool: {@link #VOICEBOT} or {@link #TOOLS_SERVER}. */
    static String source(String builtIn) {
        return builtIn.startsWith(TOOLS_SERVER_PREFIX) ? TOOLS_SERVER : VOICEBOT;
    }

    private static String shortName(String builtIn) {
        return builtIn.substring((builtIn.startsWith(TOOLS_SERVER_PREFIX) ? TOOLS_SERVER_PREFIX : VOICEBOT_PREFIX).length());
    }

    /**
     * The text with every replaced built-in's name changed to its replacement, for the endpoints in
     * {@code servedSources}. A full name becomes {@code prefix + replacement}; a short name becomes the
     * replacement. Names of tools whose endpoint does not serve the caller are left as they are.
     */
    static String rename(String text, String prefix, Set<String> servedSources) {
        Set<String> replaced = new java.util.HashSet<>();
        for (String builtIn : REPLACEMENTS.keySet()) {
            if (servedSources.contains(source(builtIn))) replaced.add(builtIn);
        }
        return renameReplaced(text, prefix, replaced);
    }

    /** As {@link #rename}, for exactly the built-in tools in {@code replacedBuiltIns}; every other name stays. */
    static String renameReplaced(String text, String prefix, Set<String> replacedBuiltIns) {
        if (text == null || text.isEmpty() || replacedBuiltIns.isEmpty()) {
            return text;
        }
        Matcher matcher = WRITTEN_NAME.matcher(text);
        StringBuilder out = null;
        while (matcher.find()) {
            String written = matcher.group(1);
            String builtIn = BUILT_IN_BY_WRITTEN_NAME.get(written);
            if (!replacedBuiltIns.contains(builtIn)) {
                continue;
            }
            if (out == null) {
                out = new StringBuilder(text.length() + 64);
            }
            String replacement = REPLACEMENTS.get(builtIn);
            matcher.appendReplacement(out, Matcher.quoteReplacement(written.equals(builtIn) ? prefix + replacement : replacement));
        }
        if (out == null) {
            return text;
        }
        matcher.appendTail(out);
        return out.toString();
    }
}

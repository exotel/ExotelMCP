package com.example.mcp_api.config;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** CV-3871: a replaced built-in tool's name is shown as the name of the endpoint tool that replaces it. */
class FederatedToolNamesTest {

    private static final String PREFIX = "exotel_voicebot_";
    private static final Set<String> BOTH = Set.of(FederatedToolNames.VOICEBOT, FederatedToolNames.TOOLS_SERVER);

    @Test
    void everyReplacementIsAToolNameAndNoTwoBuiltInsShareOne() {
        Set<String> replacements = new HashSet<>(FederatedToolNames.REPLACEMENTS.values());
        assertEquals(FederatedToolNames.REPLACEMENTS.size(), replacements.size());
        for (String name : replacements) {
            assertTrue(name.matches("[a-z][a-z_]{2,50}"), name);
        }
        for (String builtIn : FederatedToolNames.REPLACEMENTS.keySet()) {
            assertTrue(builtIn.startsWith("exotel_voicebot_") || builtIn.startsWith("exotel_tools_server_"), builtIn);
        }
    }

    @Test
    void fullNamesGetThePrefixAndShortNamesDoNot() {
        assertEquals("exotel_voicebot_list_voicebots then `create_tool(name)` and exotel_voicebot_create_table_row.",
                FederatedToolNames.rename("exotel_voicebot_list_all then `tool_create(name)` and exotel_tools_server_table_row_create.",
                        PREFIX, BOTH));
        assertEquals("exotel_voicebot_start_bot_generation, exotel_voicebot_delete_voicebot",
                FederatedToolNames.rename("exotel_voicebot_create, exotel_voicebot_delete", PREFIX, BOTH));
    }

    @Test
    void wordsAndOtherNamesAreLeftAlone() {
        String text = "create a bot, `create` and `delete`; exotel_voicebot_place_call; my_tool_create; tool_create_x; "
                + "exotel_voicebot_list_all_bots; exotel_voicebot_create_voicebot";
        assertSame(text, FederatedToolNames.rename(text, PREFIX, BOTH));
    }

    @Test
    void onlyTheEndpointsThatServeTheCallerAreRenamed() {
        String text = "exotel_voicebot_list_all and exotel_tools_server_tool_list";
        assertEquals("exotel_voicebot_list_voicebots and exotel_tools_server_tool_list",
                FederatedToolNames.rename(text, PREFIX, Set.of(FederatedToolNames.VOICEBOT)));
        assertEquals("exotel_voicebot_list_all and exotel_voicebot_list_tools",
                FederatedToolNames.rename(text, PREFIX, Set.of(FederatedToolNames.TOOLS_SERVER)));
        assertSame(text, FederatedToolNames.rename(text, PREFIX, Set.of()));
    }

    @Test
    void renamingTwiceChangesNothingMore() {
        String once = FederatedToolNames.rename("exotel_voicebot_update_config, bot_version_promote, corpus_documents_update", PREFIX, BOTH);
        assertEquals("exotel_voicebot_create_voicebot_version, update_voicebot_version, update_knowledge_corpus_documents", once);
        assertSame(once, FederatedToolNames.rename(once, PREFIX, BOTH));
    }
}

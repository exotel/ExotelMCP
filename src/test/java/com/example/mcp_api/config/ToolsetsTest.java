package com.example.mcp_api.config;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ToolsetsTest {

    @Test
    void noToolsetsMeansEveryTool() {
        assertTrue(StreamableHttpConfig.inToolsets("exotel_cqa_list_quality_profiles", Set.of()));
    }

    @Test
    void voicebotAndCallsGetOnlyTheirTools() {
        Set<String> sets = StreamableHttpConfig.parseToolsets("voicebot, calls");
        assertEquals(Set.of("calls", "voicebot"), sets);
        assertTrue(StreamableHttpConfig.inToolsets("exotel_voicebot_place_call", sets));
        assertTrue(StreamableHttpConfig.inToolsets("exotel_connect_voice_ai", sets));
        assertTrue(StreamableHttpConfig.inToolsets("exotel_setup_guide", sets));
        assertFalse(StreamableHttpConfig.inToolsets("exotel_cqa_list_quality_profiles", sets));
        assertFalse(StreamableHttpConfig.inToolsets("exotel_aiassist_list_assistants", sets));
        assertFalse(StreamableHttpConfig.inToolsets("exotel_tools_server_table_list", sets));
        assertTrue(StreamableHttpConfig.inToolsets("exotel_tools_server_table_list", StreamableHttpConfig.parseToolsets("toolserver")));
        assertTrue(StreamableHttpConfig.inToolsets("exotel_voicebot_guide", StreamableHttpConfig.parseToolsets("toolserver")));
        assertFalse(StreamableHttpConfig.inToolsets("exotel_voicebot_list_all", StreamableHttpConfig.parseToolsets("toolserver")));
    }

    @Test
    void legsToolsetHasTheExomlTools() {
        Set<String> sets = StreamableHttpConfig.parseToolsets("voicebot,legs");
        assertTrue(StreamableHttpConfig.inToolsets("exotel_legs_call_bot", sets));
        assertTrue(StreamableHttpConfig.inToolsets("exotel_legs_action", sets));
        assertTrue(StreamableHttpConfig.inToolsets("exotel_events_endpoint_guide", sets));
        assertFalse(StreamableHttpConfig.inToolsets("exotel_legs_call_bot", StreamableHttpConfig.parseToolsets("voicebot,cqa")));
    }

    @Test
    void unknownToolsetsAreIgnored() {
        assertEquals(Set.of("calls"), StreamableHttpConfig.parseToolsets("calls,nonsense"));
        assertTrue(StreamableHttpConfig.parseToolsets("memory").isEmpty(), "no Memory toolset for now");
        assertTrue(StreamableHttpConfig.parseToolsets(null).isEmpty());
    }
}

package com.example.mcp_api.controller;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** VO-6436: /healthz is the one unauthenticated path (for the container HEALTHCHECK); everything else still needs auth. */
@SpringBootTest
@AutoConfigureMockMvc
class HealthEndpointTest {

    @Autowired
    private MockMvc mvc;

    @Test
    void healthzIsOkWithoutAuthAndSaysNothingElse() throws Exception {
        mvc.perform(get("/healthz")).andExpect(status().isOk()).andExpect(content().string("ok"));
        mvc.perform(head("/healthz")).andExpect(status().isOk());
    }

    @Test
    void everythingElseStillNeedsAuth() throws Exception {
        mvc.perform(get("/mcp")).andExpect(status().isUnauthorized());
        mvc.perform(post("/mcp")).andExpect(status().isUnauthorized());
        mvc.perform(post("/healthz")).andExpect(status().isUnauthorized());
        mvc.perform(get("/healthz/x")).andExpect(status().isUnauthorized());
        mvc.perform(get("/healthzx")).andExpect(status().isUnauthorized());
        mvc.perform(get("/actuator/health")).andExpect(status().isUnauthorized());
        mvc.perform(get("/audio/player")).andExpect(status().isUnauthorized());
    }
}

package com.wxplatform;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class LoginTest {

    private static final String FIRST = "{\"username\":\"boss\",\"password\":\"unit-test-pass\"}";

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JdbcTemplate jdbc;

    @BeforeEach
    @AfterEach
    void clean() {
        jdbc.update("DELETE FROM sys_user");
    }

    private void setup() throws Exception {
        mockMvc.perform(post("/api/auth/setup").header("X-Api-Token", "test-api-token")
                .contentType(MediaType.APPLICATION_JSON).content(FIRST)).andExpect(status().isCreated());
    }

    private ResultActions login(String body, String address) throws Exception {
        return mockMvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(body)
                .with(request -> {
                    request.setRemoteAddr(address);
                    return request;
                }));
    }

    private MockHttpSession session(String body) throws Exception {
        return (MockHttpSession) login(body, "192.0.2.1").andExpect(status().isOk())
                .andReturn().getRequest().getSession();
    }

    private String csrf(MockHttpSession session) throws Exception {
        return JsonPath.read(mockMvc.perform(get("/api/auth/me").session(session))
                .andExpect(jsonPath("$.authenticated").value(true))
                .andReturn().getResponse().getContentAsString(), "$.csrfToken");
    }

    @Test
    void onlyHealthAndPagesAreOpenWithoutLogin() throws Exception {
        mockMvc.perform(get("/api/health")).andExpect(status().isOk());
        mockMvc.perform(get("/admin.html")).andExpect(status().isOk());
        mockMvc.perform(get("/api/messages")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/conversations")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/anything-else")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/auth/me")).andExpect(jsonPath("$.setupRequired").value(true));
    }

    @Test
    void firstAdminNeedsTheDeploymentTokenAndIsCreatedOnce() throws Exception {
        mockMvc.perform(post("/api/auth/setup").contentType(MediaType.APPLICATION_JSON).content(FIRST))
                .andExpect(status().is4xxClientError());
        setup();
        mockMvc.perform(post("/api/auth/setup").header("X-Api-Token", "test-api-token")
                .contentType(MediaType.APPLICATION_JSON).content(FIRST)).andExpect(status().isConflict());
        String hash = jdbc.queryForObject("SELECT password_hash FROM sys_user", String.class);
        assertFalse(hash.contains("unit-test-pass"));
    }

    @Test
    void sessionChangesNeedCsrfAndStopWhenThePasswordChanges() throws Exception {
        setup();
        MockHttpSession session = session(FIRST);
        String project = "{\"code\":\"LOGIN\",\"name\":\"x\"}";
        mockMvc.perform(get("/api/admin/projects").session(session)).andExpect(status().isOk());
        mockMvc.perform(post("/api/admin/projects").session(session)
                        .contentType(MediaType.APPLICATION_JSON).content(project))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/admin/projects").session(session).header("X-CSRF-TOKEN", csrf(session))
                        .contentType(MediaType.APPLICATION_JSON).content(project))
                .andExpect(status().isCreated());
        jdbc.update("DELETE FROM wx_project WHERE code = 'LOGIN'");

        long id = jdbc.queryForObject("SELECT id FROM sys_user", Long.class);
        mockMvc.perform(put("/api/admin/users/" + id + "/password").header("X-Api-Token", "test-api-token")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"password\":\"another-pass-1\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/admin/projects").session(session)).andExpect(status().isUnauthorized());
    }

    @Test
    void membersCannotUseAdminApis() throws Exception {
        setup();
        mockMvc.perform(post("/api/admin/users").header("X-Api-Token", "test-api-token")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"member\",\"password\":\"member-pass-1\",\"role\":\"MEMBER\"}"))
                .andExpect(status().isCreated());
        MockHttpSession session = session("{\"username\":\"member\",\"password\":\"member-pass-1\"}");
        mockMvc.perform(get("/api/admin/projects").session(session)).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/messages").session(session)).andExpect(status().isForbidden());
    }

    @Test
    void repeatedFailuresAreLockedPerAddress() throws Exception {
        setup();
        String wrong = "{\"username\":\"boss\",\"password\":\"wrong-pass-123\"}";
        for (int i = 0; i < 5; i++) {
            login(wrong, "192.0.2.9").andExpect(status().isUnauthorized());
        }
        login(FIRST, "192.0.2.9").andExpect(status().isTooManyRequests());
        login(FIRST, "192.0.2.1").andExpect(status().isOk());
    }

    @Test
    void lastAdminCannotBeDisabled() throws Exception {
        setup();
        long id = jdbc.queryForObject("SELECT id FROM sys_user", Long.class);
        mockMvc.perform(put("/api/admin/users/" + id + "/enabled").header("X-Api-Token", "test-api-token")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}"))
                .andExpect(status().isBadRequest());
    }
}

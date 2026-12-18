package com.transactionapi.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.transactionapi.constants.ApiPaths;
import com.transactionapi.service.UserService;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@SpringBootTest(properties = {
        "app.security.jwt.enabled=true",
        "app.security.admin-emails=admin@example.com",
        "app.security.allowed-emails=admin@example.com,user@example.com",
        "app.rate-limit.per-minute=2",
        "app.rate-limit.public-share-per-minute=3"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class BearerRequestLimitTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private UserService userService;

    @MockitoBean
    private JwtDecoder jwtDecoder;

    @Test
    void bearerUsersAreLimited() throws Exception {
        String authorization = bearerFor("bearer-user", "user@example.com");
        userService.acceptLegalAgreement("bearer-user", "user@example.com");

        assertThat(statusesOfFourRequests(
                () -> get(ApiPaths.TRADES).header(HttpHeaders.AUTHORIZATION, authorization)
        )).containsExactly(200, 200, 429, 429);
    }

    @Test
    void bearerAdminsAreNotLimited() throws Exception {
        String authorization = bearerFor("bearer-admin", "admin@example.com");
        userService.acceptLegalAgreement("bearer-admin", "admin@example.com");

        assertThat(statusesOfFourRequests(
                () -> get(ApiPaths.TRADES).header(HttpHeaders.AUTHORIZATION, authorization)
        )).containsOnly(200);
    }

    @Test
    void sessionUsersAreLimited() throws Exception {
        bearerFor("session-user", "user@example.com");
        userService.acceptLegalAgreement("session-user", "user@example.com");
        MockHttpSession session = (MockHttpSession) mockMvc.perform(post(ApiPaths.AUTH_LOGIN)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"credential\":\"session-user\"}"))
                .andExpect(status().isOk())
                .andReturn().getRequest().getSession(false);

        assertThat(statusesOfFourRequests(() -> get(ApiPaths.TRADES).session(session)))
                .containsExactly(200, 200, 429, 429);
    }

    @Test
    void headerUsersAreLimited() throws Exception {
        assertThat(statusesOfFourRequests(() -> get(ApiPaths.TRADES).header("X-User-Id", "user@example.com")))
                .containsExactly(200, 200, 429, 429);
    }

    @Test
    void unauthenticatedPublicSharesAreLimitedPerIpAddress() throws Exception {
        assertThat(statusesOfFourRequests(() -> publicShareRequestFrom("203.0.113.10")))
                .containsExactly(404, 404, 404, 429);
        mockMvc.perform(publicShareRequestFrom("203.0.113.11")).andExpect(status().isNotFound());
    }

    @Test
    void bearerUsersMustAcceptTheLegalAgreement() throws Exception {
        mockMvc.perform(get(ApiPaths.TRADES)
                        .header(HttpHeaders.AUTHORIZATION, bearerFor("no-agreement", "user@example.com")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value("Terms of Service and Privacy Policy agreement required"));
    }

    @Test
    void bearerUsersOutsideTheAllowedEmailsAreForbidden() throws Exception {
        mockMvc.perform(get(ApiPaths.TRADES)
                        .header(HttpHeaders.AUTHORIZATION, bearerFor("blocked", "blocked@example.com")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value("Email not allowed"));
    }

    private String bearerFor(String subject, String email) {
        when(jwtDecoder.decode(subject)).thenReturn(Jwt.withTokenValue(subject)
                .header("alg", "RS256")
                .subject(subject)
                .claim("email", email)
                .build());
        return "Bearer " + subject;
    }

    private MockHttpServletRequestBuilder publicShareRequestFrom(String ipAddress) {
        return get(ApiPaths.SHARES + "/missing1").with(request -> {
            request.setRemoteAddr(ipAddress);
            return request;
        });
    }

    private List<Integer> statusesOfFourRequests(Supplier<MockHttpServletRequestBuilder> requestSupplier) throws Exception {
        List<Integer> statuses = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            statuses.add(mockMvc.perform(requestSupplier.get()).andReturn().getResponse().getStatus());
        }
        return statuses;
    }
}

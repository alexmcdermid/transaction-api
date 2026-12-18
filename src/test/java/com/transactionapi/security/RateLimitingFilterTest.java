package com.transactionapi.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.transactionapi.constants.ApiPaths;
import com.transactionapi.service.UserService;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

class RateLimitingFilterTest {

    private final RateLimiterService rateLimiterService = org.mockito.Mockito.mock(RateLimiterService.class);
    private final UserIdResolver userIdResolver = org.mockito.Mockito.mock(UserIdResolver.class);

    @BeforeEach
    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void unauthenticatedPublicShareUsesRemoteAddressByDefault() throws Exception {
        RateLimitingFilter filter = new RateLimitingFilter(rateLimiterService, userIdResolver);
        MockHttpServletRequest request = publicShareRequest();
        request.setRemoteAddr("203.0.113.10");
        request.addHeader("X-Forwarded-For", "198.51.100.7");
        when(rateLimiterService.allowPublicShare("203.0.113.10")).thenReturn(true);

        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());

        verify(rateLimiterService).allowPublicShare("203.0.113.10");
    }

    @Test
    void unauthenticatedPublicShareRejectsSpoofedForwardedHeaderWhenRemoteBucketIsLimited() throws Exception {
        RateLimitingFilter filter = new RateLimitingFilter(rateLimiterService, userIdResolver);
        MockHttpServletRequest request = publicShareRequest();
        request.setRemoteAddr("203.0.113.10");
        request.addHeader("X-Forwarded-For", "198.51.100.7");
        MockHttpServletResponse response = new MockHttpServletResponse();
        when(rateLimiterService.allowPublicShare("203.0.113.10")).thenReturn(false);

        filter.doFilter(request, response, new MockFilterChain());

        assertThat(response.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS.value());
        assertThat(response.getContentAsString()).contains("Too many requests");
        verify(rateLimiterService).allowPublicShare("203.0.113.10");
    }

    @Test
    void unauthenticatedPublicShareUsesForwardedHeaderOnlyWhenTrusted() throws Exception {
        RateLimitingFilter filter = new RateLimitingFilter(rateLimiterService, userIdResolver);
        ReflectionTestUtils.setField(filter, "trustForwardedHeaders", true);
        MockHttpServletRequest request = publicShareRequest();
        request.setRemoteAddr("203.0.113.10");
        request.addHeader("X-Forwarded-For", "198.51.100.7, 10.0.0.1");
        when(rateLimiterService.allowPublicShare("198.51.100.7")).thenReturn(true);

        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());

        verify(rateLimiterService).allowPublicShare("198.51.100.7");
    }

    @Test
    void adminsGetAHigherRequestLimitThanOtherSignedInUsers() throws Exception {
        UserIdResolver resolver = new UserIdResolver(org.mockito.Mockito.mock(UserService.class));
        ReflectionTestUtils.setField(resolver, "adminEmails", "admin@example.com");
        ReflectionTestUtils.invokeMethod(resolver, "init");
        RateLimitingFilter filter = new RateLimitingFilter(new RateLimiterService(2, 3, 2, 60_000, 100), resolver);

        assertThat(responseStatuses(filter, "admin-1", "Admin@example.com")).containsExactly(200, 200, 200, 429);
        assertThat(responseStatuses(filter, "user-1", "user@example.com")).containsExactly(200, 200, 429, 429);
        assertThat(responseStatuses(filter, "user-2", null)).containsExactly(200, 200, 429, 429);
    }

    private List<Integer> responseStatuses(RateLimitingFilter filter, String authId, String email) throws Exception {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new AuthenticatedUserPrincipal(authId, email, "Name"), null, List.of()
        ));
        List<Integer> statuses = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            MockHttpServletResponse response = new MockHttpServletResponse();
            filter.doFilter(new MockHttpServletRequest("GET", ApiPaths.TRADES), response, new MockFilterChain());
            statuses.add(response.getStatus());
        }
        return statuses;
    }

    private MockHttpServletRequest publicShareRequest() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", ApiPaths.SHARES + "/abc12345");
        request.setServletPath(ApiPaths.SHARES + "/abc12345");
        return request;
    }
}

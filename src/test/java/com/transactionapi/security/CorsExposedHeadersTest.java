package com.transactionapi.security;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.transactionapi.constants.ApiPaths;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "app.cors.allowed-origins=" + CorsExposedHeadersTest.FRONTEND_ORIGIN,
        "app.security.admin-emails=" + CorsExposedHeadersTest.ADMIN
})
class CorsExposedHeadersTest {

    static final String FRONTEND_ORIGIN = "https://app.tradelog.test";
    static final String ADMIN = "cors-export-admin@example.com";

    @Autowired
    private MockMvc mockMvc;

    @Test
    void crossOriginExportLetsTheFrontendReadTheFilename() throws Exception {
        mockMvc.perform(post(ApiPaths.REPORTS_EXPORTS)
                        .header(HttpHeaders.ORIGIN, FRONTEND_ORIGIN)
                        .header("X-User-Id", ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reportType\":\"TRADE_LEDGER\",\"filters\":{\"taxYear\":2025}}"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, FRONTEND_ORIGIN))
                .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS, "true"))
                .andExpect(header().string(
                        HttpHeaders.ACCESS_CONTROL_EXPOSE_HEADERS,
                        containsString(HttpHeaders.CONTENT_DISPOSITION)
                ))
                .andExpect(header().string(
                        HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"tradelog-2025-trade-ledger.csv\""
                ));
    }
}

package com.transactionapi.controller;

import com.transactionapi.constants.ApiPaths;
import com.transactionapi.dto.TaxReportExportRequest;
import com.transactionapi.dto.TaxReportFilters;
import com.transactionapi.dto.TaxReportSummaryResponse;
import com.transactionapi.dto.TaxYearOverviewResponse;
import com.transactionapi.security.UserIdResolver;
import com.transactionapi.service.TaxReportService;
import com.transactionapi.service.TaxReportService.TaxReportExport;
import jakarta.validation.Valid;
import java.nio.charset.StandardCharsets;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Tax reports over the caller's own trades. Admin-only while reports are tested; the tax year pass will
 * open them to paying users later.
 */
@RestController
public class TaxReportsController {

    private static final MediaType TEXT_CSV_UTF8 = new MediaType("text", "csv", StandardCharsets.UTF_8);

    private final TaxReportService taxReportService;
    private final UserIdResolver userIdResolver;

    public TaxReportsController(TaxReportService taxReportService, UserIdResolver userIdResolver) {
        this.taxReportService = taxReportService;
        this.userIdResolver = userIdResolver;
    }

    @GetMapping(ApiPaths.REPORTS_TAX_YEARS)
    public TaxYearOverviewResponse overview(Authentication authentication) {
        return taxReportService.overview(requireAdminUserId(authentication));
    }

    @PostMapping(ApiPaths.REPORTS_SUMMARY)
    public TaxReportSummaryResponse summary(
            Authentication authentication,
            @RequestBody(required = false) @Valid TaxReportFilters filters
    ) {
        return taxReportService.summary(requireAdminUserId(authentication), filters);
    }

    @PostMapping(ApiPaths.REPORTS_EXPORTS)
    public ResponseEntity<byte[]> export(
            Authentication authentication,
            @Valid @RequestBody TaxReportExportRequest request
    ) {
        TaxReportExport export = taxReportService.export(requireAdminUserId(authentication), request);
        return ResponseEntity.ok()
                .contentType(TEXT_CSV_UTF8)
                .header(
                        HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename(export.filename()).build().toString()
                )
                .header("X-Content-Type-Options", "nosniff")
                .cacheControl(CacheControl.noStore())
                .body(export.csv());
    }

    private String requireAdminUserId(Authentication authentication) {
        userIdResolver.requireAdmin(authentication);
        return userIdResolver.requireUserId(authentication);
    }
}

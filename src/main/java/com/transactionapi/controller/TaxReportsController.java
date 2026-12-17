package com.transactionapi.controller;

import com.transactionapi.constants.ApiPaths;
import com.transactionapi.dto.TaxReportExportRequest;
import com.transactionapi.dto.TaxReportFilters;
import com.transactionapi.dto.TaxReportSummaryResponse;
import com.transactionapi.dto.TaxYearOverviewResponse;
import com.transactionapi.security.UserIdResolver;
import com.transactionapi.service.TaxReportReader;
import com.transactionapi.service.TaxReportService;
import com.transactionapi.service.TaxReportService.TaxReportExport;
import com.transactionapi.service.UserService;
import jakarta.validation.Valid;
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
 * Tax reports over the caller's own trades. The overview is free; summaries and exports need a PAID tax
 * year pass for the year, except for admins, who read every year and all-years reports.
 */
@RestController
public class TaxReportsController {

    private final TaxReportService taxReportService;
    private final UserIdResolver userIdResolver;
    private final UserService userService;

    public TaxReportsController(
            TaxReportService taxReportService,
            UserIdResolver userIdResolver,
            UserService userService
    ) {
        this.taxReportService = taxReportService;
        this.userIdResolver = userIdResolver;
        this.userService = userService;
    }

    @GetMapping(ApiPaths.REPORTS_TAX_YEARS)
    public TaxYearOverviewResponse overview(Authentication authentication) {
        return taxReportService.overview(resolveReader(authentication));
    }

    @PostMapping(ApiPaths.REPORTS_SUMMARY)
    public TaxReportSummaryResponse summary(
            Authentication authentication,
            @RequestBody(required = false) @Valid TaxReportFilters filters
    ) {
        return taxReportService.summary(resolveReader(authentication), filters);
    }

    @PostMapping(ApiPaths.REPORTS_EXPORTS)
    public ResponseEntity<byte[]> export(
            Authentication authentication,
            @Valid @RequestBody TaxReportExportRequest request
    ) {
        TaxReportExport export = taxReportService.export(resolveReader(authentication), request);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(request.reportType().format().contentType()))
                .header(
                        HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename(export.filename()).build().toString()
                )
                .header("X-Content-Type-Options", "nosniff")
                .cacheControl(CacheControl.noStore())
                .body(export.content());
    }

    private TaxReportReader resolveReader(Authentication authentication) {
        String authId = userIdResolver.requireUserId(authentication);
        return new TaxReportReader(
                userService.getOrCreateUser(authId, userIdResolver.resolveEmail(authentication)),
                userIdResolver.isAdmin(authentication)
        );
    }
}

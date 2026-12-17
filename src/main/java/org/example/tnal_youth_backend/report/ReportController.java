package org.example.tnal_youth_backend.report;

import lombok.RequiredArgsConstructor;
import org.example.tnal_youth_backend.common.response.ApiResponse;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;

/*
 * Downloadable reports filled into the association's own Excel/Word
 * templates. Who may ask for what is decided in each service (a branch the
 * caller cannot access is refused there).
 */
@RestController
@RequestMapping("/api/reports")
@RequiredArgsConstructor
public class ReportController {

    private static final MediaType XLSX = MediaType.parseMediaType(
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    );

    private final MemberRegisterReportService memberRegisterReportService;
    private final NationalSummaryReportService nationalSummaryReportService;
    private final BranchReportService branchReportService;
    private final BranchTableReportService branchTableReportService;
    private final MemberTableReportService memberTableReportService;
    private final FinanceTableReportService financeTableReportService;
    private final PersonalExpenseReportService personalExpenseReportService;
    private final ActivityTableReportService activityTableReportService;

    // The whole-country summary: administrators, and the central branch on
    // "all branches" (the service refuses anyone who does not read every
    // branch).
    @GetMapping("/national-summary")
    @PreAuthorize("hasAnyRole('ADMIN','SECRETARY','BRANCH_LEADER','VIEWER')")
    public ResponseEntity<byte[]> nationalSummary() {
        NationalSummaryReportService.SummaryFile file =
                nationalSummaryReportService.build();

        return ResponseEntity.ok()
                .contentType(XLSX)
                .header(
                        HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment()
                                .filename(file.title() + ".xlsx", StandardCharsets.UTF_8)
                                .build()
                                .toString()
                )
                .body(file.content());
    }

    // The same summary for just the chosen branches (the branch list's
    // filter); a POST only because the list of ids can be long.
    @PostMapping("/national-summary")
    @PreAuthorize("hasAnyRole('ADMIN','SECRETARY','BRANCH_LEADER','VIEWER')")
    public ResponseEntity<byte[]> nationalSummaryForBranches(
            @RequestBody BranchesRequest request
    ) {
        NationalSummaryReportService.SummaryFile file =
                nationalSummaryReportService.build(
                        request.branchIds() == null
                                ? null
                                : new HashSet<>(request.branchIds()),
                        request.scopeBranchId()
                );

        return ResponseEntity.ok()
                .contentType(XLSX)
                .header(
                        HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment()
                                .filename(file.title() + ".xlsx", StandardCharsets.UTF_8)
                                .build()
                                .toString()
                )
                .body(file.content());
    }

    // scopeBranchId: the province/district/commune the list was narrowed to,
    // named in the sheet's heading (optional).
    public record BranchesRequest(List<Long> branchIds, Long scopeBranchId) {
    }

    // The Word branch report (see BranchReportService): the branch's own
    // staff and anyone who can open the branch; the service decides what the
    // caller's file contains.
    @GetMapping("/branch-report")
    @PreAuthorize("hasAnyRole('ADMIN','SECRETARY','BRANCH_LEADER','VIEWER')")
    public ResponseEntity<byte[]> branchReport(
            @RequestParam Long branchId,
            @RequestParam(required = false) Integer year
    ) {
        BranchReportService.ReportFile file =
                branchReportService.build(branchId, year);

        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(
                        "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
                ))
                .header(
                        HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment()
                                .filename(file.title() + ".docx", StandardCharsets.UTF_8)
                                .build()
                                .toString()
                )
                .body(file.content());
    }

    // The Report > Branches table (JSON, every matching branch). The level
    // and the province / district / commune only narrow it; with none given
    // it is every branch the caller may read.
    @GetMapping("/branches/table")
    @PreAuthorize("hasAnyRole('ADMIN','SECRETARY','BRANCH_LEADER','VIEWER')")
    public ApiResponse<BranchTableReportService.BranchTable> branchTable(
            @RequestParam(required = false) Long areaBranchId,
            @RequestParam(required = false) String areaMode,
            @RequestParam(required = false) String search
    ) {
        return ApiResponse.ok(
                branchTableReportService.build(
                        areaBranchId,
                        areaMode,
                        search
                )
        );
    }

    // The same table as an Excel file, named after the filters, with who
    // generated it and when at the end.
    @GetMapping("/branches/table/download")
    @PreAuthorize("hasAnyRole('ADMIN','SECRETARY','BRANCH_LEADER','VIEWER')")
    public ResponseEntity<byte[]> branchTableDownload(
            @RequestParam(required = false) Long areaBranchId,
            @RequestParam(required = false) String areaMode,
            @RequestParam(required = false) String search,
            @RequestParam(required = false, defaultValue = "km") String lang
    ) {
        BranchTableReportService.ExcelFile file =
                branchTableReportService.download(
                        areaBranchId,
                        areaMode,
                        search,
                        lang
                );

        return ResponseEntity.ok()
                .contentType(XLSX)
                .header(
                        HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment()
                                .filename(file.fileName(), StandardCharsets.UTF_8)
                                .build()
                                .toString()
                )
                .body(file.content());
    }

    // The Report > Members table (JSON, every matching member). areaMode is
    // "branch" (that branch) or "level" (that branch and everything under it).
    @GetMapping("/members/table")
    @PreAuthorize("hasAnyRole('ADMIN','SECRETARY','BRANCH_LEADER','VIEWER')")
    public ApiResponse<MemberTableReportService.MemberTable> memberTable(
            @RequestParam(required = false) String search,
            @RequestParam(required = false) Long areaBranchId,
            @RequestParam(required = false) String areaMode,
            @RequestParam(required = false) Integer positionId,
            @RequestParam(required = false) String gender,
            @RequestParam(required = false) Boolean canElect,
            @RequestParam(required = false) Boolean under18,
            @RequestParam(required = false) Integer statusId
    ) {
        return ApiResponse.ok(
                memberTableReportService.build(
                        new MemberTableReportService.Filters(
                                search,
                                areaBranchId,
                                areaMode,
                                positionId,
                                gender,
                                canElect,
                                under18,
                                statusId
                        )
                )
        );
    }

    // The same members as an Excel file named after the filters.
    @GetMapping("/members/table/download")
    @PreAuthorize("hasAnyRole('ADMIN','SECRETARY','BRANCH_LEADER','VIEWER')")
    public ResponseEntity<byte[]> memberTableDownload(
            @RequestParam(required = false) String search,
            @RequestParam(required = false) Long areaBranchId,
            @RequestParam(required = false) String areaMode,
            @RequestParam(required = false) Integer positionId,
            @RequestParam(required = false) String gender,
            @RequestParam(required = false) Boolean canElect,
            @RequestParam(required = false) Boolean under18,
            @RequestParam(required = false) Integer statusId,
            @RequestParam(required = false, defaultValue = "km") String lang
    ) {
        MemberTableReportService.ExcelFile file =
                memberTableReportService.download(
                        new MemberTableReportService.Filters(
                                search,
                                areaBranchId,
                                areaMode,
                                positionId,
                                gender,
                                canElect,
                                under18,
                                statusId
                        ),
                        lang
                );

        return ResponseEntity.ok()
                .contentType(XLSX)
                .header(
                        HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment()
                                .filename(file.fileName(), StandardCharsets.UTF_8)
                                .build()
                                .toString()
                )
                .body(file.content());
    }

    // The Report > Finance table: one row per branch for one kind of donation
    // (kind = monthly | activity | sponsor), with the date range narrowing it.
    @GetMapping("/finance/table")
    @PreAuthorize("hasAnyRole('ADMIN','SECRETARY','BRANCH_LEADER','VIEWER')")
    public ApiResponse<FinanceTableReportService.FinanceTable> financeTable(
            @RequestParam(required = false) String kind,
            @RequestParam(required = false) Long areaBranchId,
            @RequestParam(required = false) String areaMode,
            @RequestParam(required = false) String search,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateFrom,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateTo
    ) {
        return ApiResponse.ok(
                financeTableReportService.build(
                        new FinanceTableReportService.Filters(
                                kind, areaBranchId, areaMode,
                                search, dateFrom, dateTo
                        )
                )
        );
    }

    @GetMapping("/finance/table/download")
    @PreAuthorize("hasAnyRole('ADMIN','SECRETARY','BRANCH_LEADER','VIEWER')")
    public ResponseEntity<byte[]> financeTableDownload(
            @RequestParam(required = false) String kind,
            @RequestParam(required = false) Long areaBranchId,
            @RequestParam(required = false) String areaMode,
            @RequestParam(required = false) String search,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateFrom,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateTo,
            @RequestParam(required = false, defaultValue = "km") String lang
    ) {
        FinanceTableReportService.ExcelFile file =
                financeTableReportService.download(
                        new FinanceTableReportService.Filters(
                                kind, areaBranchId, areaMode,
                                search, dateFrom, dateTo
                        ),
                        lang
                );

        return excel(file.fileName(), file.content());
    }

    // The Report > Finance "individual expense" table: one row per person.
    @GetMapping("/finance/personal")
    @PreAuthorize("hasAnyRole('ADMIN','SECRETARY','BRANCH_LEADER','VIEWER')")
    public ApiResponse<PersonalExpenseReportService.PersonalExpenseTable> personalExpenseTable(
            @RequestParam(required = false) Long areaBranchId,
            @RequestParam(required = false) String areaMode,
            @RequestParam(required = false) String search,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateFrom,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateTo
    ) {
        return ApiResponse.ok(
                personalExpenseReportService.build(
                        new PersonalExpenseReportService.Filters(
                                areaBranchId, areaMode, search, dateFrom, dateTo
                        )
                )
        );
    }

    @GetMapping("/finance/personal/download")
    @PreAuthorize("hasAnyRole('ADMIN','SECRETARY','BRANCH_LEADER','VIEWER')")
    public ResponseEntity<byte[]> personalExpenseDownload(
            @RequestParam(required = false) Long areaBranchId,
            @RequestParam(required = false) String areaMode,
            @RequestParam(required = false) String search,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateFrom,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateTo,
            @RequestParam(required = false, defaultValue = "km") String lang
    ) {
        PersonalExpenseReportService.ExcelFile file =
                personalExpenseReportService.download(
                        new PersonalExpenseReportService.Filters(
                                areaBranchId, areaMode, search, dateFrom, dateTo
                        ),
                        lang
                );

        return excel(file.fileName(), file.content());
    }

    // The Report > Activities table: one row per activity.
    @GetMapping("/activities/table")
    @PreAuthorize("hasAnyRole('ADMIN','SECRETARY','BRANCH_LEADER','VIEWER')")
    public ApiResponse<ActivityTableReportService.ActivityTable> activityTable(
            @RequestParam(required = false) String search,
            @RequestParam(required = false) Integer typeId,
            @RequestParam(required = false) Integer sectorId,
            @RequestParam(required = false) Long areaBranchId,
            @RequestParam(required = false) String areaMode,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateFrom,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateTo
    ) {
        return ApiResponse.ok(
                activityTableReportService.build(
                        new ActivityTableReportService.Filters(
                                search, typeId, sectorId, areaBranchId, areaMode, dateFrom, dateTo
                        )
                )
        );
    }

    @GetMapping("/activities/table/download")
    @PreAuthorize("hasAnyRole('ADMIN','SECRETARY','BRANCH_LEADER','VIEWER')")
    public ResponseEntity<byte[]> activityTableDownload(
            @RequestParam(required = false) String search,
            @RequestParam(required = false) Integer typeId,
            @RequestParam(required = false) Integer sectorId,
            @RequestParam(required = false) Long areaBranchId,
            @RequestParam(required = false) String areaMode,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateFrom,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateTo,
            @RequestParam(required = false, defaultValue = "km") String lang
    ) {
        ActivityTableReportService.ExcelFile file =
                activityTableReportService.download(
                        new ActivityTableReportService.Filters(
                                search, typeId, sectorId, areaBranchId, areaMode, dateFrom, dateTo
                        ),
                        lang
                );

        return excel(file.fileName(), file.content());
    }

    private static ResponseEntity<byte[]> excel(String fileName, byte[] content) {
        return ResponseEntity.ok()
                .contentType(XLSX)
                .header(
                        HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment()
                                .filename(fileName, StandardCharsets.UTF_8)
                                .build()
                                .toString()
                )
                .body(content);
    }

    @GetMapping("/member-register")
    @PreAuthorize("hasAnyRole('ADMIN','SECRETARY','BRANCH_LEADER','VIEWER')")
    public ResponseEntity<byte[]> memberRegister(
            @RequestParam(required = false) Long branchId
    ) {
        return registerResponse(
                memberRegisterReportService.build(branchId, null)
        );
    }

    /**
     * The register for a filtered member list: the same file, but only the
     * members whose ids are sent (the rows still have to be inside the
     * caller's branch scope, so an id from elsewhere adds nothing).
     */
    @PostMapping("/member-register")
    @PreAuthorize("hasAnyRole('ADMIN','SECRETARY','BRANCH_LEADER','VIEWER')")
    public ResponseEntity<byte[]> memberRegisterForMembers(
            @RequestBody MemberRegisterRequest request
    ) {
        return registerResponse(
                memberRegisterReportService.build(
                        request.branchId(),
                        request.memberIds() == null
                                ? null
                                : new HashSet<>(request.memberIds())
                )
        );
    }

    public record MemberRegisterRequest(Long branchId, List<Long> memberIds) {
    }

    private ResponseEntity<byte[]> registerResponse(
            MemberRegisterReportService.RegisterFile file
    ) {
        return ResponseEntity.ok()
                .contentType(XLSX)
                .header(
                        HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment()
                                .filename(file.title() + ".xlsx", StandardCharsets.UTF_8)
                                .build()
                                .toString()
                )
                .body(file.content());
    }
}

package org.example.tnal_youth_backend.report;

import lombok.RequiredArgsConstructor;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.example.tnal_youth_backend.authentication.model.entity.User;
import org.example.tnal_youth_backend.authentication.model.enums.UserRole;
import org.example.tnal_youth_backend.authentication.security.SecurityUtil;
import org.example.tnal_youth_backend.common.exception.BusinessException;
import org.example.tnal_youth_backend.report.ReportExcelSupport.Styles;
import org.example.tnal_youth_backend.security.StaffBranchScopeService;
import org.example.tnal_youth_backend.security.ViewerAccessService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.example.tnal_youth_backend.report.ReportExcelSupport.dateRange;
import static org.example.tnal_youth_backend.report.ReportExcelSupport.fileName;
import static org.example.tnal_youth_backend.report.ReportExcelSupport.finish;
import static org.example.tnal_youth_backend.report.ReportExcelSupport.generatedLine;
import static org.example.tnal_youth_backend.report.ReportExcelSupport.pick;
import static org.example.tnal_youth_backend.report.ReportExcelSupport.put;
import static org.example.tnal_youth_backend.report.ReportExcelSupport.sqlDate;
import static org.example.tnal_youth_backend.report.ReportExcelSupport.writeHeaderRow;
import static org.example.tnal_youth_backend.report.ReportExcelSupport.writeHeading;

/*
 * The Report > Finance "individual expense" table: one row per person who has
 * recorded personal expenses (money spent out of their own pocket), with how
 * many they recorded and the riel and dollar totals. Riel and dollars are
 * never converted into each other, as on the expense pages.
 *
 * - The date filter is the day each expense was spent.
 * - Each expense belongs to the branch it was recorded under, so a person
 *   with expenses under two branches has a row for each.
 * - An administrator or viewer reads everyone; a secretary or branch leader
 *   only the people of their own branches. This is the same reach as the
 *   people list on the personal-expense page.
 */
@Service
@RequiredArgsConstructor
public class PersonalExpenseReportService {

    public record Filters(
            Long areaBranchId,
            String areaMode,
            String search,
            LocalDate dateFrom,
            LocalDate dateTo
    ) {
    }

    public record Row(
            Long userId,
            String nameKm,
            String nameEn,
            Long branchId,
            String branchNameKm,
            String branchNameEn,
            long count,
            BigDecimal totalKhr,
            BigDecimal totalUsd
    ) {
    }

    public record Totals(
            long people,
            long count,
            BigDecimal totalKhr,
            BigDecimal totalUsd
    ) {
    }

    public record PersonalExpenseTable(List<Row> items, Totals totals) {
    }

    public record ExcelFile(byte[] content, String fileName) {
    }

    private static final String SQL = """
            SELECT u.id,
                   u.full_name_km,
                   u.full_name_en,
                   e.branch_id,
                   b.name_km AS branch_name_km,
                   b.name_en AS branch_name_en,
                   COUNT(e.id) AS expense_count,
                   COALESCE(SUM(e.amount_khr), 0) AS total_khr,
                   COALESCE(SUM(e.amount_usd), 0) AS total_usd
            FROM personal_expenses e
            JOIN users u ON u.id = e.user_id
            LEFT JOIN branches b ON b.id = e.branch_id
            WHERE u.status <> 'DELETED'
              AND (CAST(:dateFrom AS date) IS NULL OR e.spent_on >= CAST(:dateFrom AS date))
              AND (CAST(:dateTo AS date) IS NULL OR e.spent_on <= CAST(:dateTo AS date))
              AND (CAST(:search AS text) IS NULL
                   OR LOWER(COALESCE(u.full_name_km, '')) LIKE LOWER(CONCAT('%%', CAST(:search AS text), '%%'))
                   OR LOWER(COALESCE(u.full_name_en, '')) LIKE LOWER(CONCAT('%%', CAST(:search AS text), '%%')))
              %1$s
              %2$s
            GROUP BY u.id, u.full_name_km, u.full_name_en, e.branch_id, b.name_km, b.name_en
            ORDER BY u.full_name_km, u.id, b.name_km
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final ViewerAccessService viewerAccessService;
    private final StaffBranchScopeService staffBranchScopeService;

    @Transactional(readOnly = true)
    public PersonalExpenseTable build(Filters filters) {
        User user = SecurityUtil.getCurrentUser();
        UserRole role = viewerAccessService.effectiveReadRole(user);

        MapSqlParameterSource parameters = new MapSqlParameterSource()
                .addValue("search", filters.search() == null || filters.search().isBlank()
                        ? null : filters.search().trim())
                .addValue("dateFrom", sqlDate(filters.dateFrom()))
                .addValue("dateTo", sqlDate(filters.dateTo()));

        String scope = "";

        if (role == UserRole.ADMIN) {
            // Everyone.
        } else if (role == UserRole.SECRETARY || role == UserRole.BRANCH_LEADER) {
            Set<Long> branchIds = staffBranchScopeService.staffBranchIds(user);

            if (branchIds.isEmpty()) {
                return new PersonalExpenseTable(List.of(), totals(List.of()));
            }

            scope = "AND b.id IN (:scopeIds)";
            parameters.addValue("scopeIds", branchIds);
        } else {
            throw new BusinessException(
                    "REPORT_FORBIDDEN",
                    "You do not have access to this report",
                    HttpStatus.FORBIDDEN
            );
        }

        List<Row> rows = jdbc.query(
                SQL.formatted(
                        scope,
                        ReportAreaFilter.sql(jdbc, filters.areaBranchId(), filters.areaMode(), parameters, "b")
                ),
                parameters,
                (rs, rowNum) -> new Row(
                        rs.getLong("id"),
                        rs.getString("full_name_km"),
                        rs.getString("full_name_en"),
                        (Long) rs.getObject("branch_id", Long.class),
                        rs.getString("branch_name_km"),
                        rs.getString("branch_name_en"),
                        rs.getLong("expense_count"),
                        rs.getBigDecimal("total_khr"),
                        rs.getBigDecimal("total_usd")
                )
        );

        return new PersonalExpenseTable(rows, totals(rows));
    }

    private static Totals totals(List<Row> rows) {
        long count = 0;
        BigDecimal khr = BigDecimal.ZERO;
        BigDecimal usd = BigDecimal.ZERO;
        Set<Long> people = new HashSet<>();

        for (Row row : rows) {
            people.add(row.userId());
            count += row.count();
            khr = khr.add(row.totalKhr());
            usd = usd.add(row.totalUsd());
        }

        return new Totals(people.size(), count, khr, usd);
    }

    // ----------------------------------------------------------------
    // Excel download
    // ----------------------------------------------------------------

    @Transactional(readOnly = true)
    public ExcelFile download(Filters filters, String lang) {
        boolean english = "en".equalsIgnoreCase(lang);

        PersonalExpenseTable table = build(filters);

        List<String> names = new ArrayList<>();
        List<String> labelled = new ArrayList<>();

        if (filters.search() != null && !filters.search().isBlank()) {
            names.add(filters.search().trim());
            labelled.add((english ? "Name: " : "ឈ្មោះ៖ ") + filters.search().trim());
        }

        String area = ReportAreaFilter.name(jdbc, filters.areaBranchId(), filters.areaMode(), english);

        if (!area.isBlank()) {
            names.add(area);
            labelled.add((english ? "Branch: " : "សាខា៖ ") + area);
        }

        String range = dateRange(filters.dateFrom(), filters.dateTo(), english);

        if (!range.isBlank()) {
            names.add(range);
            labelled.add((english ? "Date: " : "កាលបរិច្ឆេទ៖ ") + range);
        }

        String reportName = english
                ? "Individual expense report"
                : "របាយការណ៍ចំណាយផ្ទាល់ខ្លួន";
        String heading = names.isEmpty() ? reportName : reportName + " - " + String.join(" - ", names);
        String filterLine = String.join("   |   ", labelled);

        String generated = generatedLine(SecurityUtil.getCurrentUser(), english);

        return new ExcelFile(
                workbook(table, heading, filterLine, generated, english),
                fileName(reportName, names)
        );
    }

    private byte[] workbook(
            PersonalExpenseTable table,
            String heading,
            String filterLine,
            String generated,
            boolean english
    ) {
        String[] headers = english
                ? new String[]{"No.", "Name", "Branch", "Expenses", "Expend (riel)", "Expend ($)"}
                : new String[]{"ល.រ", "ឈ្មោះ", "សាខា", "ចំនួនចំណាយ", "ចំណាយ (រៀល)", "ចំណាយ (ដុល្លារ)"};

        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            XSSFSheet sheet = workbook.createSheet(english ? "Individual expense" : "ចំណាយផ្ទាល់ខ្លួន");
            Styles styles = new Styles(workbook);

            int last = headers.length - 1;
            int headerIndex = writeHeading(sheet, styles, heading, filterLine, generated, last);

            writeHeaderRow(sheet, styles, headerIndex, headers);

            int rowIndex = headerIndex + 1;
            int number = 1;

            for (Row row : table.items()) {
                boolean pale = number % 2 == 0;

                org.apache.poi.ss.usermodel.Row line = sheet.createRow(rowIndex++);
                line.setHeightInPoints(24);

                put(line, 0, number++, styles.centre(pale));
                put(line, 1, pick(english, row.nameKm(), row.nameEn()), styles.text(pale));
                put(line, 2, pick(english, row.branchNameKm(), row.branchNameEn()), styles.centre(pale));
                put(line, 3, row.count(), styles.centre(pale));
                put(line, 4, row.totalKhr(), styles.khr(pale));
                put(line, 5, row.totalUsd(), styles.usd(pale));
            }

            Totals totals = table.totals();
            org.apache.poi.ss.usermodel.Row total = sheet.createRow(rowIndex);
            total.setHeightInPoints(28);

            put(total, 0, (english ? "Total people: " : "សរុបបុគ្គល៖ ") + totals.people(), styles.total);
            put(total, 1, "", styles.total);
            put(total, 2, "", styles.total);
            put(total, 3, totals.count(), styles.total);
            put(total, 4, totals.totalKhr(), styles.totalKhr);
            put(total, 5, totals.totalUsd(), styles.totalUsd);

            sheet.addMergedRegion(new org.apache.poi.ss.util.CellRangeAddress(rowIndex, rowIndex, 0, 2));

            finish(sheet, new int[]{7, 34, 28, 16, 20, 20}, headerIndex);

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            workbook.write(out);

            return out.toByteArray();
        } catch (IOException exception) {
            throw new BusinessException(
                    "REPORT_FILE_FAILED",
                    "The report file could not be generated",
                    HttpStatus.INTERNAL_SERVER_ERROR
            );
        }
    }
}

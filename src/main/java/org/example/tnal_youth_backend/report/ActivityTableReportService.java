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
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.example.tnal_youth_backend.report.ReportExcelSupport.dateRange;
import static org.example.tnal_youth_backend.report.ReportExcelSupport.fileName;
import static org.example.tnal_youth_backend.report.ReportExcelSupport.finish;
import static org.example.tnal_youth_backend.report.ReportExcelSupport.generatedLine;
import static org.example.tnal_youth_backend.report.ReportExcelSupport.lookup;
import static org.example.tnal_youth_backend.report.ReportExcelSupport.pick;
import static org.example.tnal_youth_backend.report.ReportExcelSupport.put;
import static org.example.tnal_youth_backend.report.ReportExcelSupport.sqlDate;
import static org.example.tnal_youth_backend.report.ReportExcelSupport.writeHeaderRow;
import static org.example.tnal_youth_backend.report.ReportExcelSupport.writeHeading;

/*
 * The Report > Activities table: one row per activity with its type, field,
 * dates, how many members were marked present, and what was spent on it.
 *
 * - Drafts and cancelled activities are left out: they did not happen.
 * - "Attended" counts members whose attendance status is PRESENT.
 * - Spending is everything recorded as an expense on the activity (riel,
 *   dollars, and the dollar total the expense was stored with).
 * - The date filter is on the day the activity starts (Cambodia time).
 * - Administrators and viewers read every activity; a secretary or branch
 *   leader reads the activities their branches host or have accepted an
 *   invitation to.
 *
 * Every matching row is returned, not a page, so the totals cover the whole
 * filter and the screen pages the rows itself.
 */
@Service
@RequiredArgsConstructor
public class ActivityTableReportService {

    public record Filters(
            String search,
            Integer typeId,
            Integer sectorId,
            Long areaBranchId,
            String areaMode,
            LocalDate dateFrom,
            LocalDate dateTo
    ) {
    }

    public record Row(
            Long id,
            String titleKm,
            String titleEn,
            String branchNameKm,
            String branchNameEn,
            String typeKm,
            String typeEn,
            String sectorKm,
            String sectorEn,
            LocalDate startDate,
            LocalDate endDate,
            long attended,
            BigDecimal spendKhr,
            BigDecimal spendUsd,
            BigDecimal spendTotalUsd
    ) {
    }

    public record Totals(
            long activities,
            long attended,
            BigDecimal spendKhr,
            BigDecimal spendUsd,
            BigDecimal spendTotalUsd
    ) {
    }

    public record ActivityTable(List<Row> items, Totals totals) {
    }

    public record ExcelFile(byte[] content, String fileName) {
    }

    private static final String SQL = """
            SELECT a.id,
                   a.title_km,
                   a.title_en,
                   b.name_km AS branch_name_km,
                   b.name_en AS branch_name_en,
                   t.label_km AS type_km,
                   t.label_en AS type_en,
                   sc.label_km AS sector_km,
                   sc.label_en AS sector_en,
                   (a.starts_at AT TIME ZONE 'Asia/Phnom_Penh')::date AS start_date,
                   (a.ends_at AT TIME ZONE 'Asia/Phnom_Penh')::date AS end_date,
                   (SELECT COUNT(*)
                    FROM activity_participants ap
                    JOIN attendance_statuses ats ON ats.id = ap.attendance_status_id
                    WHERE ap.activity_id = a.id
                      AND ats.code = 'PRESENT') AS attended,
                   COALESCE(ex.khr, 0) AS spend_khr,
                   COALESCE(ex.usd, 0) AS spend_usd,
                   COALESCE(ex.total, 0) AS spend_total_usd
            FROM activities a
            JOIN branches b ON b.id = a.branch_id
            JOIN activity_types t ON t.id = a.type_id
            JOIN activity_sectors sc ON sc.id = a.sector_id
            JOIN activity_statuses st ON st.id = a.status_id
            LEFT JOIN LATERAL (
                SELECT SUM(e.amount_khr) AS khr,
                       SUM(e.amount_usd) AS usd,
                       SUM(e.total_amount_usd) AS total
                FROM activity_expenses e
                WHERE e.activity_id = a.id
            ) ex ON TRUE
            WHERE st.code NOT IN ('DRAFT', 'CANCELLED')
              AND (
                  CAST(:search AS text) IS NULL
                  OR LOWER(a.title_km) LIKE LOWER(CONCAT('%%', CAST(:search AS text), '%%'))
                  OR LOWER(COALESCE(a.title_en, '')) LIKE LOWER(CONCAT('%%', CAST(:search AS text), '%%'))
              )
              AND (CAST(:typeId AS smallint) IS NULL
                   OR a.type_id = CAST(:typeId AS smallint))
              AND (CAST(:sectorId AS smallint) IS NULL
                   OR a.sector_id = CAST(:sectorId AS smallint))
              AND (CAST(:dateFrom AS date) IS NULL
                   OR (a.starts_at AT TIME ZONE 'Asia/Phnom_Penh')::date >= CAST(:dateFrom AS date))
              AND (CAST(:dateTo AS date) IS NULL
                   OR (a.starts_at AT TIME ZONE 'Asia/Phnom_Penh')::date <= CAST(:dateTo AS date))
              %s
            ORDER BY a.starts_at DESC, a.id DESC
            """;

    private static final String SCOPE = """
            AND (
                a.branch_id IN (:scopeIds)
                OR EXISTS (
                    SELECT 1 FROM activity_invited_branches ib
                    WHERE ib.activity_id = a.id
                      AND ib.branch_id IN (:scopeIds)
                      AND ib.invitation_status = 'ACCEPTED'
                )
            )
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final ViewerAccessService viewerAccessService;
    private final StaffBranchScopeService staffBranchScopeService;

    @Transactional(readOnly = true)
    public ActivityTable build(Filters filters) {
        User user = SecurityUtil.getCurrentUser();
        UserRole role = viewerAccessService.effectiveReadRole(user);

        MapSqlParameterSource parameters = new MapSqlParameterSource()
                .addValue("search", blankToNull(filters.search()))
                .addValue("typeId", filters.typeId())
                .addValue("sectorId", filters.sectorId())
                .addValue("dateFrom", sqlDate(filters.dateFrom()))
                .addValue("dateTo", sqlDate(filters.dateTo()));

        String scope = "";

        if (role == UserRole.ADMIN) {
            // Every activity.
        } else if (role == UserRole.SECRETARY || role == UserRole.BRANCH_LEADER) {
            Set<Long> branchIds = staffBranchScopeService.staffBranchIds(user);

            if (branchIds.isEmpty()) {
                return new ActivityTable(List.of(), emptyTotals());
            }

            scope = SCOPE;
            parameters.addValue("scopeIds", branchIds);
        } else {
            throw new BusinessException(
                    "REPORT_FORBIDDEN",
                    "You do not have access to this report",
                    HttpStatus.FORBIDDEN
            );
        }

        List<Row> rows = jdbc.query(
                SQL.formatted(scope + "\n" + ReportAreaFilter.sql(
                        jdbc, filters.areaBranchId(), filters.areaMode(), parameters, "b")),
                parameters,
                (rs, rowNum) -> new Row(
                        rs.getLong("id"),
                        rs.getString("title_km"),
                        rs.getString("title_en"),
                        rs.getString("branch_name_km"),
                        rs.getString("branch_name_en"),
                        rs.getString("type_km"),
                        rs.getString("type_en"),
                        rs.getString("sector_km"),
                        rs.getString("sector_en"),
                        rs.getObject("start_date", LocalDate.class),
                        rs.getObject("end_date", LocalDate.class),
                        rs.getLong("attended"),
                        rs.getBigDecimal("spend_khr"),
                        rs.getBigDecimal("spend_usd"),
                        rs.getBigDecimal("spend_total_usd")
                )
        );

        long attended = 0;
        BigDecimal khr = BigDecimal.ZERO;
        BigDecimal usd = BigDecimal.ZERO;
        BigDecimal total = BigDecimal.ZERO;

        for (Row row : rows) {
            attended += row.attended();
            khr = khr.add(row.spendKhr());
            usd = usd.add(row.spendUsd());
            total = total.add(row.spendTotalUsd());
        }

        return new ActivityTable(
                rows,
                new Totals(rows.size(), attended, khr, usd, total)
        );
    }

    private static Totals emptyTotals() {
        return new Totals(0, 0, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    // ----------------------------------------------------------------
    // Excel download
    // ----------------------------------------------------------------

    /**
     * The same table as an Excel file. The title and the file name say what
     * was filtered, the generated-by line sits under the title, and the table
     * ends with a total row.
     */
    @Transactional(readOnly = true)
    public ExcelFile download(Filters filters, String lang) {
        boolean english = "en".equalsIgnoreCase(lang);

        ActivityTable table = build(filters);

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

        if (filters.typeId() != null) {
            String type = lookup(
                    jdbc,
                    "SELECT label_km, label_en FROM activity_types WHERE id = :id",
                    filters.typeId(),
                    english
            );

            if (!type.isBlank()) {
                names.add(type);
                labelled.add((english ? "Type: " : "ប្រភេទកម្មវិធី៖ ") + type);
            }
        }

        if (filters.sectorId() != null) {
            String sector = lookup(
                    jdbc,
                    "SELECT label_km, label_en FROM activity_sectors WHERE id = :id",
                    filters.sectorId(),
                    english
            );

            if (!sector.isBlank()) {
                names.add(sector);
                labelled.add((english ? "Field: " : "វិស័យ៖ ") + sector);
            }
        }

        String range = dateRange(filters.dateFrom(), filters.dateTo(), english);

        if (!range.isBlank()) {
            names.add(range);
            labelled.add((english ? "Date: " : "កាលបរិច្ឆេទ៖ ") + range);
        }

        String reportName = english ? "Activity report" : "របាយការណ៍សកម្មភាព";
        String heading = names.isEmpty()
                ? reportName
                : reportName + " - " + String.join(" - ", names);
        String filterLine = labelled.isEmpty()
                ? (english ? "All activities" : "សកម្មភាពទាំងអស់")
                : String.join("   |   ", labelled);

        String generated = generatedLine(SecurityUtil.getCurrentUser(), english);

        return new ExcelFile(
                workbook(table, heading, filterLine, generated, english),
                fileName(reportName, names)
        );
    }

    private byte[] workbook(
            ActivityTable table,
            String heading,
            String filterLine,
            String generated,
            boolean english
    ) {
        String[] headers = english
                ? new String[]{"No.", "Activity", "Branch", "Type", "Field", "Date",
                "Attended", "Spent (riel)", "Spent ($)", "Total spent ($)"}
                : new String[]{"ល.រ", "ឈ្មោះសកម្មភាព", "សាខា", "ប្រភេទកម្មវិធី", "វិស័យ",
                "កាលបរិច្ឆេទ", "អ្នកបានចូលរួម", "ចំណាយ (រៀល)", "ចំណាយ (ដុល្លារ)", "ចំណាយសរុប ($)"};

        DateTimeFormatter dateFormat = DateTimeFormatter.ofPattern("dd/MM/yyyy");

        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            XSSFSheet sheet = workbook.createSheet(english ? "Activities" : "សកម្មភាព");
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

                String date = row.startDate() == null ? "-" : row.startDate().format(dateFormat);

                if (row.endDate() != null && !row.endDate().equals(row.startDate())) {
                    date = date + " - " + row.endDate().format(dateFormat);
                }

                put(line, 0, number++, styles.centre(pale));
                put(line, 1, orDash(pick(english, row.titleKm(), row.titleEn())), styles.text(pale));
                put(line, 2, orDash(pick(english, row.branchNameKm(), row.branchNameEn())), styles.text(pale));
                put(line, 3, orDash(pick(english, row.typeKm(), row.typeEn())), styles.text(pale));
                put(line, 4, orDash(pick(english, row.sectorKm(), row.sectorEn())), styles.text(pale));
                put(line, 5, date, styles.centre(pale));
                put(line, 6, row.attended(), styles.centre(pale));
                put(line, 7, row.spendKhr(), styles.khr(pale));
                put(line, 8, row.spendUsd(), styles.usd(pale));
                put(line, 9, row.spendTotalUsd(), styles.usd(pale));
            }

            Totals totals = table.totals();
            org.apache.poi.ss.usermodel.Row total = sheet.createRow(rowIndex);
            total.setHeightInPoints(28);

            put(total, 0, (english ? "Total activities: " : "សរុបសកម្មភាព៖ ") + totals.activities(),
                    styles.total);

            for (int column = 1; column <= 5; column++) {
                put(total, column, "", styles.total);
            }

            put(total, 6, totals.attended(), styles.total);
            put(total, 7, totals.spendKhr(), styles.totalKhr);
            put(total, 8, totals.spendUsd(), styles.totalUsd);
            put(total, 9, totals.spendTotalUsd(), styles.totalUsd);
            sheet.addMergedRegion(new org.apache.poi.ss.util.CellRangeAddress(rowIndex, rowIndex, 0, 5));

            finish(sheet, new int[]{7, 38, 24, 20, 16, 24, 14, 18, 16, 18}, headerIndex);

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

    private static String orDash(String value) {
        return value == null || value.isBlank() ? "-" : value;
    }
}

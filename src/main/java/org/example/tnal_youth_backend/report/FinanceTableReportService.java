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
 * The Report > Finance table: one row per branch with the money it took in
 * for one kind of donation (monthly, activity or sponsor) and, for activity
 * donations, what its activities spent.
 *
 * - Income is the donations of that kind (riel, dollars, and the dollar total
 *   each donation was stored with). Donations tied to a cancelled activity are
 *   left out, as on the dashboard.
 * - A monthly or sponsor donation counts for the branch that recorded it. An
 *   activity donation and an activity expense both count for the branch that
 *   hosts the activity, so a host's income and spending sit on the same row.
 * - Expend is only shown for activity donations: it is what the host branch's
 *   activities spent (cancelled activities left out).
 * - The date filter is the day the donation was paid, or the day the expense
 *   was spent (the day it was recorded when none was given), Cambodia time.
 * - Administrators and viewers read every branch; a secretary or branch
 *   leader only their own.
 *
 * Every matching branch is returned, so the totals cover the whole filter and
 * the screen pages the rows itself.
 */
@Service
@RequiredArgsConstructor
public class FinanceTableReportService {

    public record Filters(
            String kind,
            Short levelId,
            Short provinceId,
            Integer districtId,
            Integer communeId,
            String search,
            LocalDate dateFrom,
            LocalDate dateTo
    ) {
    }

    public record Row(
            Long id,
            String nameKm,
            String nameEn,
            Short levelId,
            long donations,
            BigDecimal incomeKhr,
            BigDecimal incomeUsd,
            BigDecimal incomeTotalUsd,
            BigDecimal expenseKhr,
            BigDecimal expenseUsd,
            BigDecimal expenseTotalUsd,
            BigDecimal balanceUsd
    ) {
    }

    public record Totals(
            long branches,
            long donations,
            BigDecimal incomeKhr,
            BigDecimal incomeUsd,
            BigDecimal incomeTotalUsd,
            BigDecimal expenseKhr,
            BigDecimal expenseUsd,
            BigDecimal expenseTotalUsd,
            BigDecimal balanceUsd
    ) {
    }

    public record FinanceTable(boolean hasExpense, List<Row> items, Totals totals) {
    }

    public record ExcelFile(byte[] content, String fileName) {
    }

    private static final String SQL = """
            SELECT b.id,
                   b.name_km,
                   b.name_en,
                   b.branch_level_id,
                   COALESCE(inc.cnt, 0) AS donations,
                   COALESCE(inc.khr, 0) AS income_khr,
                   COALESCE(inc.usd, 0) AS income_usd,
                   COALESCE(inc.total, 0) AS income_total_usd,
                   COALESCE(ex.khr, 0) AS expense_khr,
                   COALESCE(ex.usd, 0) AS expense_usd,
                   COALESCE(ex.total, 0) AS expense_total_usd
            FROM branches b
            LEFT JOIN LATERAL (
                SELECT COUNT(*) AS cnt,
                       SUM(d.amount_khr) AS khr,
                       SUM(d.amount_usd) AS usd,
                       SUM(d.total_amount_usd) AS total
                FROM donations d
                JOIN donation_types dt ON dt.id = d.donation_type_id
                LEFT JOIN activities da ON da.id = d.activity_id
                LEFT JOIN activity_statuses das ON das.id = da.status_id
                WHERE dt.code = :donationCode
                  AND %1$s
                  AND (d.activity_id IS NULL OR das.code <> 'CANCELLED')
                  AND (CAST(:dateFrom AS date) IS NULL
                       OR (d.paid_at AT TIME ZONE 'Asia/Phnom_Penh')::date >= CAST(:dateFrom AS date))
                  AND (CAST(:dateTo AS date) IS NULL
                       OR (d.paid_at AT TIME ZONE 'Asia/Phnom_Penh')::date <= CAST(:dateTo AS date))
            ) inc ON TRUE
            LEFT JOIN LATERAL (
                %2$s
            ) ex ON TRUE
            WHERE (CAST(:levelId AS smallint) IS NULL
                   OR b.branch_level_id = CAST(:levelId AS smallint))
              AND (CAST(:provinceId AS smallint) IS NULL
                   OR b.province_id = CAST(:provinceId AS smallint))
              AND (CAST(:districtId AS integer) IS NULL
                   OR b.district_id = CAST(:districtId AS integer))
              AND (CAST(:communeId AS integer) IS NULL
                   OR b.commune_id = CAST(:communeId AS integer))
              AND (CAST(:search AS text) IS NULL
                   OR LOWER(b.name_km) LIKE LOWER(CONCAT('%%', CAST(:search AS text), '%%'))
                   OR LOWER(COALESCE(b.name_en, '')) LIKE LOWER(CONCAT('%%', CAST(:search AS text), '%%')))
              %3$s
            ORDER BY b.branch_level_id,
                     b.province_id NULLS FIRST,
                     b.district_id NULLS FIRST,
                     b.commune_id NULLS FIRST,
                     b.name_km
            """;

    // What a branch spent: its hosted activities' expenses.
    private static final String ACTIVITY_EXPENSES = """
            SELECT SUM(e.amount_khr) AS khr,
                   SUM(e.amount_usd) AS usd,
                   SUM(e.total_amount_usd) AS total
            FROM activity_expenses e
            JOIN activities ea ON ea.id = e.activity_id
            JOIN activity_statuses eas ON eas.id = ea.status_id
            WHERE ea.branch_id = b.id
              AND eas.code <> 'CANCELLED'
              AND (CAST(:dateFrom AS date) IS NULL
                   OR COALESCE(e.spent_on, (e.created_at AT TIME ZONE 'Asia/Phnom_Penh')::date)
                      >= CAST(:dateFrom AS date))
              AND (CAST(:dateTo AS date) IS NULL
                   OR COALESCE(e.spent_on, (e.created_at AT TIME ZONE 'Asia/Phnom_Penh')::date)
                      <= CAST(:dateTo AS date))
            """;

    private static final String NO_EXPENSES =
            "SELECT NULL::numeric AS khr, NULL::numeric AS usd, NULL::numeric AS total";

    private final NamedParameterJdbcTemplate jdbc;
    private final ViewerAccessService viewerAccessService;
    private final StaffBranchScopeService staffBranchScopeService;

    private static String donationCode(String kind) {
        if (kind == null) {
            return "MONTHLY_DONATION";
        }

        return switch (kind.trim().toLowerCase()) {
            case "activity" -> "ACTIVITY_DONATION";
            case "sponsor" -> "SPONSOR_DONATION";
            default -> "MONTHLY_DONATION";
        };
    }

    @Transactional(readOnly = true)
    public FinanceTable build(Filters filters) {
        User user = SecurityUtil.getCurrentUser();
        UserRole role = viewerAccessService.effectiveReadRole(user);

        String code = donationCode(filters.kind());
        boolean activity = "ACTIVITY_DONATION".equals(code);

        MapSqlParameterSource parameters = new MapSqlParameterSource()
                .addValue("donationCode", code)
                .addValue("levelId", filters.levelId())
                .addValue("provinceId", filters.provinceId())
                .addValue("districtId", filters.districtId())
                .addValue("communeId", filters.communeId())
                .addValue("search", filters.search() == null || filters.search().isBlank()
                        ? null : filters.search().trim())
                .addValue("dateFrom", sqlDate(filters.dateFrom()))
                .addValue("dateTo", sqlDate(filters.dateTo()));

        String scope = "";

        if (role == UserRole.ADMIN) {
            // Every branch.
        } else if (role == UserRole.SECRETARY || role == UserRole.BRANCH_LEADER) {
            Set<Long> branchIds = staffBranchScopeService.staffBranchIds(user);

            if (branchIds.isEmpty()) {
                return new FinanceTable(activity, List.of(), totals(List.of()));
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

        // Whose income a donation is: an activity donation belongs to the
        // activity's host branch, any other to the branch that recorded it.
        String owner = activity ? "da.branch_id = b.id" : "d.branch_id = b.id";

        List<Row> rows = jdbc.query(
                SQL.formatted(owner, activity ? ACTIVITY_EXPENSES : NO_EXPENSES, scope),
                parameters,
                (rs, rowNum) -> {
                    BigDecimal incomeTotal = rs.getBigDecimal("income_total_usd");
                    BigDecimal expenseTotal = rs.getBigDecimal("expense_total_usd");

                    return new Row(
                            rs.getLong("id"),
                            rs.getString("name_km"),
                            rs.getString("name_en"),
                            rs.getShort("branch_level_id"),
                            rs.getLong("donations"),
                            rs.getBigDecimal("income_khr"),
                            rs.getBigDecimal("income_usd"),
                            incomeTotal,
                            rs.getBigDecimal("expense_khr"),
                            rs.getBigDecimal("expense_usd"),
                            expenseTotal,
                            incomeTotal.subtract(expenseTotal)
                    );
                }
        );

        return new FinanceTable(activity, rows, totals(rows));
    }

    private static Totals totals(List<Row> rows) {
        long donations = 0;
        BigDecimal incomeKhr = BigDecimal.ZERO;
        BigDecimal incomeUsd = BigDecimal.ZERO;
        BigDecimal incomeTotal = BigDecimal.ZERO;
        BigDecimal expenseKhr = BigDecimal.ZERO;
        BigDecimal expenseUsd = BigDecimal.ZERO;
        BigDecimal expenseTotal = BigDecimal.ZERO;

        for (Row row : rows) {
            donations += row.donations();
            incomeKhr = incomeKhr.add(row.incomeKhr());
            incomeUsd = incomeUsd.add(row.incomeUsd());
            incomeTotal = incomeTotal.add(row.incomeTotalUsd());
            expenseKhr = expenseKhr.add(row.expenseKhr());
            expenseUsd = expenseUsd.add(row.expenseUsd());
            expenseTotal = expenseTotal.add(row.expenseTotalUsd());
        }

        return new Totals(
                rows.size(),
                donations,
                incomeKhr,
                incomeUsd,
                incomeTotal,
                expenseKhr,
                expenseUsd,
                expenseTotal,
                incomeTotal.subtract(expenseTotal)
        );
    }

    // ----------------------------------------------------------------
    // Excel download
    // ----------------------------------------------------------------

    /**
     * The same table as an Excel file. The title and the file name say which
     * donations and what was filtered, the generated-by line sits under the
     * title, and the table ends with a total row.
     */
    @Transactional(readOnly = true)
    public ExcelFile download(Filters filters, String lang) {
        boolean english = "en".equalsIgnoreCase(lang);

        FinanceTable table = build(filters);

        String code = donationCode(filters.kind());
        String kindName = switch (code) {
            case "ACTIVITY_DONATION" -> english ? "Activity donations" : "វិភាគទានក្នុងកម្មវិធី";
            case "SPONSOR_DONATION" -> english ? "Sponsor funds" : "ថវិកាឧបត្ថម្ភ";
            default -> english ? "Monthly donations" : "វិភាគទានប្រចាំខែ";
        };

        List<String> names = new ArrayList<>();
        List<String> labelled = new ArrayList<>();

        names.add(kindName);
        labelled.add((english ? "Donations: " : "ប្រភេទ៖ ") + kindName);

        if (filters.search() != null && !filters.search().isBlank()) {
            names.add(filters.search().trim());
            labelled.add((english ? "Branch name: " : "ឈ្មោះសាខា៖ ") + filters.search().trim());
        }

        if (filters.levelId() != null) {
            String level = levelName(filters.levelId(), english);

            names.add(level);
            labelled.add((english ? "Level: " : "កម្រិតសាខា៖ ") + level);
        }

        addName(names, labelled, english ? "Province: " : "ខេត្ត/រាជធានី៖ ",
                "provinces", filters.provinceId(), english);
        addName(names, labelled, english ? "District: " : "ស្រុក/ខណ្ឌ៖ ",
                "districts", filters.districtId(), english);
        addName(names, labelled, english ? "Commune: " : "ឃុំ/សង្កាត់៖ ",
                "communes", filters.communeId(), english);

        String range = dateRange(filters.dateFrom(), filters.dateTo(), english);

        if (!range.isBlank()) {
            names.add(range);
            labelled.add((english ? "Date: " : "កាលបរិច្ឆេទ៖ ") + range);
        }

        String reportName = english ? "Finance report" : "របាយការណ៍ហិរញ្ញវត្ថុ";
        String heading = reportName + " - " + String.join(" - ", names);
        String filterLine = String.join("   |   ", labelled);

        String generated = generatedLine(SecurityUtil.getCurrentUser(), english);

        return new ExcelFile(
                workbook(table, heading, filterLine, generated, english),
                fileName(reportName, names)
        );
    }

    private byte[] workbook(
            FinanceTable table,
            String heading,
            String filterLine,
            String generated,
            boolean english
    ) {
        boolean expense = table.hasExpense();

        List<String> headers = new ArrayList<>(english
                ? List.of("No.", "Branch name", "Branch level", "Donations",
                "Income (riel)", "Income ($)", "Total income ($)")
                : List.of("ល.រ", "ឈ្មោះសាខា", "កម្រិតសាខា", "ចំនួនវិភាគទាន",
                "ចំណូល (រៀល)", "ចំណូល (ដុល្លារ)", "ចំណូលសរុប ($)"));

        if (expense) {
            headers.addAll(english
                    ? List.of("Expend (riel)", "Expend ($)", "Total expend ($)", "Balance ($)")
                    : List.of("ចំណាយ (រៀល)", "ចំណាយ (ដុល្លារ)", "ចំណាយសរុប ($)", "សមតុល្យ ($)"));
        }

        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            XSSFSheet sheet = workbook.createSheet(english ? "Finance" : "ហិរញ្ញវត្ថុ");
            Styles styles = new Styles(workbook);

            int last = headers.size() - 1;
            int headerIndex = writeHeading(sheet, styles, heading, filterLine, generated, last);

            writeHeaderRow(sheet, styles, headerIndex, headers.toArray(new String[0]));

            int rowIndex = headerIndex + 1;
            int number = 1;

            for (Row row : table.items()) {
                boolean pale = number % 2 == 0;

                org.apache.poi.ss.usermodel.Row line = sheet.createRow(rowIndex++);
                line.setHeightInPoints(24);

                put(line, 0, number++, styles.centre(pale));
                put(line, 1, pick(english, row.nameKm(), row.nameEn()), styles.text(pale));
                put(line, 2, levelName(row.levelId(), english), styles.centre(pale));
                put(line, 3, row.donations(), styles.centre(pale));
                put(line, 4, row.incomeKhr(), styles.khr(pale));
                put(line, 5, row.incomeUsd(), styles.usd(pale));
                put(line, 6, row.incomeTotalUsd(), styles.usd(pale));

                if (expense) {
                    put(line, 7, row.expenseKhr(), styles.khr(pale));
                    put(line, 8, row.expenseUsd(), styles.usd(pale));
                    put(line, 9, row.expenseTotalUsd(), styles.usd(pale));
                    put(line, 10, row.balanceUsd(), styles.usd(pale));
                }
            }

            Totals totals = table.totals();
            org.apache.poi.ss.usermodel.Row total = sheet.createRow(rowIndex);
            total.setHeightInPoints(28);

            put(total, 0, (english ? "Total branches: " : "សរុបសាខា៖ ") + totals.branches(), styles.total);
            put(total, 1, "", styles.total);
            put(total, 2, "", styles.total);
            put(total, 3, totals.donations(), styles.total);
            put(total, 4, totals.incomeKhr(), styles.totalKhr);
            put(total, 5, totals.incomeUsd(), styles.totalUsd);
            put(total, 6, totals.incomeTotalUsd(), styles.totalUsd);

            if (expense) {
                put(total, 7, totals.expenseKhr(), styles.totalKhr);
                put(total, 8, totals.expenseUsd(), styles.totalUsd);
                put(total, 9, totals.expenseTotalUsd(), styles.totalUsd);
                put(total, 10, totals.balanceUsd(), styles.totalUsd);
            }

            sheet.addMergedRegion(new org.apache.poi.ss.util.CellRangeAddress(rowIndex, rowIndex, 0, 2));

            int[] widths = expense
                    ? new int[]{7, 32, 24, 14, 18, 16, 18, 18, 16, 18, 16}
                    : new int[]{7, 34, 26, 14, 20, 18, 20};

            finish(sheet, widths, headerIndex);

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

    private static String levelName(Short levelId, boolean english) {
        if (levelId == null) {
            return "-";
        }

        return switch (levelId) {
            case 1 -> english ? "Province branch" : "សាខារាជធានី/ខេត្ត";
            case 2 -> english ? "District branch" : "អនុសាខាខណ្ឌ/ស្រុក";
            case 3 -> english ? "Commune branch" : "អនុសាខាសង្កាត់/ឃុំ";
            case 4 -> english ? "National" : "ថ្នាក់ជាតិ";
            default -> "-";
        };
    }

    // Adds the name of the chosen province / district / commune.
    private void addName(
            List<String> names,
            List<String> labelled,
            String label,
            String table,
            Number id,
            boolean english
    ) {
        if (id == null) {
            return;
        }

        List<String> found = jdbc.query(
                "SELECT name_km, name_en FROM " + table + " WHERE id = :id",
                new MapSqlParameterSource("id", id),
                (rs, rowNum) -> pick(english, rs.getString("name_km"), rs.getString("name_en"))
        );

        if (!found.isEmpty() && !found.get(0).isBlank()) {
            names.add(found.get(0));
            labelled.add(label + found.get(0));
        }
    }
}

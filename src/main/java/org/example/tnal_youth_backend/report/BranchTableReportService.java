package org.example.tnal_youth_backend.report;

import lombok.RequiredArgsConstructor;
import org.example.tnal_youth_backend.authentication.model.entity.User;
import org.example.tnal_youth_backend.authentication.model.enums.UserRole;
import org.example.tnal_youth_backend.authentication.security.SecurityUtil;
import org.example.tnal_youth_backend.common.exception.BusinessException;
import org.example.tnal_youth_backend.security.StaffBranchScopeService;
import org.example.tnal_youth_backend.security.ViewerAccessService;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.example.tnal_youth_backend.report.ReportExcelSupport.fileName;
import static org.example.tnal_youth_backend.report.ReportExcelSupport.finish;
import static org.example.tnal_youth_backend.report.ReportExcelSupport.generatedLine;
import static org.example.tnal_youth_backend.report.ReportExcelSupport.put;
import static org.example.tnal_youth_backend.report.ReportExcelSupport.writeHeaderRow;
import static org.example.tnal_youth_backend.report.ReportExcelSupport.writeHeading;

import org.example.tnal_youth_backend.report.ReportExcelSupport.Styles;

/*
 * The Report > Branches table: one row per branch with its member count, how
 * many of them are women, and whether the branch is registered by law and has
 * a location. The members are counted the same way as the branch list (a
 * member belongs to their branch or serves it as staff; deleted accounts are
 * left out). The caller's own branches limit the rows: administrators (and
 * viewers) read every branch, a secretary or branch leader only theirs.
 *
 * Every matching row is returned, not a page, so the totals cover the whole
 * filter and the screen can page the rows itself.
 */
@Service
@RequiredArgsConstructor
public class BranchTableReportService {

    public record Row(
            Long id,
            String branchCode,
            String nameKm,
            String nameEn,
            Short levelId,
            long totalMembers,
            long femaleMembers,
            Boolean legallyRegistered,
            Boolean hasLocation
    ) {
    }

    public record Totals(
            long branches,
            long totalMembers,
            long femaleMembers,
            long legallyRegistered,
            long hasLocation
    ) {
    }

    public record BranchTable(List<Row> items, Totals totals) {
    }

    public record ExcelFile(byte[] content, String fileName) {
    }

    private static final String MEMBER_OF_BRANCH = """
            (
                m.branch_id = b.id
                OR EXISTS (
                    SELECT 1 FROM branch_staff bs
                    WHERE bs.member_id = m.id
                      AND bs.branch_id = b.id
                      AND bs.ended_on IS NULL
                )
            )
            AND NOT EXISTS (
                SELECT 1 FROM users u
                WHERE u.member_id = m.id
                  AND u.status = 'DELETED'
            )
            """;

    private static final String SQL = """
            SELECT b.id,
                   b.branch_code,
                   b.name_km,
                   b.name_en,
                   b.branch_level_id,
                   b.legally_registered,
                   b.has_location,
                   (SELECT COUNT(*) FROM members m
                    WHERE %1$s) AS total_members,
                   (SELECT COUNT(*) FROM members m
                    WHERE %1$s
                      AND m.gender = 'FEMALE') AS female_members
            FROM branches b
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
              %2$s
            ORDER BY b.branch_level_id,
                     b.province_id NULLS FIRST,
                     b.district_id NULLS FIRST,
                     b.commune_id NULLS FIRST,
                     b.name_km
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final ViewerAccessService viewerAccessService;
    private final StaffBranchScopeService staffBranchScopeService;

    @Transactional(readOnly = true)
    public BranchTable build(
            Short levelId,
            Short provinceId,
            Integer districtId,
            Integer communeId,
            String search
    ) {
        User user = SecurityUtil.getCurrentUser();
        UserRole role = viewerAccessService.effectiveReadRole(user);

        MapSqlParameterSource parameters = new MapSqlParameterSource()
                .addValue("levelId", levelId)
                .addValue("provinceId", provinceId)
                .addValue("districtId", districtId)
                .addValue("communeId", communeId)
                .addValue("search", search == null || search.isBlank() ? null : search.trim());

        String scope = "";

        if (role == UserRole.ADMIN) {
            // Every branch.
        } else if (role == UserRole.SECRETARY || role == UserRole.BRANCH_LEADER) {
            Set<Long> branchIds = staffBranchScopeService.staffBranchIds(user);

            if (branchIds.isEmpty()) {
                return new BranchTable(List.of(), new Totals(0, 0, 0, 0, 0));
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
                SQL.formatted(MEMBER_OF_BRANCH, scope),
                parameters,
                (rs, rowNum) -> new Row(
                        rs.getLong("id"),
                        rs.getString("branch_code"),
                        rs.getString("name_km"),
                        rs.getString("name_en"),
                        rs.getShort("branch_level_id"),
                        rs.getLong("total_members"),
                        rs.getLong("female_members"),
                        (Boolean) rs.getObject("legally_registered"),
                        (Boolean) rs.getObject("has_location")
                )
        );

        long members = 0;
        long female = 0;
        long registered = 0;
        long located = 0;

        for (Row row : rows) {
            members += row.totalMembers();
            female += row.femaleMembers();

            if (Boolean.TRUE.equals(row.legallyRegistered())) {
                registered++;
            }

            if (Boolean.TRUE.equals(row.hasLocation())) {
                located++;
            }
        }

        return new BranchTable(
                rows,
                new Totals(rows.size(), members, female, registered, located)
        );
    }

    // ----------------------------------------------------------------
    // Excel download
    // ----------------------------------------------------------------

    /**
     * The same table as an Excel file. The title and the file name both say
     * what was filtered (the level and the province / district / commune), the
     * generated-by line sits under the title, and a summary follows the table.
     */
    @Transactional(readOnly = true)
    public ExcelFile download(
            Short levelId,
            Short provinceId,
            Integer districtId,
            Integer communeId,
            String search,
            String lang
    ) {
        boolean english = "en".equalsIgnoreCase(lang);

        BranchTable table = build(levelId, provinceId, districtId, communeId, search);

        // names label the file and the title; labelled is the filter line.
        List<String> names = new ArrayList<>();
        List<String> labelled = new ArrayList<>();

        if (search != null && !search.isBlank()) {
            names.add(search.trim());
            labelled.add((english ? "Name: " : "ឈ្មោះ៖ ") + search.trim());
        }

        if (levelId != null) {
            String level = levelName(levelId, english);

            names.add(level);
            labelled.add((english ? "Level: " : "កម្រិតសាខា៖ ") + level);
        }

        addName(names, labelled, english ? "Province: " : "ខេត្ត/រាជធានី៖ ",
                "provinces", provinceId, english);
        addName(names, labelled, english ? "District: " : "ស្រុក/ខណ្ឌ៖ ",
                "districts", districtId, english);
        addName(names, labelled, english ? "Commune: " : "ឃុំ/សង្កាត់៖ ",
                "communes", communeId, english);

        String reportName = english ? "Branch report" : "របាយការណ៍សាខា";
        String heading = names.isEmpty()
                ? reportName
                : reportName + " - " + String.join(" - ", names);
        String filterLine = labelled.isEmpty()
                ? (english ? "All branches" : "សាខាទាំងអស់")
                : String.join("   |   ", labelled);

        String generated = generatedLine(SecurityUtil.getCurrentUser(), english);

        byte[] content = workbook(table, heading, filterLine, generated, english);

        return new ExcelFile(content, fileName(reportName, names));
    }

    private byte[] workbook(
            BranchTable table,
            String heading,
            String filterLine,
            String generated,
            boolean english
    ) {
        String yes = english ? "Yes" : "មាន";
        String no = english ? "No" : "គ្មាន";

        String[] headers = english
                ? new String[]{"No.", "Branch name", "Branch level", "Total members",
                "Female", "Registered by law", "Has location"}
                : new String[]{"ល.រ", "ឈ្មោះសាខា", "កម្រិតសាខា", "សមាជិកសរុប",
                "ស្រី", "រត់ច្បាប់រួច", "មានទីតាំង"};

        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            XSSFSheet sheet = workbook.createSheet(english ? "Branches" : "សាខា");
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
                put(line, 1, english && row.nameEn() != null && !row.nameEn().isBlank()
                        ? row.nameEn() : row.nameKm(), styles.text(pale));
                put(line, 2, levelName(row.levelId(), english), styles.centre(pale));
                put(line, 3, row.totalMembers(), styles.centre(pale));
                put(line, 4, row.femaleMembers(), styles.centre(pale));
                put(line, 5, answer(row.legallyRegistered(), yes, no), styles.centre(pale));
                put(line, 6, answer(row.hasLocation(), yes, no), styles.centre(pale));
            }

            // The total line holds each column's own figure.
            Totals totals = table.totals();
            String ofBranches = " / " + totals.branches();

            org.apache.poi.ss.usermodel.Row total = sheet.createRow(rowIndex);
            total.setHeightInPoints(28);

            put(total, 0, (english ? "Total branches: " : "សរុបសាខា៖ ") + totals.branches()
                    + (english ? "" : " សាខា"), styles.total);
            put(total, 1, "", styles.total);
            put(total, 2, "", styles.total);
            put(total, 3, totals.totalMembers(), styles.total);
            put(total, 4, totals.femaleMembers() + " / " + totals.totalMembers(), styles.total);
            put(total, 5, totals.legallyRegistered() + ofBranches, styles.total);
            put(total, 6, totals.hasLocation() + ofBranches, styles.total);
            sheet.addMergedRegion(new org.apache.poi.ss.util.CellRangeAddress(rowIndex, rowIndex, 0, 2));

            finish(sheet, new int[]{8, 34, 26, 16, 12, 18, 16}, headerIndex);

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

    private static String answer(Boolean value, String yes, String no) {
        if (value == null) {
            return "-";
        }

        return value ? yes : no;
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

    // Adds the name of the chosen province / district / commune, bare to the
    // file name and labelled to the filter line.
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
                (rs, rowNum) -> {
                    String en = rs.getString("name_en");
                    String km = rs.getString("name_km");

                    return english && en != null && !en.isBlank() ? en : km;
                }
        );

        if (!found.isEmpty() && found.get(0) != null) {
            names.add(found.get(0));
            labelled.add(label + found.get(0));
        }
    }
}

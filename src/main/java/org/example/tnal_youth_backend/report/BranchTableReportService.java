package org.example.tnal_youth_backend.report;

import lombok.RequiredArgsConstructor;
import org.example.tnal_youth_backend.authentication.model.entity.User;
import org.example.tnal_youth_backend.authentication.model.enums.UserRole;
import org.example.tnal_youth_backend.authentication.security.SecurityUtil;
import org.example.tnal_youth_backend.common.exception.BusinessException;
import org.example.tnal_youth_backend.security.StaffBranchScopeService;
import org.example.tnal_youth_backend.security.ViewerAccessService;
import org.apache.poi.ss.usermodel.BorderStyle;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.ss.usermodel.VerticalAlignment;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFFont;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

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

    private static final ZoneId CAMBODIA = ZoneId.of("Asia/Phnom_Penh");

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
            Integer communeId
    ) {
        User user = SecurityUtil.getCurrentUser();
        UserRole role = viewerAccessService.effectiveReadRole(user);

        MapSqlParameterSource parameters = new MapSqlParameterSource()
                .addValue("levelId", levelId)
                .addValue("provinceId", provinceId)
                .addValue("districtId", districtId)
                .addValue("communeId", communeId);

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
     * The same table as an Excel file. The file is named after what was
     * filtered (the level and the province / district / commune), the
     * figures end with a total row, and the last line says who generated the
     * file and on what date and time (Cambodia time).
     */
    @Transactional(readOnly = true)
    public ExcelFile download(
            Short levelId,
            Short provinceId,
            Integer districtId,
            Integer communeId,
            String lang
    ) {
        boolean english = "en".equalsIgnoreCase(lang);

        BranchTable table = build(levelId, provinceId, districtId, communeId);

        List<String> filters = new ArrayList<>();

        if (levelId != null) {
            filters.add(levelName(levelId, english));
        }

        addName(filters, "provinces", provinceId, english);
        addName(filters, "districts", districtId, english);
        addName(filters, "communes", communeId, english);

        String title = english ? "Branch report" : "របាយការណ៍សាខា";
        String scope = filters.isEmpty()
                ? (english ? "All branches" : "សាខាទាំងអស់")
                : String.join(" - ", filters);

        User user = SecurityUtil.getCurrentUser();
        String who = displayName(user, english);

        ZonedDateTime now = ZonedDateTime.now(CAMBODIA);
        String date = now.format(DateTimeFormatter.ofPattern("dd/MM/yyyy"));
        String time = now.format(DateTimeFormatter.ofPattern("HH:mm"));

        String generated = english
                ? "Generated by " + who + " on " + date + " at " + time
                : "បង្កើតដោយ " + who + " នៅថ្ងៃទី " + date + " ម៉ោង " + time;

        byte[] content = workbook(table, title, scope, generated, english);

        return new ExcelFile(content, fileName(title, filters));
    }

    private byte[] workbook(
            BranchTable table,
            String title,
            String scope,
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

            XSSFFont bold = workbook.createFont();
            bold.setBold(true);

            XSSFFont heading = workbook.createFont();
            heading.setBold(true);
            heading.setFontHeightInPoints((short) 14);

            CellStyle titleStyle = workbook.createCellStyle();
            titleStyle.setFont(heading);

            CellStyle headerStyle = workbook.createCellStyle();
            headerStyle.setFont(bold);
            headerStyle.setAlignment(HorizontalAlignment.CENTER);
            headerStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            headerStyle.setFillForegroundColor(IndexedColors.GREY_25_PERCENT.getIndex());
            headerStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            borders(headerStyle);

            CellStyle textStyle = workbook.createCellStyle();
            textStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            borders(textStyle);

            CellStyle centreStyle = workbook.createCellStyle();
            centreStyle.setAlignment(HorizontalAlignment.CENTER);
            centreStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            borders(centreStyle);

            CellStyle totalStyle = workbook.createCellStyle();
            totalStyle.setFont(bold);
            totalStyle.setAlignment(HorizontalAlignment.CENTER);
            totalStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            totalStyle.setFillForegroundColor(IndexedColors.LIGHT_YELLOW.getIndex());
            totalStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            borders(totalStyle);

            CellStyle noteStyle = workbook.createCellStyle();
            XSSFFont italic = workbook.createFont();
            italic.setItalic(true);
            noteStyle.setFont(italic);

            int last = headers.length - 1;
            int rowIndex = 0;

            org.apache.poi.ss.usermodel.Row titleRow = sheet.createRow(rowIndex++);
            put(titleRow, 0, title, titleStyle);
            sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, last));

            org.apache.poi.ss.usermodel.Row scopeRow = sheet.createRow(rowIndex++);
            put(scopeRow, 0, scope, null);
            sheet.addMergedRegion(new CellRangeAddress(1, 1, 0, last));

            rowIndex++; // a blank line before the table

            org.apache.poi.ss.usermodel.Row headerRow = sheet.createRow(rowIndex++);
            headerRow.setHeightInPoints(24);

            for (int column = 0; column < headers.length; column++) {
                put(headerRow, column, headers[column], headerStyle);
            }

            int number = 1;

            for (Row row : table.items()) {
                org.apache.poi.ss.usermodel.Row line = sheet.createRow(rowIndex++);

                put(line, 0, number++, centreStyle);
                put(line, 1, english && row.nameEn() != null && !row.nameEn().isBlank()
                        ? row.nameEn() : row.nameKm(), textStyle);
                put(line, 2, levelName(row.levelId(), english), centreStyle);
                put(line, 3, row.totalMembers(), centreStyle);
                put(line, 4, row.femaleMembers(), centreStyle);
                put(line, 5, answer(row.legallyRegistered(), yes, no), centreStyle);
                put(line, 6, answer(row.hasLocation(), yes, no), centreStyle);
            }

            Totals totals = table.totals();
            org.apache.poi.ss.usermodel.Row total = sheet.createRow(rowIndex++);

            put(total, 0, "", totalStyle);
            put(total, 1, english ? "Total" : "សរុប", totalStyle);
            put(total, 2, totals.branches() + (english ? " branches" : " សាខា"), totalStyle);
            put(total, 3, totals.totalMembers(), totalStyle);
            put(total, 4, totals.femaleMembers() + " / " + totals.totalMembers(), totalStyle);
            put(total, 5, totals.legallyRegistered() + " / " + totals.branches(), totalStyle);
            put(total, 6, totals.hasLocation() + " / " + totals.branches(), totalStyle);

            rowIndex++; // a blank line before who generated it

            org.apache.poi.ss.usermodel.Row note = sheet.createRow(rowIndex);
            put(note, 0, generated, noteStyle);
            sheet.addMergedRegion(new CellRangeAddress(rowIndex, rowIndex, 0, last));

            int[] widths = {8, 34, 26, 16, 12, 18, 16};

            for (int column = 0; column < widths.length; column++) {
                sheet.setColumnWidth(column, widths[column] * 256);
            }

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

    private static void borders(CellStyle style) {
        style.setBorderTop(BorderStyle.THIN);
        style.setBorderBottom(BorderStyle.THIN);
        style.setBorderLeft(BorderStyle.THIN);
        style.setBorderRight(BorderStyle.THIN);
    }

    private static void put(
            org.apache.poi.ss.usermodel.Row row,
            int column,
            Object value,
            CellStyle style
    ) {
        Cell cell = row.createCell(column);

        if (value instanceof Number number) {
            cell.setCellValue(number.doubleValue());
        } else {
            cell.setCellValue(value == null ? "" : value.toString());
        }

        if (style != null) {
            cell.setCellStyle(style);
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

    // Adds the name of the chosen province / district / commune.
    private void addName(List<String> into, String table, Number id, boolean english) {
        if (id == null) {
            return;
        }

        List<String> names = jdbc.query(
                "SELECT name_km, name_en FROM " + table + " WHERE id = :id",
                new MapSqlParameterSource("id", id),
                (rs, rowNum) -> {
                    String en = rs.getString("name_en");
                    String km = rs.getString("name_km");

                    return english && en != null && !en.isBlank() ? en : km;
                }
        );

        if (!names.isEmpty() && names.get(0) != null) {
            into.add(names.get(0));
        }
    }

    private static String displayName(User user, boolean english) {
        String km = user.getFullNameKm();
        String en = user.getFullNameEn();

        if (english && en != null && !en.isBlank()) {
            return en;
        }

        if (km != null && !km.isBlank()) {
            return km;
        }

        if (en != null && !en.isBlank()) {
            return en;
        }

        return user.getUsername();
    }

    // "របាយការណ៍សាខា - ខេត្ត - សៀមរាប.xlsx": characters a file name cannot
    // hold become dashes.
    private static String fileName(String title, List<String> filters) {
        List<String> parts = new ArrayList<>();
        parts.add(title);
        parts.addAll(filters);

        String name = String.join(" - ", parts)
                .replaceAll("[\\\\/:*?\"<>|]+", "-")
                .trim();

        return name + ".xlsx";
    }
}

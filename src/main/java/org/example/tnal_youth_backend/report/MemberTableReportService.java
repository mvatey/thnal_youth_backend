package org.example.tnal_youth_backend.report;

import lombok.RequiredArgsConstructor;
import org.apache.poi.ss.usermodel.BorderStyle;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.usermodel.VerticalAlignment;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFColor;
import org.apache.poi.xssf.usermodel.XSSFFont;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.example.tnal_youth_backend.authentication.model.entity.User;
import org.example.tnal_youth_backend.authentication.model.enums.UserRole;
import org.example.tnal_youth_backend.authentication.security.SecurityUtil;
import org.example.tnal_youth_backend.common.exception.BusinessException;
import org.example.tnal_youth_backend.security.StaffBranchScopeService;
import org.example.tnal_youth_backend.security.ViewerAccessService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.example.tnal_youth_backend.report.ReportExcelSupport.fileName;
import static org.example.tnal_youth_backend.report.ReportExcelSupport.generatedLine;
import static org.example.tnal_youth_backend.report.ReportExcelSupport.put;

/*
 * The Report > Members table: the members the filters match, with their
 * branch, position, date of birth and phone, and totals for the cards.
 *
 * It lists members the same way the member list does: a member belongs to
 * their own branch or serves a branch as staff, a deleted account hides its
 * member, and the position is the member's current one in their own branch.
 * The caller's branches limit the rows (administrators and viewers read
 * everyone; a secretary or branch leader only their own branches).
 *
 * Every matching row is returned, not a page, so the totals cover the whole
 * filter and the screen pages the rows itself.
 */
@Service
@RequiredArgsConstructor
public class MemberTableReportService {

    public record Filters(
            String search,
            Long areaBranchId,
            String areaMode,
            Integer positionId,
            String gender,
            Boolean canElect,
            Boolean under18,
            Integer statusId
    ) {
    }

    public record Row(
            Long id,
            String nameKm,
            String nameEn,
            Long branchId,
            String branchNameKm,
            String branchNameEn,
            String positionKm,
            String positionEn,
            LocalDate dateOfBirth,
            String phone,
            String gender,
            Boolean canElect,
            Boolean under18
    ) {
    }

    public record Totals(
            long members,
            long female,
            long canElect,
            long under18
    ) {
    }

    public record MemberTable(List<Row> items, Totals totals) {
    }

    public record ExcelFile(byte[] content, String fileName) {
    }

    private static final Set<String> GENDERS = Set.of("MALE", "FEMALE", "MONK");

    private static final String SQL = """
            SELECT m.id,
                   m.full_name_km,
                   m.full_name_en,
                   m.gender,
                   m.phone,
                   m.date_of_birth,
                   m.registered_voter,
                   (m.date_of_birth > (CURRENT_DATE - INTERVAL '18 years')) AS under_18,
                   b.id AS branch_id,
                   b.name_km AS branch_name_km,
                   b.name_en AS branch_name_en,
                   pos.label_km AS position_label_km,
                   pos.label_en AS position_label_en
            FROM members m
            JOIN branches b ON b.id = m.branch_id
            LEFT JOIN users u ON u.member_id = m.id
            LEFT JOIN LATERAL (
                SELECT p.id, p.label_km, p.label_en
                FROM branch_staff bs2
                JOIN positions p ON p.id = bs2.position_id
                WHERE bs2.member_id = m.id
                  AND bs2.branch_id = m.branch_id
                  AND bs2.ended_on IS NULL
                ORDER BY bs2.is_primary DESC, bs2.started_on DESC, bs2.id DESC
                LIMIT 1
            ) pos ON TRUE
            WHERE (u.status IS NULL OR u.status <> 'DELETED')
              AND (
                  CAST(:search AS text) IS NULL
                  OR LOWER(m.full_name_km) LIKE LOWER(CONCAT('%%', CAST(:search AS text), '%%'))
                  OR LOWER(COALESCE(m.full_name_en, '')) LIKE LOWER(CONCAT('%%', CAST(:search AS text), '%%'))
                  OR LOWER(COALESCE(m.member_no, '')) LIKE LOWER(CONCAT('%%', CAST(:search AS text), '%%'))
                  OR LOWER(COALESCE(m.phone, '')) LIKE LOWER(CONCAT('%%', CAST(:search AS text), '%%'))
              )
              AND (CAST(:positionId AS integer) IS NULL
                   OR pos.id = CAST(:positionId AS integer))
              AND (CAST(:statusId AS integer) IS NULL
                   OR m.status_id = CAST(:statusId AS integer))
              AND (CAST(:gender AS text) IS NULL
                   OR m.gender = CAST(:gender AS text))
              AND (CAST(:canElect AS boolean) IS NULL
                   OR m.registered_voter = CAST(:canElect AS boolean))
              AND (CAST(:under18 AS boolean) IS NULL
                   OR (m.date_of_birth IS NOT NULL
                       AND (m.date_of_birth > (CURRENT_DATE - INTERVAL '18 years'))
                           = CAST(:under18 AS boolean)))
              %s
              %s
            ORDER BY b.name_km, m.full_name_km, m.id
            """;

    private static final String STAFF_OF_BRANCH_IN_SCOPE = """
            AND (
                m.branch_id IN (:scopeIds)
                OR EXISTS (
                    SELECT 1 FROM branch_staff bs
                    WHERE bs.member_id = m.id
                      AND bs.branch_id IN (:scopeIds)
                      AND bs.ended_on IS NULL
                )
            )
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final ViewerAccessService viewerAccessService;
    private final StaffBranchScopeService staffBranchScopeService;

    @Transactional(readOnly = true)
    public MemberTable build(Filters filters) {
        User user = SecurityUtil.getCurrentUser();
        UserRole role = viewerAccessService.effectiveReadRole(user);

        MapSqlParameterSource parameters = new MapSqlParameterSource()
                .addValue("search", blankToNull(filters.search()))
                .addValue("positionId", filters.positionId())
                .addValue("statusId", filters.statusId())
                .addValue("gender", gender(filters.gender()))
                .addValue("canElect", filters.canElect())
                .addValue("under18", filters.under18());

        String scope = "";

        if (role == UserRole.ADMIN) {
            // Every member.
        } else if (role == UserRole.SECRETARY || role == UserRole.BRANCH_LEADER) {
            Set<Long> branchIds = staffBranchScopeService.staffBranchIds(user);

            if (branchIds.isEmpty()) {
                return new MemberTable(List.of(), new Totals(0, 0, 0, 0));
            }

            scope = STAFF_OF_BRANCH_IN_SCOPE;
            parameters.addValue("scopeIds", branchIds);
        } else {
            throw new BusinessException(
                    "REPORT_FORBIDDEN",
                    "You do not have access to this report",
                    HttpStatus.FORBIDDEN
            );
        }

        String area = area(filters, parameters);

        List<Row> rows = jdbc.query(
                SQL.formatted(scope, area),
                parameters,
                (rs, rowNum) -> new Row(
                        rs.getLong("id"),
                        rs.getString("full_name_km"),
                        rs.getString("full_name_en"),
                        rs.getLong("branch_id"),
                        rs.getString("branch_name_km"),
                        rs.getString("branch_name_en"),
                        rs.getString("position_label_km"),
                        rs.getString("position_label_en"),
                        rs.getObject("date_of_birth", LocalDate.class),
                        rs.getString("phone"),
                        rs.getString("gender"),
                        (Boolean) rs.getObject("registered_voter"),
                        (Boolean) rs.getObject("under_18")
                )
        );

        long female = 0;
        long canElect = 0;
        long under18 = 0;

        for (Row row : rows) {
            if ("FEMALE".equals(row.gender())) {
                female++;
            }

            if (Boolean.TRUE.equals(row.canElect())) {
                canElect++;
            }

            if (Boolean.TRUE.equals(row.under18())) {
                under18++;
            }
        }

        return new MemberTable(
                rows,
                new Totals(rows.size(), female, canElect, under18)
        );
    }

    /*
     * The branch / branch-level pick. "branch" is just that branch (its own
     * members and the staff serving it); "level" is that branch plus everything
     * under it: a province branch takes its whole province, a district branch
     * its district, a commune branch only itself.
     */
    private String area(Filters filters, MapSqlParameterSource parameters) {
        Long branchId = filters.areaBranchId();

        if (branchId == null) {
            return "";
        }

        parameters.addValue("areaBranchId", branchId);

        if (!"level".equalsIgnoreCase(filters.areaMode())) {
            return """
                    AND (
                        m.branch_id = :areaBranchId
                        OR EXISTS (
                            SELECT 1 FROM branch_staff bsa
                            WHERE bsa.member_id = m.id
                              AND bsa.branch_id = :areaBranchId
                              AND bsa.ended_on IS NULL
                        )
                    )
                    """;
        }

        List<Object[]> picked = jdbc.query(
                "SELECT branch_level_id, province_id, district_id FROM branches WHERE id = :id",
                new MapSqlParameterSource("id", branchId),
                (rs, rowNum) -> new Object[]{
                        rs.getShort("branch_level_id"),
                        rs.getObject("province_id"),
                        rs.getObject("district_id")
                }
        );

        if (picked.isEmpty()) {
            return "AND FALSE";
        }

        short level = (Short) picked.get(0)[0];
        Object provinceId = picked.get(0)[1];
        Object districtId = picked.get(0)[2];

        if (level == 1 && provinceId != null) {
            parameters.addValue("areaProvinceId", ((Number) provinceId).shortValue());

            return "AND b.province_id = :areaProvinceId";
        }

        if (level == 2 && districtId != null) {
            parameters.addValue("areaDistrictId", ((Number) districtId).intValue());

            return "AND b.district_id = :areaDistrictId";
        }

        return "AND b.id = :areaBranchId";
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String gender(String value) {
        if (value == null) {
            return null;
        }

        String upper = value.trim().toUpperCase();

        return GENDERS.contains(upper) ? upper : null;
    }

    // ----------------------------------------------------------------
    // Excel download
    // ----------------------------------------------------------------

    private static final String BODY_FONT = "Khmer OS Battambang";
    private static final String TITLE_FONT = "Khmer OS Muol Light";

    // Sky blue and navy, with a light zebra and a thin blue-grey grid.
    private static final byte[] NAVY = {(byte) 0x0B, (byte) 0x3C, (byte) 0x5D};
    private static final byte[] SKY = {(byte) 0x9D, (byte) 0xD5, (byte) 0xF0};
    private static final byte[] SKY_PALE = {(byte) 0xEE, (byte) 0xF7, (byte) 0xFC};
    private static final byte[] SKY_TOTAL = {(byte) 0xCF, (byte) 0xE8, (byte) 0xF7};
    private static final byte[] GRID = {(byte) 0x8F, (byte) 0xB8, (byte) 0xD0};
    private static final byte[] MUTED = {(byte) 0x4A, (byte) 0x6A, (byte) 0x80};

    /**
     * The same table as an Excel file. The title and the file name both say
     * what was filtered, the figures end with a total row, and the last line
     * says who generated the file and on what date and time (Cambodia time).
     */
    @Transactional(readOnly = true)
    public ExcelFile download(Filters filters, String lang) {
        boolean english = "en".equalsIgnoreCase(lang);

        MemberTable table = build(filters);

        // nameParts name the file and the title; labelled is the filter line.
        List<String> nameParts = new ArrayList<>();
        List<String> labelled = new ArrayList<>();

        if (filters.search() != null && !filters.search().isBlank()) {
            String search = filters.search().trim();

            nameParts.add(search);
            labelled.add((english ? "Search: " : "ស្វែងរក៖ ") + search);
        }

        if (filters.areaBranchId() != null) {
            String area = areaName(filters, english);

            if (!area.isBlank()) {
                nameParts.add(area);
                labelled.add((english ? "Branch: " : "សាខា៖ ") + area);
            }
        }

        if (filters.positionId() != null) {
            String position = lookup(
                    "SELECT label_km, label_en FROM positions WHERE id = :id",
                    filters.positionId(),
                    english
            );

            if (!position.isBlank()) {
                nameParts.add(position);
                labelled.add((english ? "Position: " : "តួនាទី៖ ") + position);
            }
        }

        String gender = gender(filters.gender());

        if (gender != null) {
            String name = genderName(gender, english);

            nameParts.add(name);
            labelled.add((english ? "Gender: " : "ភេទ៖ ") + name);
        }

        if (filters.canElect() != null) {
            nameParts.add(filters.canElect()
                    ? (english ? "On the voter list" : "មានឈ្មោះបោះឆ្នោត")
                    : (english ? "Not on the voter list" : "គ្មានឈ្មោះបោះឆ្នោត"));
            labelled.add((english ? "Voter list: " : "ឈ្មោះបោះឆ្នោត៖ ")
                    + (filters.canElect()
                    ? (english ? "yes" : "មាន")
                    : (english ? "no" : "គ្មាន")));
        }

        if (filters.under18() != null) {
            String age = filters.under18()
                    ? (english ? "Under 18" : "អាយុក្រោម ១៨ ឆ្នាំ")
                    : (english ? "18 and over" : "អាយុចាប់ពី ១៨ ឆ្នាំ");

            nameParts.add(age);
            labelled.add((english ? "Age: " : "អាយុ៖ ") + age);
        }

        if (filters.statusId() != null) {
            String status = lookup(
                    "SELECT label_km, label_en FROM member_statuses WHERE id = :id",
                    filters.statusId(),
                    english
            );

            if (!status.isBlank()) {
                nameParts.add(status);
                labelled.add((english ? "Status: " : "ស្ថានភាព៖ ") + status);
            }
        }

        String reportName = english ? "Member report" : "របាយការណ៍សមាជិក";
        String heading = nameParts.isEmpty()
                ? reportName
                : reportName + " - " + String.join(" - ", nameParts);
        String filterLine = labelled.isEmpty()
                ? (english ? "All members" : "សមាជិកទាំងអស់")
                : String.join("   |   ", labelled);

        String generated = generatedLine(SecurityUtil.getCurrentUser(), english);

        return new ExcelFile(
                workbook(table, heading, filterLine, generated, english),
                fileName(reportName, nameParts)
        );
    }

    /*
     * The branch pick as words: a whole level reads "កម្រិតថ្នាក់ខេត្ត
     * សាខាកំពត និងអនុសាខា", a plain branch just "សាខាកំពត".
     */
    private String areaName(Filters filters, boolean english) {
        List<String[]> rows = jdbc.query(
                "SELECT name_km, name_en, branch_level_id FROM branches WHERE id = :id",
                new MapSqlParameterSource("id", filters.areaBranchId()),
                (rs, rowNum) -> new String[]{
                        pick(english, rs.getString(1), rs.getString(2)),
                        String.valueOf(rs.getShort(3))
                }
        );

        if (rows.isEmpty()) {
            return "";
        }

        String name = rows.get(0)[0];
        short level = Short.parseShort(rows.get(0)[1]);
        boolean wholeLevel = "level".equalsIgnoreCase(filters.areaMode());

        if (wholeLevel && level == 1) {
            return english
                    ? "Province level: " + name + " branch and sub-branches"
                    : "កម្រិតថ្នាក់ខេត្ត សាខា" + name + " និងអនុសាខា";
        }

        if (wholeLevel && level == 2) {
            return english
                    ? "District level: " + name + " branch and sub-branches"
                    : "កម្រិតថ្នាក់ស្រុក សាខា" + name + " និងអនុសាខា";
        }

        return english ? name + " branch" : "សាខា" + name;
    }

    private byte[] workbook(
            MemberTable table,
            String heading,
            String filterLine,
            String generated,
            boolean english
    ) {
        String[] headers = english
                ? new String[]{"No.", "Name", "Gender", "Branch", "Position", "Date of birth", "Phone"}
                : new String[]{"ល.រ", "ឈ្មោះ", "ភេទ", "សាខា", "តួនាទី", "ថ្ងៃខែឆ្នាំកំណើត", "លេខទូរស័ព្ទ"};

        DateTimeFormatter dateFormat = DateTimeFormatter.ofPattern("dd/MM/yyyy");

        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            XSSFSheet sheet = workbook.createSheet(english ? "Members" : "សមាជិក");

            XSSFFont titleFont = font(workbook, TITLE_FONT, 15, false, false, NAVY);
            XSSFFont lineFont = font(workbook, BODY_FONT, 11, false, false, MUTED);
            XSSFFont headFont = font(workbook, BODY_FONT, 12, true, false, NAVY);
            XSSFFont bodyFont = font(workbook, BODY_FONT, 12, false, false, null);
            XSSFFont totalFont = font(workbook, BODY_FONT, 12, true, false, NAVY);
            XSSFFont noteFont = font(workbook, BODY_FONT, 11, false, true, MUTED);

            XSSFCellStyle titleStyle = style(workbook, titleFont, HorizontalAlignment.CENTER, null, false);
            XSSFCellStyle lineStyle = style(workbook, lineFont, HorizontalAlignment.CENTER, null, false);
            XSSFCellStyle headerStyle = style(workbook, headFont, HorizontalAlignment.CENTER, SKY, true);
            XSSFCellStyle textStyle = style(workbook, bodyFont, HorizontalAlignment.LEFT, null, true);
            XSSFCellStyle centreStyle = style(workbook, bodyFont, HorizontalAlignment.CENTER, null, true);
            XSSFCellStyle textPale = style(workbook, bodyFont, HorizontalAlignment.LEFT, SKY_PALE, true);
            XSSFCellStyle centrePale = style(workbook, bodyFont, HorizontalAlignment.CENTER, SKY_PALE, true);
            XSSFCellStyle totalStyle = style(workbook, totalFont, HorizontalAlignment.CENTER, SKY_TOTAL, true);
            XSSFCellStyle noteStyle = style(workbook, noteFont, HorizontalAlignment.LEFT, null, false);

            int last = headers.length - 1;
            int rowIndex = 0;

            org.apache.poi.ss.usermodel.Row titleRow = sheet.createRow(rowIndex);
            titleRow.setHeightInPoints(34);
            put(titleRow, 0, heading, titleStyle);
            sheet.addMergedRegion(new CellRangeAddress(rowIndex, rowIndex, 0, last));
            rowIndex++;

            org.apache.poi.ss.usermodel.Row lineRow = sheet.createRow(rowIndex);
            lineRow.setHeightInPoints(22);
            put(lineRow, 0, filterLine, lineStyle);
            sheet.addMergedRegion(new CellRangeAddress(rowIndex, rowIndex, 0, last));
            rowIndex++;

            rowIndex++; // a blank line before the table

            org.apache.poi.ss.usermodel.Row headerRow = sheet.createRow(rowIndex);
            headerRow.setHeightInPoints(30);

            for (int column = 0; column < headers.length; column++) {
                put(headerRow, column, headers[column], headerStyle);
            }

            int headerIndex = rowIndex;
            rowIndex++;

            int number = 1;

            for (Row row : table.items()) {
                boolean pale = number % 2 == 0;
                XSSFCellStyle text = pale ? textPale : textStyle;
                XSSFCellStyle centre = pale ? centrePale : centreStyle;

                org.apache.poi.ss.usermodel.Row line = sheet.createRow(rowIndex++);
                line.setHeightInPoints(24);

                put(line, 0, number++, centre);
                put(line, 1, pick(english, row.nameKm(), row.nameEn()), text);
                put(line, 2, row.gender() == null ? "-" : genderName(row.gender(), english), centre);
                put(line, 3, pick(english, row.branchNameKm(), row.branchNameEn()), text);
                put(line, 4, pick(english, row.positionKm(), row.positionEn()), text);
                put(line, 5, row.dateOfBirth() == null ? "-" : row.dateOfBirth().format(dateFormat), centre);
                put(line, 6, row.phone() == null || row.phone().isBlank() ? "-" : row.phone(), centre);
            }

            Totals totals = table.totals();

            // One total line that spans the table: the member count.
            org.apache.poi.ss.usermodel.Row total = sheet.createRow(rowIndex);
            total.setHeightInPoints(28);

            put(total, 0, (english ? "Total members: " : "សរុបសមាជិក៖ ") + totals.members()
                    + (english ? "" : " នាក់"), totalStyle);

            for (int column = 1; column <= last; column++) {
                put(total, column, "", totalStyle);
            }

            sheet.addMergedRegion(new CellRangeAddress(rowIndex, rowIndex, 0, last));
            rowIndex++;

            rowIndex++; // a blank line before the summary

            // The breakdown gets its own small table, so its figures are not
            // read as belonging to the columns above.
            org.apache.poi.ss.usermodel.Row summaryHead = sheet.createRow(rowIndex);
            summaryHead.setHeightInPoints(26);

            put(summaryHead, 0, english ? "Summary" : "សង្ខេប", headerStyle);
            put(summaryHead, 1, "", headerStyle);
            put(summaryHead, 2, "", headerStyle);
            put(summaryHead, 3, english ? "Members" : "ចំនួន", headerStyle);
            sheet.addMergedRegion(new CellRangeAddress(rowIndex, rowIndex, 0, 2));
            rowIndex++;

            String[][] summary = {
                    {english ? "Female" : "ស្រី", totals.female() + " / " + totals.members()},
                    {english ? "On the voter list" : "មានឈ្មោះបោះឆ្នោត", totals.canElect() + " / " + totals.members()},
                    {english ? "Under 18" : "អាយុក្រោម ១៨ ឆ្នាំ", totals.under18() + " / " + totals.members()},
            };

            for (int index = 0; index < summary.length; index++) {
                boolean pale = index % 2 == 1;

                org.apache.poi.ss.usermodel.Row line = sheet.createRow(rowIndex);
                line.setHeightInPoints(24);

                put(line, 0, summary[index][0], pale ? textPale : textStyle);
                put(line, 1, "", pale ? textPale : textStyle);
                put(line, 2, "", pale ? textPale : textStyle);
                put(line, 3, summary[index][1], pale ? centrePale : centreStyle);
                sheet.addMergedRegion(new CellRangeAddress(rowIndex, rowIndex, 0, 2));
                rowIndex++;
            }

            rowIndex++; // a blank line before who generated it

            org.apache.poi.ss.usermodel.Row note = sheet.createRow(rowIndex);
            note.setHeightInPoints(22);
            put(note, 0, generated, noteStyle);
            sheet.addMergedRegion(new CellRangeAddress(rowIndex, rowIndex, 0, last));

            int[] widths = {7, 30, 11, 28, 24, 22, 18};

            for (int column = 0; column < widths.length; column++) {
                sheet.setColumnWidth(column, widths[column] * 256);
            }

            // The header stays in view, and it prints on one page width.
            sheet.createFreezePane(0, headerIndex + 1);
            sheet.setFitToPage(true);
            sheet.getPrintSetup().setFitWidth((short) 1);
            sheet.getPrintSetup().setFitHeight((short) 0);
            sheet.getPrintSetup().setLandscape(true);
            sheet.setDisplayGridlines(false);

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

    private static XSSFFont font(
            XSSFWorkbook workbook,
            String name,
            int size,
            boolean bold,
            boolean italic,
            byte[] colour
    ) {
        XSSFFont font = workbook.createFont();

        font.setFontName(name);
        font.setFontHeightInPoints((short) size);
        font.setBold(bold);
        font.setItalic(italic);

        if (colour != null) {
            font.setColor(new XSSFColor(colour, null));
        }

        return font;
    }

    private static XSSFCellStyle style(
            XSSFWorkbook workbook,
            XSSFFont font,
            HorizontalAlignment alignment,
            byte[] fill,
            boolean bordered
    ) {
        XSSFCellStyle style = workbook.createCellStyle();

        style.setFont(font);
        style.setAlignment(alignment);
        style.setVerticalAlignment(VerticalAlignment.CENTER);
        style.setWrapText(bordered);

        if (fill != null) {
            style.setFillForegroundColor(new XSSFColor(fill, null));
            style.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        }

        if (bordered) {
            XSSFColor grid = new XSSFColor(GRID, null);

            style.setBorderTop(BorderStyle.THIN);
            style.setBorderBottom(BorderStyle.THIN);
            style.setBorderLeft(BorderStyle.THIN);
            style.setBorderRight(BorderStyle.THIN);
            style.setTopBorderColor(grid);
            style.setBottomBorderColor(grid);
            style.setLeftBorderColor(grid);
            style.setRightBorderColor(grid);
        }

        return style;
    }

    private static String pick(boolean english, String km, String en) {
        String first = english ? en : km;
        String second = english ? km : en;

        if (first != null && !first.isBlank()) {
            return first;
        }

        return second == null || second.isBlank() ? "-" : second;
    }

    private static String genderName(String gender, boolean english) {
        return switch (gender) {
            case "MALE" -> english ? "Male" : "ប្រុស";
            case "FEMALE" -> english ? "Female" : "ស្រី";
            case "MONK" -> english ? "Monk" : "ព្រះសង្ឃ";
            default -> gender;
        };
    }

    // The Khmer or English name of a row in a small lookup table.
    private String lookup(String sql, Number id, boolean english) {
        List<String> names = jdbc.query(
                sql,
                new MapSqlParameterSource("id", id),
                (rs, rowNum) -> pick(english, rs.getString(1), rs.getString(2))
        );

        return names.isEmpty() ? "" : names.get(0);
    }
}

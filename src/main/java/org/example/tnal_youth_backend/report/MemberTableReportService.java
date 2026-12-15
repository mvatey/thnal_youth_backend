package org.example.tnal_youth_backend.report;

import lombok.RequiredArgsConstructor;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.ss.usermodel.VerticalAlignment;
import org.apache.poi.ss.util.CellRangeAddress;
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

import static org.example.tnal_youth_backend.report.ReportExcelSupport.borders;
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

    /**
     * The same table as an Excel file. The file is named after what was
     * filtered, the figures end with a total row, and the last line says who
     * generated the file and on what date and time (Cambodia time).
     */
    @Transactional(readOnly = true)
    public ExcelFile download(Filters filters, String lang) {
        boolean english = "en".equalsIgnoreCase(lang);

        MemberTable table = build(filters);

        List<String> parts = new ArrayList<>();

        if (filters.search() != null && !filters.search().isBlank()) {
            parts.add(filters.search().trim());
        }

        if (filters.areaBranchId() != null) {
            parts.add(lookup(
                    "SELECT name_km, name_en FROM branches WHERE id = :id",
                    filters.areaBranchId(),
                    english
            ));
        }

        if (filters.positionId() != null) {
            parts.add(lookup(
                    "SELECT label_km, label_en FROM positions WHERE id = :id",
                    filters.positionId(),
                    english
            ));
        }

        String gender = gender(filters.gender());

        if (gender != null) {
            parts.add(genderName(gender, english));
        }

        if (filters.canElect() != null) {
            parts.add(filters.canElect()
                    ? (english ? "On the voter list" : "មានឈ្មោះបោះឆ្នោត")
                    : (english ? "Not on the voter list" : "គ្មានឈ្មោះបោះឆ្នោត"));
        }

        if (filters.under18() != null) {
            parts.add(filters.under18()
                    ? (english ? "Under 18" : "អាយុក្រោម ១៨ ឆ្នាំ")
                    : (english ? "18 and over" : "អាយុចាប់ពី ១៨ ឆ្នាំ"));
        }

        if (filters.statusId() != null) {
            parts.add(lookup(
                    "SELECT label_km, label_en FROM member_statuses WHERE id = :id",
                    filters.statusId(),
                    english
            ));
        }

        parts.removeIf(part -> part == null || part.isBlank());

        String title = english ? "Member report" : "របាយការណ៍សមាជិក";
        String scope = parts.isEmpty()
                ? (english ? "All members" : "សមាជិកទាំងអស់")
                : String.join(" - ", parts);

        String generated = generatedLine(SecurityUtil.getCurrentUser(), english);

        return new ExcelFile(
                workbook(table, title, scope, generated, english),
                fileName(title, parts)
        );
    }

    private byte[] workbook(
            MemberTable table,
            String title,
            String scope,
            String generated,
            boolean english
    ) {
        String[] headers = english
                ? new String[]{"No.", "Name", "Branch", "Position", "Date of birth", "Phone"}
                : new String[]{"ល.រ", "ឈ្មោះ", "សាខា", "តួនាទី", "ថ្ងៃខែឆ្នាំកំណើត", "លេខទូរស័ព្ទ"};

        DateTimeFormatter dateFormat = DateTimeFormatter.ofPattern("dd/MM/yyyy");

        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            XSSFSheet sheet = workbook.createSheet(english ? "Members" : "សមាជិក");

            XSSFFont bold = workbook.createFont();
            bold.setBold(true);

            XSSFFont heading = workbook.createFont();
            heading.setBold(true);
            heading.setFontHeightInPoints((short) 14);

            XSSFFont italic = workbook.createFont();
            italic.setItalic(true);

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
                put(line, 1, pick(english, row.nameKm(), row.nameEn()), textStyle);
                put(line, 2, pick(english, row.branchNameKm(), row.branchNameEn()), textStyle);
                put(line, 3, pick(english, row.positionKm(), row.positionEn()), textStyle);
                put(line, 4, row.dateOfBirth() == null ? "-" : row.dateOfBirth().format(dateFormat), centreStyle);
                put(line, 5, row.phone() == null || row.phone().isBlank() ? "-" : row.phone(), centreStyle);
            }

            Totals totals = table.totals();
            org.apache.poi.ss.usermodel.Row total = sheet.createRow(rowIndex++);

            put(total, 0, "", totalStyle);
            put(total, 1, (english ? "Total: " : "សរុប: ") + totals.members()
                    + (english ? " members" : " នាក់"), totalStyle);
            put(total, 2, (english ? "Female " : "ស្រី ") + totals.female()
                    + " / " + totals.members(), totalStyle);
            put(total, 3, (english ? "On voter list " : "មានឈ្មោះបោះឆ្នោត ") + totals.canElect()
                    + " / " + totals.members(), totalStyle);
            put(total, 4, (english ? "Under 18 " : "ក្រោម ១៨ ឆ្នាំ ") + totals.under18()
                    + " / " + totals.members(), totalStyle);
            put(total, 5, "", totalStyle);

            rowIndex++; // a blank line before who generated it

            org.apache.poi.ss.usermodel.Row note = sheet.createRow(rowIndex);
            put(note, 0, generated, noteStyle);
            sheet.addMergedRegion(new CellRangeAddress(rowIndex, rowIndex, 0, last));

            int[] widths = {8, 30, 28, 24, 20, 18};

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

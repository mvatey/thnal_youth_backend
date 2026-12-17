package org.example.tnal_youth_backend.report;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.List;

import static org.example.tnal_youth_backend.report.ReportExcelSupport.pick;

/*
 * The one-box "branch / branch level" pick the report tabs share (the same
 * pick as the member page's double filter).
 *
 * - mode "branch": just that branch.
 * - mode "level": that branch plus everything under it -- a province branch
 *   takes its whole province, a district branch its district, a commune (or
 *   country) branch only itself.
 */
final class ReportAreaFilter {

    private ReportAreaFilter() {
    }

    private static boolean wholeLevel(String mode) {
        return "level".equalsIgnoreCase(mode);
    }

    /**
     * The "AND ..." condition limiting rows to the pick, for a query whose
     * branch (or the host branch of what it lists) is `alias`. Empty when
     * nothing is picked. Adds the parameters it uses.
     */
    static String sql(
            NamedParameterJdbcTemplate jdbc,
            Long branchId,
            String mode,
            MapSqlParameterSource parameters,
            String alias
    ) {
        if (branchId == null) {
            return "";
        }

        parameters.addValue("areaBranchId", branchId);

        if (!wholeLevel(mode)) {
            return "AND " + alias + ".id = :areaBranchId";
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

        if (level == 4) {
            // The country branch and everything under it is every branch.
            return "";
        }

        if (level == 1 && provinceId != null) {
            parameters.addValue("areaProvinceId", ((Number) provinceId).shortValue());

            return "AND " + alias + ".province_id = :areaProvinceId";
        }

        if (level == 2 && districtId != null) {
            parameters.addValue("areaDistrictId", ((Number) districtId).intValue());

            return "AND " + alias + ".district_id = :areaDistrictId";
        }

        return "AND " + alias + ".id = :areaBranchId";
    }

    /**
     * The pick as words for a title and file name: a whole level reads
     * "កម្រិតថ្នាក់ខេត្ត សាខាកំពត និងអនុសាខា", a plain branch just "សាខាកំពត".
     * Empty when nothing is picked.
     */
    static String name(
            NamedParameterJdbcTemplate jdbc,
            Long branchId,
            String mode,
            boolean english
    ) {
        if (branchId == null) {
            return "";
        }

        List<String[]> rows = jdbc.query(
                "SELECT name_km, name_en, branch_level_id FROM branches WHERE id = :id",
                new MapSqlParameterSource("id", branchId),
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

        if (wholeLevel(mode) && level == 4) {
            return english
                    ? "Country level: " + name + " branch and sub-branches"
                    : "កម្រិតថ្នាក់ជាតិ សាខា" + name + " និងអនុសាខា";
        }

        if (wholeLevel(mode) && level == 1) {
            return english
                    ? "Province level: " + name + " branch and sub-branches"
                    : "កម្រិតថ្នាក់ខេត្ត សាខា" + name + " និងអនុសាខា";
        }

        if (wholeLevel(mode) && level == 2) {
            return english
                    ? "District level: " + name + " branch and sub-branches"
                    : "កម្រិតថ្នាក់ស្រុក សាខា" + name + " និងអនុសាខា";
        }

        return english ? name + " branch" : "សាខា" + name;
    }
}

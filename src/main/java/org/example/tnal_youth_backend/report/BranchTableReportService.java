package org.example.tnal_youth_backend.report;

import lombok.RequiredArgsConstructor;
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
}

package org.example.tnal_youth_backend.member.position.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.tnal_youth_backend.authentication.model.entity.User;
import org.example.tnal_youth_backend.authentication.repository.RefreshTokenRepository;
import org.example.tnal_youth_backend.authentication.repository.UserRepository;
import org.example.tnal_youth_backend.member.branch.repository.BranchStaffRepository;
import org.example.tnal_youth_backend.member.branch.service.BranchService;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/*
 * A position's mapped role used to be only a label on the positions row; it
 * never touched the members already holding it. Changing "mapped to MEMBER"
 * into "mapped to BRANCH_LEADER" left every holder with their old account
 * role and a non-primary branch_staff row -- not in any leader list, no
 * leader permissions, yet the personal-info page showed a leader position.
 *
 * Now people follow their position: when a position's mapped role (or a
 * viewer position's scope) changes, every current holder's account is moved
 * to match -- MEMBER, BRANCH_LEADER, SECRETARY (also the regional kind, which
 * is a position-level marker on a plain secretary account) or VIEWER. Admin
 * accounts never change, and holders with no account have nothing to move.
 *
 * The one-leader-per-person rule still applies (a member can't lead two
 * different branches), and a leader or viewer needs the position's branch to
 * be their home branch; a holder who can't be moved is skipped and logged.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PositionMappingSyncService {

    private final NamedParameterJdbcTemplate jdbcTemplate;
    private final BranchStaffRepository branchStaffRepository;
    private final BranchService branchService;
    private final UserRepository userRepository;
    private final RefreshTokenRepository refreshTokenRepository;

    @Transactional
    public void sync(
            Short positionId,
            String oldRole,
            String oldViewerScope,
            String newRole,
            String newViewerScope
    ) {
        String target = accountRoleFor(newRole);

        boolean changed =
                !Objects.equals(accountRoleFor(oldRole), target)
                        || "VIEWER".equals(target)
                        && !Objects.equals(oldViewerScope, newViewerScope);

        if (!changed) {
            return;
        }

        String scope = "VIEWER".equals(target) ? newViewerScope : null;

        List<Holder> holders = jdbcTemplate.query(
                """
                SELECT bs.branch_id, bs.member_id, u.id AS user_id, u.role AS user_role,
                       m.branch_id AS home_branch_id
                FROM branch_staff bs
                JOIN members m ON m.id = bs.member_id
                JOIN users u ON u.member_id = bs.member_id
                WHERE bs.position_id = :positionId
                  AND bs.ended_on IS NULL
                  AND u.role <> 'ADMIN'
                """,
                new MapSqlParameterSource("positionId", positionId),
                (rs, rowNum) -> new Holder(
                        rs.getLong("branch_id"),
                        rs.getLong("member_id"),
                        rs.getLong("user_id"),
                        rs.getString("user_role"),
                        (Long) rs.getObject("home_branch_id")
                )
        );

        List<Long> movedUserIds = new ArrayList<>();
        int skipped = 0;

        for (Holder holder : holders) {
            boolean viewerScopeChanged =
                    "VIEWER".equals(target)
                            && "VIEWER".equals(holder.role())
                            && !Objects.equals(scope, currentScope(holder.userId()));

            if (target.equals(holder.role()) && !viewerScopeChanged) {
                continue;
            }

            if (!move(holder, target, scope, positionId)) {
                skipped++;
                continue;
            }

            movedUserIds.add(holder.userId());
        }

        revokeSessions(movedUserIds);

        log.info(
                "Position {} now maps to {}: {} account(s) moved, {} skipped",
                positionId, target, movedUserIds.size(), skipped
        );
    }

    private boolean move(Holder holder, String target, String scope, Short positionId) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("memberId", holder.memberId())
                .addValue("userId", holder.userId())
                .addValue("positionId", positionId)
                .addValue("scope", scope)
                .addValue("homeBranchId", holder.homeBranchId());

        boolean needsHomeBranch =
                "BRANCH_LEADER".equals(target) || "VIEWER".equals(target);
        if (needsHomeBranch && !Objects.equals(holder.homeBranchId(), holder.branchId())) {
            return false;
        }

        if ("BRANCH_LEADER".equals(target)) {
            boolean activeInBranch = branchStaffRepository
                    .isActiveMemberOfBranch(holder.branchId(), holder.memberId());
            boolean leadsElsewhere = branchStaffRepository
                    .findActiveLeaderBranchIdByMemberId(holder.memberId())
                    .filter(branchId -> !branchId.equals(holder.branchId()))
                    .isPresent();

            if (!activeInBranch || leadsElsewhere) {
                return false;
            }

            // Ends coverage elsewhere, makes this row the primary leader row,
            // and sets users.role.
            branchService.assignLeader(holder.branchId(), holder.memberId(), positionId);

            jdbcTemplate.update(
                    "UPDATE users SET viewer_scope = NULL, updated_at = NOW() WHERE id = :userId",
                    params
            );
            return true;
        }

        // Leaving the leader role: the member keeps the position as a plain
        // one, only the leader flag goes.
        if ("BRANCH_LEADER".equals(holder.role())) {
            jdbcTemplate.update(
                    """
                    UPDATE branch_staff
                    SET is_primary = FALSE, updated_at = NOW()
                    WHERE member_id = :memberId AND ended_on IS NULL AND is_primary = TRUE
                    """,
                    params
            );
        }

        // A plain member or a viewer holds no coverage of other branches.
        if (("MEMBER".equals(target) || "VIEWER".equals(target))
                && ("BRANCH_LEADER".equals(holder.role()) || "SECRETARY".equals(holder.role()))) {
            jdbcTemplate.update(
                    """
                    UPDATE branch_staff
                    SET ended_on = CURRENT_DATE, is_primary = FALSE, updated_at = NOW()
                    WHERE member_id = :memberId AND ended_on IS NULL AND position_id <> :positionId
                    """,
                    params
            );
        }

        jdbcTemplate.update(
                """
                UPDATE users
                SET role = :role,
                    viewer_scope = :scope,
                    branch_id = CASE WHEN :role = 'VIEWER' THEN :homeBranchId ELSE branch_id END,
                    updated_at = NOW()
                WHERE id = :userId
                """,
                params.addValue("role", target)
        );

        return true;
    }

    private String currentScope(Long userId) {
        List<String> rows = jdbcTemplate.queryForList(
                "SELECT viewer_scope FROM users WHERE id = :id",
                new MapSqlParameterSource("id", userId),
                String.class
        );
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** SECRETARY_REGIONAL is a position-level marker; the account is a plain secretary. */
    private static String accountRoleFor(String mappedRole) {
        if (mappedRole == null) {
            return "MEMBER";
        }
        return "SECRETARY_REGIONAL".equals(mappedRole) ? "SECRETARY" : mappedRole;
    }

    private void revokeSessions(List<Long> userIds) {
        if (userIds.isEmpty()) {
            return;
        }
        for (User user : userRepository.findAllById(userIds)) {
            refreshTokenRepository.deleteByUser(user);
        }
    }

    private record Holder(Long branchId, Long memberId, Long userId, String role, Long homeBranchId) {
    }
}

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

/*
 * A position's mapped role is only a label on the positions row; it never
 * touched the members already holding it. So turning "mapped to MEMBER"
 * into "mapped to BRANCH_LEADER" left every holder with their old role and a
 * non-primary branch_staff row -- not in any leader list, no leader
 * permissions, yet the personal-info page showed a leader position.
 *
 * This promotes the current holders when the mapping goes MEMBER ->
 * BRANCH_LEADER. Members, secretaries and viewers holding it all become
 * leaders of the branch the row belongs to; an admin or anyone already a
 * leader is left alone. Demotion is done by hand, not automatically, and
 * other mappings (SECRETARY, SECRETARY_REGIONAL, VIEWER) are not synced.
 *
 * The one-leader-per-person rule still applies (a member can't lead two
 * different branches), so a holder who already leads elsewhere, or whose
 * home branch isn't the branch the row belongs to, is skipped.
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
    public void sync(Short positionId, String oldRole, String newRole) {
        String before = oldRole == null ? "MEMBER" : oldRole;
        String after = newRole == null ? "MEMBER" : newRole;

        if (before.equals(after)) {
            return;
        }

        // Promotion only. Moving someone off a leader position stays a manual
        // switch of their position/role.
        if ("MEMBER".equals(before) && "BRANCH_LEADER".equals(after)) {
            promoteHolders(positionId);
        }
    }

    private void promoteHolders(Short positionId) {
        List<Holder> holders = jdbcTemplate.query(
                """
                SELECT bs.branch_id, bs.member_id, u.id AS user_id
                FROM branch_staff bs
                LEFT JOIN users u ON u.member_id = bs.member_id
                WHERE bs.position_id = :positionId
                  AND bs.ended_on IS NULL
                  AND (u.id IS NULL OR u.role IN ('MEMBER', 'SECRETARY', 'VIEWER'))
                """,
                new MapSqlParameterSource("positionId", positionId),
                (rs, rowNum) -> new Holder(
                        rs.getLong("branch_id"),
                        rs.getLong("member_id"),
                        (Long) rs.getObject("user_id")
                )
        );

        List<Long> userIds = new ArrayList<>();
        int skipped = 0;

        for (Holder holder : holders) {
            boolean activeInBranch = branchStaffRepository
                    .isActiveMemberOfBranch(holder.branchId(), holder.memberId());
            boolean leadsElsewhere = branchStaffRepository
                    .findActiveLeaderBranchIdByMemberId(holder.memberId())
                    .filter(branchId -> !branchId.equals(holder.branchId()))
                    .isPresent();

            if (!activeInBranch || leadsElsewhere) {
                skipped++;
                continue;
            }

            branchService.assignLeader(holder.branchId(), holder.memberId(), positionId);

            if (holder.userId() != null) {
                userIds.add(holder.userId());
            }
        }

        if (!userIds.isEmpty()) {
            // A promoted viewer no longer has a viewer scope.
            jdbcTemplate.update(
                    "UPDATE users SET viewer_scope = NULL WHERE id IN (:ids) AND role = 'BRANCH_LEADER'",
                    new MapSqlParameterSource("ids", userIds)
            );
        }

        revokeSessions(userIds);

        log.info(
                "Position {} now maps to BRANCH_LEADER: {} holder(s) promoted, {} skipped",
                positionId, holders.size() - skipped, skipped
        );
    }

    private void revokeSessions(List<Long> userIds) {
        if (userIds.isEmpty()) {
            return;
        }
        for (User user : userRepository.findAllById(userIds)) {
            refreshTokenRepository.deleteByUser(user);
        }
    }

    private record Holder(Long branchId, Long memberId, Long userId) {
    }
}

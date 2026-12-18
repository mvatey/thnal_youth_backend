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
 * into "mapped to BRANCH_LEADER" left every holder as a plain member with a
 * non-primary branch_staff row -- not in any leader list, no leader
 * permissions, yet the personal-info page showed a leader position.
 *
 * This moves the current holders along with the mapping, MEMBER <-> BRANCH_LEADER
 * only. Holders whose account is something else (SECRETARY, VIEWER, ADMIN)
 * chose that role on their own and are left as they are, and so are other
 * mappings (SECRETARY, SECRETARY_REGIONAL, VIEWER), which need coverage or
 * scope data a position change can't supply.
 *
 * The one-leader-per-person rule still applies (a member can't lead two
 * different branches), so a holder who already leads elsewhere, or isn't an
 * active member of the branch the row belongs to, is skipped.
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

        if ("MEMBER".equals(before) && "BRANCH_LEADER".equals(after)) {
            promoteHolders(positionId);
        } else if ("BRANCH_LEADER".equals(before) && "MEMBER".equals(after)) {
            demoteHolders(positionId);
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
                  AND (u.id IS NULL OR u.role = 'MEMBER')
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

        revokeSessions(userIds);

        log.info(
                "Position {} now maps to BRANCH_LEADER: {} holder(s) promoted, {} skipped",
                positionId, holders.size() - skipped, skipped
        );
    }

    private void demoteHolders(Short positionId) {
        List<Long> userIds = jdbcTemplate.queryForList(
                """
                SELECT DISTINCT u.id
                FROM branch_staff bs
                JOIN users u ON u.member_id = bs.member_id
                WHERE bs.position_id = :positionId
                  AND bs.ended_on IS NULL
                  AND bs.is_primary = TRUE
                  AND u.role = 'BRANCH_LEADER'
                """,
                new MapSqlParameterSource("positionId", positionId),
                Long.class
        );

        // The holder keeps the position itself (now a plain one); only the
        // leader flag goes. Roles of anyone left with no leader row follow.
        jdbcTemplate.update(
                """
                UPDATE branch_staff
                SET is_primary = FALSE, updated_at = NOW()
                WHERE position_id = :positionId
                  AND ended_on IS NULL
                  AND is_primary = TRUE
                """,
                new MapSqlParameterSource("positionId", positionId)
        );

        branchStaffRepository.demoteStaleLeaderRoles();
        revokeSessions(userIds);

        log.info("Position {} no longer maps to BRANCH_LEADER: {} holder(s) demoted",
                positionId, userIds.size());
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

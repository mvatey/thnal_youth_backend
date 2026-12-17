package org.example.tnal_youth_backend.expense.repository;

import lombok.RequiredArgsConstructor;
import org.example.tnal_youth_backend.expense.dto.PersonalExpenseDtos.ActivityOption;
import org.example.tnal_youth_backend.expense.dto.PersonalExpenseDtos.BranchOption;
import org.example.tnal_youth_backend.expense.dto.PersonalExpenseDtos.ExpenseItem;
import org.example.tnal_youth_backend.expense.dto.PersonalExpenseDtos.ExpenseRow;
import org.example.tnal_youth_backend.expense.dto.PersonalExpenseDtos.FileInfo;
import org.example.tnal_youth_backend.expense.dto.PersonalExpenseDtos.PersonRow;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Repository
@RequiredArgsConstructor
public class PersonalExpenseRepository {

    private static final long NO_BRANCH = -1L;

    private final NamedParameterJdbcTemplate jdbc;

    // ----------------------------------------------------------------
    // Reading
    // ----------------------------------------------------------------

    /**
     * One person's expenses, newest first, with their files. Any of the
     * filters may be null: a date range (inclusive) and a search over the
     * expense name and activity.
     */
    public List<ExpenseItem> findForUser(
            Long userId,
            LocalDate from,
            LocalDate to,
            String search,
            Collection<Long> branchIds,
            Long branchId
    ) {
        String sql = """
                SELECT e.id,
                       e.name,
                       e.amount_khr,
                       e.amount_usd,
                       e.activity_id,
                       a.title_km AS activity_title_km,
                       a.title_en AS activity_title_en,
                       e.spent_on,
                       e.branch_id,
                       b.name_km AS branch_name_km,
                       b.name_en AS branch_name_en
                FROM personal_expenses e
                LEFT JOIN activities a ON a.id = e.activity_id
                LEFT JOIN branches b ON b.id = e.branch_id
                WHERE e.user_id = :userId
                  AND (:allBranches = TRUE OR e.branch_id IN (:branchIds))
                  AND (CAST(:branchId AS bigint) IS NULL OR e.branch_id = CAST(:branchId AS bigint))
                  AND (CAST(:from AS date) IS NULL OR e.spent_on >= CAST(:from AS date))
                  AND (CAST(:to AS date) IS NULL OR e.spent_on <= CAST(:to AS date))
                  AND (
                      CAST(:search AS text) IS NULL
                      OR e.name ILIKE CAST(:search AS text)
                      OR a.title_km ILIKE CAST(:search AS text)
                      OR a.title_en ILIKE CAST(:search AS text)
                  )
                ORDER BY e.spent_on DESC, e.id DESC
                """;

        boolean allBranches = branchIds == null;

        MapSqlParameterSource parameters = new MapSqlParameterSource()
                .addValue("userId", userId)
                .addValue("allBranches", allBranches)
                .addValue(
                        "branchIds",
                        allBranches || branchIds.isEmpty()
                                ? List.of(NO_BRANCH)
                                : branchIds
                )
                .addValue("branchId", branchId)
                .addValue("from", from == null ? null : Date.valueOf(from))
                .addValue("to", to == null ? null : Date.valueOf(to))
                .addValue("search", search);

        List<Object[]> rows = new ArrayList<>();
        List<Long> ids = new ArrayList<>();

        jdbc.query(sql, parameters, (rs, rowNum) -> {
            Object[] row = new Object[]{
                    rs.getLong("id"),
                    rs.getString("name"),
                    rs.getBigDecimal("amount_khr"),
                    rs.getBigDecimal("amount_usd"),
                    (Long) rs.getObject("activity_id", Long.class),
                    rs.getString("activity_title_km"),
                    rs.getString("activity_title_en"),
                    rs.getDate("spent_on").toLocalDate(),
                    (Long) rs.getObject("branch_id", Long.class),
                    rs.getString("branch_name_km"),
                    rs.getString("branch_name_en")
            };
            rows.add(row);
            ids.add((Long) row[0]);
            return null;
        });

        Map<Long, List<FileInfo>> filesByExpense = findFiles(ids);

        List<ExpenseItem> items = new ArrayList<>(rows.size());

        for (Object[] r : rows) {
            Long id = (Long) r[0];

            items.add(new ExpenseItem(
                    id,
                    (String) r[1],
                    (BigDecimal) r[2],
                    (BigDecimal) r[3],
                    (Long) r[4],
                    (String) r[5],
                    (String) r[6],
                    (LocalDate) r[7],
                    (Long) r[8],
                    (String) r[9],
                    (String) r[10],
                    filesByExpense.getOrDefault(id, List.of())
            ));
        }

        return items;
    }

    private Map<Long, List<FileInfo>> findFiles(Collection<Long> expenseIds) {
        Map<Long, List<FileInfo>> result = new HashMap<>();

        if (expenseIds.isEmpty()) {
            return result;
        }

        String sql = """
                SELECT pf.expense_id,
                       f.id,
                       f.original_name,
                       f.mime_type,
                       f.size_bytes
                FROM personal_expense_files pf
                JOIN files f ON f.id = pf.file_id
                WHERE pf.expense_id IN (:ids)
                ORDER BY pf.expense_id, pf.sort_order, f.id
                """;

        jdbc.query(
                sql,
                new MapSqlParameterSource("ids", expenseIds),
                (rs, rowNum) -> {
                    result.computeIfAbsent(
                            rs.getLong("expense_id"),
                            key -> new ArrayList<>()
                    ).add(new FileInfo(
                            rs.getLong("id"),
                            rs.getString("original_name"),
                            rs.getString("mime_type"),
                            (Long) rs.getObject("size_bytes", Long.class)
                    ));
                    return null;
                }
        );

        return result;
    }

    /**
     * Everyone with at least one expense in the date range, with their
     * totals. branchIds null means every branch.
     */
    public List<PersonRow> findPeople(
            Collection<Long> branchIds,
            LocalDate from,
            LocalDate to,
            String search
    ) {
        String sql = """
                SELECT u.id,
                       u.full_name_km,
                       u.full_name_en,
                       e.branch_id,
                       b.name_km AS branch_name_km,
                       b.name_en AS branch_name_en,
                       COALESCE(SUM(e.amount_khr), 0) AS total_khr,
                       COALESCE(SUM(e.amount_usd), 0) AS total_usd,
                       COUNT(e.id) AS expense_count
                FROM personal_expenses e
                JOIN users u ON u.id = e.user_id
                LEFT JOIN branches b ON b.id = e.branch_id
                WHERE u.status <> 'DELETED'
                  AND (
                      :allBranches = TRUE
                      OR e.branch_id IN (:branchIds)
                  )
                  AND (CAST(:from AS date) IS NULL OR e.spent_on >= CAST(:from AS date))
                  AND (CAST(:to AS date) IS NULL OR e.spent_on <= CAST(:to AS date))
                  AND (
                      CAST(:search AS text) IS NULL
                      OR u.full_name_km ILIKE CAST(:search AS text)
                      OR u.full_name_en ILIKE CAST(:search AS text)
                      OR b.name_km ILIKE CAST(:search AS text)
                      OR b.name_en ILIKE CAST(:search AS text)
                  )
                GROUP BY u.id, u.full_name_km, u.full_name_en,
                         e.branch_id, b.name_km, b.name_en
                ORDER BY u.full_name_km, u.id, b.name_km
                """;

        boolean all = branchIds == null;

        MapSqlParameterSource parameters = new MapSqlParameterSource()
                .addValue("allBranches", all)
                .addValue(
                        "branchIds",
                        all || branchIds.isEmpty()
                                ? List.of(NO_BRANCH)
                                : branchIds
                )
                .addValue("from", from == null ? null : Date.valueOf(from))
                .addValue("to", to == null ? null : Date.valueOf(to))
                .addValue("search", search);

        return jdbc.query(sql, parameters, (rs, rowNum) -> new PersonRow(
                rs.getLong("id"),
                rs.getString("full_name_km"),
                rs.getString("full_name_en"),
                (Long) rs.getObject("branch_id", Long.class),
                rs.getString("branch_name_km"),
                rs.getString("branch_name_en"),
                rs.getBigDecimal("total_khr"),
                rs.getBigDecimal("total_usd"),
                rs.getLong("expense_count")
        ));
    }

    /** Name and branch of one account, for the detail header and its access check. */
    public Optional<PersonHeader> findPerson(Long userId) {
        String sql = """
                SELECT u.id,
                       u.full_name_km,
                       u.full_name_en,
                       COALESCE(u.branch_id, m.branch_id) AS branch_id,
                       b.name_km AS branch_name_km,
                       b.name_en AS branch_name_en
                FROM users u
                LEFT JOIN members m ON m.id = u.member_id
                LEFT JOIN branches b ON b.id = COALESCE(u.branch_id, m.branch_id)
                WHERE u.id = :userId
                  AND u.status <> 'DELETED'
                """;

        List<PersonHeader> found = jdbc.query(
                sql,
                new MapSqlParameterSource("userId", userId),
                (rs, rowNum) -> new PersonHeader(
                        rs.getLong("id"),
                        rs.getString("full_name_km"),
                        rs.getString("full_name_en"),
                        (Long) rs.getObject("branch_id", Long.class),
                        rs.getString("branch_name_km"),
                        rs.getString("branch_name_en")
                )
        );

        return found.stream().findFirst();
    }

    public record PersonHeader(
            Long userId,
            String nameKm,
            String nameEn,
            Long branchId,
            String branchNameKm,
            String branchNameEn
    ) {
    }

    /** The branches an expense can be recorded under, by name. */
    public List<BranchOption> findBranchOptions(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }

        return jdbc.query(
                """
                SELECT id, name_km, name_en
                FROM branches
                WHERE id IN (:ids)
                ORDER BY name_km, id
                """,
                new MapSqlParameterSource("ids", ids),
                (rs, rowNum) -> new BranchOption(
                        rs.getLong("id"),
                        rs.getString("name_km"),
                        rs.getString("name_en")
                )
        );
    }

    public Optional<BranchOption> findBranch(Long id) {
        if (id == null) {
            return Optional.empty();
        }

        return findBranchOptions(List.of(id)).stream().findFirst();
    }

    /** The branch an owned expense is recorded under now, for re-saves. */
    public Optional<Long> currentBranchId(Long userId, Long expenseId) {
        List<Long> found = jdbc.query(
                """
                SELECT branch_id FROM personal_expenses
                WHERE id = :id AND user_id = :userId
                  AND branch_id IS NOT NULL
                """,
                new MapSqlParameterSource()
                        .addValue("id", expenseId)
                        .addValue("userId", userId),
                (rs, rowNum) -> rs.getLong("branch_id")
        );

        return found.stream().findFirst();
    }

    /** Whether the person has an expense under any of these branches. */
    public boolean hasExpenseInBranches(Long userId, Collection<Long> branchIds) {
        if (branchIds == null || branchIds.isEmpty()) {
            return false;
        }

        Integer count = jdbc.queryForObject(
                """
                SELECT COUNT(*) FROM personal_expenses
                WHERE user_id = :userId
                  AND branch_id IN (:branchIds)
                """,
                new MapSqlParameterSource()
                        .addValue("userId", userId)
                        .addValue("branchIds", branchIds),
                Integer.class
        );

        return count != null && count > 0;
    }

    /**
     * Activities a person may file an expense against: their branches' own,
     * ones their branches accepted an invitation to, and ones they take part
     * in. allActivities (admin) skips the narrowing.
     */
    public List<ActivityOption> findActivities(
            boolean allActivities,
            Collection<Long> branchIds,
            Long memberId
    ) {
        String sql = """
                SELECT a.id, a.title_km, a.title_en, a.starts_at
                FROM activities a
                WHERE """ + ACTIVITY_SCOPE + """

                ORDER BY a.starts_at DESC, a.id DESC
                LIMIT 500
                """;

        return jdbc.query(
                sql,
                activityScopeParameters(allActivities, branchIds, memberId),
                (rs, rowNum) -> new ActivityOption(
                        rs.getLong("id"),
                        rs.getString("title_km"),
                        rs.getString("title_en"),
                        rs.getObject("starts_at", OffsetDateTime.class)
                )
        );
    }

    public boolean activityAllowed(
            Long activityId,
            boolean allActivities,
            Collection<Long> branchIds,
            Long memberId
    ) {
        String sql = """
                SELECT COUNT(*)
                FROM activities a
                WHERE a.id = :activityId
                  AND """ + ACTIVITY_SCOPE;

        Integer count = jdbc.queryForObject(
                sql,
                activityScopeParameters(allActivities, branchIds, memberId)
                        .addValue("activityId", activityId),
                Integer.class
        );

        return count != null && count > 0;
    }

    private static final String ACTIVITY_SCOPE = """
            (
                :allActivities = TRUE
                OR a.branch_id IN (:branchIds)
                OR EXISTS (
                    SELECT 1 FROM activity_invited_branches aib
                    WHERE aib.activity_id = a.id
                      AND aib.branch_id IN (:branchIds)
                      AND aib.invitation_status = 'ACCEPTED'
                )
                OR EXISTS (
                    SELECT 1 FROM activity_participants ap
                    WHERE ap.activity_id = a.id
                      AND ap.member_id = CAST(:memberId AS bigint)
                )
            )
            """;

    private static MapSqlParameterSource activityScopeParameters(
            boolean allActivities,
            Collection<Long> branchIds,
            Long memberId
    ) {
        return new MapSqlParameterSource()
                .addValue("allActivities", allActivities)
                .addValue(
                        "branchIds",
                        branchIds == null || branchIds.isEmpty()
                                ? List.of(NO_BRANCH)
                                : branchIds
                )
                .addValue("memberId", memberId);
    }

    // ----------------------------------------------------------------
    // Writing
    // ----------------------------------------------------------------

    public Long insert(Long userId, ExpenseRow row, String name) {
        String sql = """
                INSERT INTO personal_expenses
                    (user_id, name, amount_khr, amount_usd,
                     activity_id, spent_on, branch_id)
                VALUES
                    (:userId, :name, :amountKhr, :amountUsd,
                     :activityId, :spentOn, :branchId)
                RETURNING id
                """;

        return jdbc.queryForObject(
                sql,
                writeParameters(userId, row, name),
                Long.class
        );
    }

    /** Updates one of the person's own expenses; false if it is not theirs. */
    public boolean update(Long userId, ExpenseRow row, String name) {
        String sql = """
                UPDATE personal_expenses
                SET name = :name,
                    amount_khr = :amountKhr,
                    amount_usd = :amountUsd,
                    activity_id = :activityId,
                    spent_on = :spentOn,
                    branch_id = :branchId,
                    updated_at = NOW()
                WHERE id = :id
                  AND user_id = :userId
                """;

        MapSqlParameterSource parameters =
                writeParameters(userId, row, name).addValue("id", row.id());

        return jdbc.update(sql, parameters) > 0;
    }

    private MapSqlParameterSource writeParameters(
            Long userId,
            ExpenseRow row,
            String name
    ) {
        return new MapSqlParameterSource()
                .addValue("userId", userId)
                .addValue("name", name)
                .addValue("amountKhr", row.amountKhr())
                .addValue("amountUsd", row.amountUsd())
                .addValue("activityId", row.activityId())
                .addValue("branchId", row.branchId())
                .addValue("spentOn", Date.valueOf(row.spentOn()));
    }

    public int deleteOwned(Long userId, Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return 0;
        }

        return jdbc.update(
                """
                DELETE FROM personal_expenses
                WHERE user_id = :userId
                  AND id IN (:ids)
                """,
                new MapSqlParameterSource()
                        .addValue("userId", userId)
                        .addValue("ids", ids)
        );
    }

    public void replaceFiles(Long expenseId, List<Long> fileIds) {
        jdbc.update(
                "DELETE FROM personal_expense_files WHERE expense_id = :id",
                new MapSqlParameterSource("id", expenseId)
        );

        if (fileIds == null) {
            return;
        }

        int order = 0;

        for (Long fileId : new LinkedHashSet<>(fileIds)) {
            jdbc.update(
                    """
                    INSERT INTO personal_expense_files
                        (expense_id, file_id, sort_order)
                    VALUES (:expenseId, :fileId, :sortOrder)
                    """,
                    new MapSqlParameterSource()
                            .addValue("expenseId", expenseId)
                            .addValue("fileId", fileId)
                            .addValue("sortOrder", order++)
            );
        }
    }

    // ----------------------------------------------------------------
    // Checks
    // ----------------------------------------------------------------

    /** Only files this account uploaded itself may be attached to its expense. */
    public int countFilesUploadedBy(Long userId, Collection<Long> fileIds) {
        if (fileIds == null || fileIds.isEmpty()) {
            return 0;
        }

        Integer count = jdbc.queryForObject(
                """
                SELECT COUNT(*) FROM files
                WHERE uploaded_by = :userId
                  AND id IN (:ids)
                """,
                new MapSqlParameterSource()
                        .addValue("userId", userId)
                        .addValue("ids", fileIds),
                Integer.class
        );

        return count == null ? 0 : count;
    }

    /** Ids among the given expenses that this account owns. */
    public List<Long> ownedExpenseIds(Long userId, Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }

        return jdbc.queryForList(
                """
                SELECT id FROM personal_expenses
                WHERE user_id = :userId
                  AND id IN (:ids)
                """,
                new MapSqlParameterSource()
                        .addValue("userId", userId)
                        .addValue("ids", ids),
                Long.class
        );
    }

    /** The activity an owned expense is already filed against, for re-saves. */
    public Optional<Long> currentActivityId(Long userId, Long expenseId) {
        List<Long> found = jdbc.query(
                """
                SELECT activity_id FROM personal_expenses
                WHERE id = :id AND user_id = :userId
                  AND activity_id IS NOT NULL
                """,
                new MapSqlParameterSource()
                        .addValue("id", expenseId)
                        .addValue("userId", userId),
                (rs, rowNum) -> rs.getLong("activity_id")
        );

        return found.stream().findFirst();
    }
}

package org.example.tnal_youth_backend.expense.service;

import lombok.RequiredArgsConstructor;
import org.example.tnal_youth_backend.authentication.model.entity.User;
import org.example.tnal_youth_backend.authentication.model.enums.UserRole;
import org.example.tnal_youth_backend.authentication.security.SecurityUtil;
import org.example.tnal_youth_backend.common.exception.BusinessException;
import org.example.tnal_youth_backend.expense.dto.PersonalExpenseDtos.ActivityOption;
import org.example.tnal_youth_backend.expense.dto.PersonalExpenseDtos.BranchOption;
import org.example.tnal_youth_backend.expense.dto.PersonalExpenseDtos.ExpenseItem;
import org.example.tnal_youth_backend.expense.dto.PersonalExpenseDtos.ExpenseList;
import org.example.tnal_youth_backend.expense.dto.PersonalExpenseDtos.ExpenseRow;
import org.example.tnal_youth_backend.expense.dto.PersonalExpenseDtos.MyBranches;
import org.example.tnal_youth_backend.expense.dto.PersonalExpenseDtos.PeopleList;
import org.example.tnal_youth_backend.expense.dto.PersonalExpenseDtos.PersonDetail;
import org.example.tnal_youth_backend.expense.dto.PersonalExpenseDtos.PersonRow;
import org.example.tnal_youth_backend.expense.dto.PersonalExpenseDtos.SaveRequest;
import org.example.tnal_youth_backend.expense.dto.PersonalExpenseDtos.Totals;
import org.example.tnal_youth_backend.expense.repository.PersonalExpenseRepository;
import org.example.tnal_youth_backend.expense.repository.PersonalExpenseRepository.PersonHeader;
import org.example.tnal_youth_backend.security.StaffBranchScopeService;
import org.example.tnal_youth_backend.security.ViewerAccessService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Personal expenses: what a member, branch leader or secretary spends from
 * their own pocket. Everyone records and edits only their own; an admin reads
 * everyone's and a branch leader / secretary reads the people in their
 * branches (read-only).
 */
@Service
@RequiredArgsConstructor
public class PersonalExpenseService {

    private static final int MAX_NAME_LENGTH = 255;

    private final PersonalExpenseRepository repository;
    private final ViewerAccessService viewerAccessService;
    private final StaffBranchScopeService staffBranchScopeService;

    // ----------------------------------------------------------------
    // Lookups for the form
    // ----------------------------------------------------------------

    @Transactional(readOnly = true)
    public List<ActivityOption> activities() {
        User user = SecurityUtil.getCurrentUser();
        Scope scope = activityScope(user);

        return repository.findActivities(
                scope.all(),
                scope.branchIds(),
                user.getMemberId()
        );
    }

    /**
     * The branches the signed-in person may record an expense under (their own
     * branches), and the one a new expense starts on.
     */
    @Transactional(readOnly = true)
    public MyBranches myBranches() {
        User user = SecurityUtil.getCurrentUser();
        Set<Long> allowed = activityScope(user).branchIds();

        List<BranchOption> options = repository.findBranchOptions(allowed);

        return new MyBranches(options, defaultBranch(user.getId(), allowed));
    }

    /** The home branch when it is one of the allowed ones, else the first of them. */
    private Long defaultBranch(Long userId, Set<Long> allowed) {
        Long home = repository.findPerson(userId)
                .map(PersonHeader::branchId)
                .orElse(null);

        if (home != null && (allowed.isEmpty() || allowed.contains(home))) {
            return home;
        }

        return allowed.stream().sorted().findFirst().orElse(home);
    }

    // ----------------------------------------------------------------
    // Reading
    // ----------------------------------------------------------------

    /** The signed-in person's own expenses (the editable grid). */
    @Transactional(readOnly = true)
    public ExpenseList mine(LocalDate from, LocalDate to, String search) {
        User user = SecurityUtil.getCurrentUser();

        return list(user.getId(), from, to, search, null, null);
    }

    /** Everyone in scope who has at least one expense in the date range. */
    @Transactional(readOnly = true)
    public PeopleList people(LocalDate from, LocalDate to, String search) {
        User user = SecurityUtil.getCurrentUser();
        Scope scope = peopleScope(user);

        List<PersonRow> rows = repository.findPeople(
                scope.all() ? null : scope.branchIds(),
                from,
                to,
                likePattern(search)
        );

        BigDecimal khr = BigDecimal.ZERO;
        BigDecimal usd = BigDecimal.ZERO;
        long count = 0;

        for (PersonRow row : rows) {
            khr = khr.add(row.totalKhr());
            usd = usd.add(row.totalUsd());
            count += row.count();
        }

        return new PeopleList(rows, new Totals(khr, usd, count));
    }

    /**
     * One person's expenses, read-only, for an admin / leader / secretary. A
     * leader or secretary sees only what is recorded under their own branches;
     * branchId narrows it to one branch.
     */
    @Transactional(readOnly = true)
    public PersonDetail detail(
            Long userId,
            LocalDate from,
            LocalDate to,
            String search,
            Long branchId
    ) {
        User user = SecurityUtil.getCurrentUser();

        PersonHeader person = repository.findPerson(userId)
                .orElseThrow(() -> new BusinessException(
                        "RESOURCE_NOT_FOUND",
                        "This person was not found"
                ));

        Set<Long> limit = null;

        if (!user.getId().equals(userId)) {
            Scope scope = peopleScope(user);

            if (!scope.all()) {
                if ((branchId != null && !scope.branchIds().contains(branchId))
                        || !repository.hasExpenseInBranches(userId, scope.branchIds())) {
                    throw new BusinessException(
                            "FORBIDDEN",
                            "You cannot view this person's expenses"
                    );
                }

                limit = scope.branchIds();
            }
        }

        ExpenseList list = list(userId, from, to, search, limit, branchId);

        // The header shows the branch asked for, else the person's own.
        String branchNameKm = person.branchNameKm();
        String branchNameEn = person.branchNameEn();

        if (branchId != null) {
            BranchOption branch = repository.findBranch(branchId).orElse(null);

            if (branch != null) {
                branchNameKm = branch.nameKm();
                branchNameEn = branch.nameEn();
            }
        }

        return new PersonDetail(
                person.userId(),
                person.nameKm(),
                person.nameEn(),
                branchNameKm,
                branchNameEn,
                list.items(),
                list.totals()
        );
    }

    private ExpenseList list(
            Long userId,
            LocalDate from,
            LocalDate to,
            String search,
            Set<Long> branchIds,
            Long branchId
    ) {
        List<ExpenseItem> items = repository.findForUser(
                userId,
                from,
                to,
                likePattern(search),
                branchIds,
                branchId
        );

        BigDecimal khr = BigDecimal.ZERO;
        BigDecimal usd = BigDecimal.ZERO;

        for (ExpenseItem item : items) {
            khr = khr.add(item.amountKhr());
            usd = usd.add(item.amountUsd());
        }

        return new ExpenseList(items, new Totals(khr, usd, items.size()));
    }

    // ----------------------------------------------------------------
    // Saving
    // ----------------------------------------------------------------

    /**
     * The grid's Save: adds new rows, updates changed ones and removes the
     * rows taken out of it -- all of it the signed-in person's own.
     */
    @Transactional
    public int save(SaveRequest request) {
        User user = SecurityUtil.getCurrentUser();
        Long userId = user.getId();

        List<ExpenseRow> rows =
                request == null || request.rows() == null
                        ? List.of()
                        : request.rows();

        List<Long> deletedIds =
                request == null || request.deletedIds() == null
                        ? List.of()
                        : request.deletedIds();

        // Rows to edit must be this person's own.
        List<Long> editedIds = rows.stream()
                .map(ExpenseRow::id)
                .filter(id -> id != null)
                .toList();

        Set<Long> owned = new HashSet<>(
                repository.ownedExpenseIds(userId, editedIds)
        );

        for (Long id : editedIds) {
            if (!owned.contains(id)) {
                throw new BusinessException(
                        "RESOURCE_NOT_FOUND",
                        "An expense you are editing was not found",
                        HttpStatus.NOT_FOUND
                );
            }
        }

        Scope scope = activityScope(user);
        Long fallbackBranch = defaultBranch(userId, scope.branchIds());

        int saved = 0;

        for (ExpenseRow row : rows) {
            String name = validate(row, userId, user, scope);

            ExpenseRow clean = new ExpenseRow(
                    row.id(),
                    name,
                    money(row.amountKhr()),
                    money(row.amountUsd()),
                    row.activityId(),
                    row.spentOn(),
                    resolveBranch(row, userId, scope, fallbackBranch),
                    row.fileIds()
            );

            Long id;

            if (clean.id() == null) {
                id = repository.insert(userId, clean, name);
            } else {
                repository.update(userId, clean, name);
                id = clean.id();
            }

            repository.replaceFiles(id, clean.fileIds());
            saved++;
        }

        repository.deleteOwned(userId, deletedIds);

        return saved;
    }

    /**
     * The branch an expense is recorded under: the one picked, which must be
     * one of the person's own (or the one it already has), else the one it
     * already has, else the usual one.
     */
    private Long resolveBranch(
            ExpenseRow row,
            Long userId,
            Scope scope,
            Long fallbackBranch
    ) {
        Long current = row.id() == null
                ? null
                : repository.currentBranchId(userId, row.id()).orElse(null);

        if (row.branchId() == null) {
            return current != null ? current : fallbackBranch;
        }

        if (row.branchId().equals(current)
                || scope.branchIds().contains(row.branchId())) {
            return row.branchId();
        }

        throw bad(
                "EXPENSE_BRANCH_INVALID",
                "You can only record an expense under one of your own branches"
        );
    }

    private String validate(
            ExpenseRow row,
            Long userId,
            User user,
            Scope scope
    ) {
        String name = row.name() == null ? "" : row.name().trim();

        if (name.isEmpty()) {
            throw bad("EXPENSE_NAME_REQUIRED", "Enter the name of each expense");
        }

        if (name.length() > MAX_NAME_LENGTH) {
            throw bad(
                    "EXPENSE_NAME_TOO_LONG",
                    "An expense name must be 255 characters or fewer"
            );
        }

        if (row.spentOn() == null) {
            throw bad("EXPENSE_DATE_REQUIRED", "Choose the date of each expense");
        }

        BigDecimal khr = money(row.amountKhr());
        BigDecimal usd = money(row.amountUsd());

        if (khr.signum() < 0 || usd.signum() < 0) {
            throw bad("EXPENSE_AMOUNT_INVALID", "An amount cannot be negative");
        }

        if (khr.signum() == 0 && usd.signum() == 0) {
            throw bad(
                    "EXPENSE_AMOUNT_REQUIRED",
                    "Enter an amount in riel or USD for each expense"
            );
        }

        if (row.activityId() != null) {
            boolean unchanged = row.id() != null
                    && repository.currentActivityId(userId, row.id())
                    .filter(row.activityId()::equals)
                    .isPresent();

            if (!unchanged
                    && !repository.activityAllowed(
                    row.activityId(),
                    scope.all(),
                    scope.branchIds(),
                    user.getMemberId()
            )) {
                throw bad(
                        "EXPENSE_ACTIVITY_INVALID",
                        "You cannot file an expense against that activity"
                );
            }
        }

        List<Long> fileIds = row.fileIds() == null
                ? List.of()
                : row.fileIds().stream().distinct().toList();

        if (repository.countFilesUploadedBy(userId, fileIds) != fileIds.size()) {
            throw bad(
                    "EXPENSE_FILE_INVALID",
                    "An attached file was not found. Upload it again."
            );
        }

        return name;
    }

    // ----------------------------------------------------------------
    // Who may see what
    // ----------------------------------------------------------------

    private record Scope(boolean all, Set<Long> branchIds) {
    }

    /** Whose expenses the people list covers. Plain members have no list. */
    private Scope peopleScope(User user) {
        UserRole role = viewerAccessService.effectiveReadRole(user);

        if (role == UserRole.ADMIN) {
            return new Scope(true, Set.of());
        }

        if (role == UserRole.SECRETARY || role == UserRole.BRANCH_LEADER) {
            return new Scope(false, staffBranchScopeService.staffBranchIds(user));
        }

        throw new BusinessException(
                "FORBIDDEN",
                "You cannot view other people's expenses",
                HttpStatus.FORBIDDEN
        );
    }

    /** Activities offered in the form: everything for an admin, else own branches. */
    private Scope activityScope(User user) {
        UserRole role = viewerAccessService.effectiveReadRole(user);

        if (role == UserRole.ADMIN) {
            return new Scope(true, Set.of());
        }

        if (role == UserRole.SECRETARY || role == UserRole.BRANCH_LEADER) {
            return new Scope(false, staffBranchScopeService.staffBranchIds(user));
        }

        // A plain member: their own branch, plus anything they take part in.
        Long branchId = repository.findPerson(user.getId())
                .map(PersonHeader::branchId)
                .orElse(null);

        return new Scope(
                false,
                branchId == null ? Set.of() : Set.of(branchId)
        );
    }

    // ----------------------------------------------------------------
    // Helpers
    // ----------------------------------------------------------------

    private static BigDecimal money(BigDecimal value) {
        return value == null
                ? BigDecimal.ZERO.setScale(2)
                : value.setScale(2, RoundingMode.HALF_UP);
    }

    private static String likePattern(String search) {
        if (search == null || search.isBlank()) {
            return null;
        }

        String escaped = search.trim()
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");

        return "%" + escaped + "%";
    }

    private static BusinessException bad(String code, String message) {
        return new BusinessException(code, message, HttpStatus.BAD_REQUEST);
    }
}
